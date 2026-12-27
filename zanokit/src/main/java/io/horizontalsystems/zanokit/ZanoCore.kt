package io.horizontalsystems.zanokit

import java.net.InetSocketAddress
import java.net.Proxy
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import io.horizontalsystems.zanokit.storage.ZanoStorage
import io.horizontalsystems.zanokit.util.deriveZanoSecretKey
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class ZanoCore(
    private val context: Context,
    private val wallet: ZanoWallet,
    private val walletId: String,
    daemonAddress: String,
    val networkType: NetworkType,
    private val storage: ZanoStorage,
    private val pinnedAssetIds: List<String> = emptyList(),
    // Other daemons a transfer may be handed to when this one does not answer its broadcast
    private val fallbackDaemonAddresses: () -> List<String> = { emptyList() },
    // What the wallet file, which holds the keys, is encrypted with. The app makes it up and
    // keeps it; the kit only passes it on
    private val walletPassword: String = "",
    // The password a wallet made by an earlier version has. Such a wallet is given
    // [walletPassword] the first time it is opened. Null when there is no such wallet
    private val legacyWalletPassword: String? = null,
) {
    // Recreated on every start so the kit can be stopped and started again.
    // The handler keeps uncaught exceptions in background polls from crashing
    // the host app.
    private var scope = createScope()

    private fun createScope() = CoroutineScope(
        Dispatchers.IO + SupervisorJob() + CoroutineExceptionHandler { _, e ->
            _syncStateFlow.value = SyncState.NotSynced.StatusError(e.message)
        }
    )

    private val _daemonAddressFlow = MutableStateFlow(daemonAddress)

    /** The daemon the wallet syncs from. The kit changes it itself when a send needs another one. */
    val daemonAddressFlow: StateFlow<String> = _daemonAddressFlow
    val daemonAddress: String get() = _daemonAddressFlow.value

    private val _builtAnewFlow = MutableStateFlow(false)

    /** True when the wallet's file was not there at the last start and was made from the seed. */
    val builtAnewFlow: StateFlow<Boolean> = _builtAnewFlow

    private val _openedWithPasswordFlow = MutableStateFlow(false)

    /** True once the wallet has opened with the password given to the kit. */
    val openedWithPasswordFlow: StateFlow<Boolean> = _openedWithPasswordFlow

    // Written under the kit's monitor, together with the daemon changes it gates
    @Volatile
    private var nativeWalletId: Long = -1

    // What the engine was given at the last start; the kit's own daemon calls go the same way
    @Volatile
    private var socksProxy: Proxy = Proxy.NO_PROXY
    private var _restoreHeight: Long = 0L
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var walletAddress: String = ""
    private lateinit var api: ZanoWalletApi
    private lateinit var syncManager: SyncStateManager

    private val _syncStateFlow = MutableStateFlow<SyncState>(SyncState.NotSynced.NotStarted)
    val syncStateFlow: StateFlow<SyncState> = _syncStateFlow

    private val _assetsFlow = MutableStateFlow<List<AssetInfo>>(emptyList())
    val assetsFlow: StateFlow<List<AssetInfo>> = _assetsFlow

    private val _balancesFlow = MutableStateFlow<List<BalanceInfo>>(emptyList())
    val balancesFlow: StateFlow<List<BalanceInfo>> = _balancesFlow

    private val _transactionsFlow = MutableStateFlow<List<TransactionInfo>>(emptyList())
    val transactionsFlow: StateFlow<List<TransactionInfo>> = _transactionsFlow

    // Asset ids not yet confirmed in the wallet's local whitelist this session.
    // assets_whitelist_add resolves the descriptor from the daemon, so attempts
    // only make sense once the connection is up; failed ids are retried on later
    // sync-state emissions. Successful adds persist in the wallet file.
    private val pendingPinAssetIds = mutableSetOf<String>()
    private val pinInProgress = AtomicBoolean(false)

    private fun pinAssetsToWhitelist() {
        if (pendingPinAssetIds.isEmpty() || !pinInProgress.compareAndSet(false, true)) return
        scope.launch {
            try {
                val snapshot = synchronized(pendingPinAssetIds) { pendingPinAssetIds.toList() }
                for (assetId in snapshot) {
                    val added = runCatching { api.addAssetToWhitelist(assetId) }.getOrDefault(false)
                    if (added) synchronized(pendingPinAssetIds) { pendingPinAssetIds.remove(assetId) }
                }
            } finally {
                pinInProgress.set(false)
            }
        }
    }

    fun start() {
        try {
            doStart()
        } catch (e: Exception) {
            if (e !is RestoreHeightDontMatchException)
                _syncStateFlow.value = SyncState.NotSynced.StartError(e.message)

            throw e
        }
    }

    private fun doStart() {
        if (!scope.isActive) scope = createScope()  // restarted after stop()

        val openedOn = daemonAddress
        val (host, port) = ZanoWalletApi.parseAddress(openedOn)
        val workingDir = walletDir()
        File(workingDir).mkdirs()

        // The engine connects to the daemon from native code, so the JVM proxy settings an
        // embedded Tor installs only reach it through here, applied again on every start
        val proxy = jvmSocksProxy()
        val proxyAddress = proxy.address() as? InetSocketAddress
        ZanoWalletApi.setSocksProxy(proxyAddress?.hostString.orEmpty(), proxyAddress?.port ?: 0)
        socksProxy = proxy
        ZanoWalletApi.init(host, port, workingDir, 0)

        val (resultObj, walletExisted) = try {
            openOrRestore(workingDir)
        } catch (e: Exception) {
            // The engine is one for the whole process and does not move to another directory
            // while it is initialised. Left on this one, it would have the next wallet that
            // is started open this wallet's file
            ZanoWalletApi.deinit()
            throw e
        }
        val walletId = resultObj.getLong("wallet_id")
        _openedWithPasswordFlow.value = walletPassword.isNotEmpty()

        api = ZanoWalletApi(walletId)
        walletOpened(walletId, openedOn)
        finishStart(resultObj, walletExisted)
    }

    // The wallet's own file, open in the engine, and whether it was there before
    private fun openOrRestore(workingDir: String): Pair<JSONObject, Boolean> {
        // restore_from_derivations prepends workingDir/wallets/ internally, so BIP39 wallets
        // live at workingDir/wallets/wallet while legacy wallets live at workingDir/wallet.
        val walletFile: File
        val open: (String) -> String?
        val restore: () -> String?
        when (wallet) {
            is ZanoWallet.Bip39 -> {
                walletFile = walletFile(workingDir)
                open = { password -> ZanoWalletApi.openWallet("wallet", password) }
                restore = { restoreFromBip39(wallet) }
            }

            is ZanoWallet.Legacy -> {
                walletFile = walletFile(workingDir)
                open = { password -> ZanoWalletApi.openWallet(walletFile.path, password) }
                restore = { ZanoWalletApi.restoreWallet(wallet.seed, walletFile.path, walletPassword, wallet.seedPassword) }
            }

            // Restored from its tracking seed, to the place a BIP39 wallet has. Its key images
            // are in wallet.outkey2ki beside the file
            is ZanoWallet.WatchOnly -> {
                walletFile = walletFile(workingDir)
                open = { password -> ZanoWalletApi.openWallet("wallet", password) }
                restore = { ZanoWalletApi.restoreWallet(wallet.trackingSeed, "wallet", walletPassword, "") }
            }
        }
        val walletExisted = ZanoWalletApi.isWalletExist(walletFile.path)
        val openResult = if (walletExisted) {
            WalletFileOpening(walletFile, open).open(walletPassword, legacyWalletPassword)
        } else {
            restore()
        }
        _builtAnewFlow.value = !walletExisted
        return WalletFileOpening.openedWallet(openResult) to walletExisted
    }

    private fun walletFile(workingDir: String) = when (wallet) {
        is ZanoWallet.Bip39, is ZanoWallet.WatchOnly -> File("$workingDir/wallets/wallet")
        is ZanoWallet.Legacy -> File("$workingDir/wallet")
    }

    private fun finishStart(resultObj: JSONObject, walletExisted: Boolean) {
        // Detect creation-timestamp drift against persisted value.
        val creationTimestamp = when (wallet) {
            is ZanoWallet.Bip39 -> wallet.creationTimestamp
            is ZanoWallet.WatchOnly -> wallet.creationTimestamp
            is ZanoWallet.Legacy -> null
        }
        if (creationTimestamp != null) {
            val stored = storage.getCreationTimestamp()
            if (walletExisted && stored != null && stored != creationTimestamp) {
                walletClosing()
                api.closeWallet()
                throw RestoreHeightDontMatchException()
            }
            if (stored == null || stored != creationTimestamp) {
                storage.saveCreationTimestamp(creationTimestamp)
            }
        }

        walletAddress = resultObj.optJSONObject("wi")?.optString("address") ?: ""
        fileIsWatchOnly = resultObj.optJSONObject("wi")?.optBoolean("is_watch_only") ?: false

        _restoreHeight = wallet.restoreHeight

        // Emit cached state immediately so UI isn't blank while syncing
        _balancesFlow.value = storage.getAllBalances()
        _assetsFlow.value = storage.getAllAssets()
        _transactionsFlow.value = storage.getTransactions()

        synchronized(pendingPinAssetIds) {
            pendingPinAssetIds.clear()
            pendingPinAssetIds.addAll(pinnedAssetIds)
        }

        syncManager = SyncStateManager(api, _restoreHeight)
        syncManager.onSyncedPoll = { refresh() }
        syncManager.onBlockHeightsChanged = { wh, dh -> storage.saveBlockHeights(wh, dh) }
        syncManager.start(scope)

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val isConnected = cm.activeNetwork?.let {
            cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } ?: false
        syncManager.onNetworkAvailabilityChange(isConnected)
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                syncManager.onNetworkAvailabilityChange(true)
            }
            override fun onLost(network: Network) {
                syncManager.onNetworkAvailabilityChange(false)
            }
        }
        cm.registerNetworkCallback(request, networkCallback!!)
        scope.launch {
            syncManager.syncStateFlow.collect { newState ->
                _syncStateFlow.value = newState
                when (newState) {
                    is SyncState.Synced -> {
                        pinAssetsToWhitelist()
                        runCatching { api.store() }
                    }

                    is SyncState.Syncing -> {
                        pinAssetsToWhitelist()
                        if (syncManager.chunkOfBlocksSynced) {
                            refresh()
                            runCatching { api.store() }
                            syncManager.walletStored()
                        }
                    }

                    else -> Unit
                }
            }
        }
    }

    fun stop() {
        networkCallback?.let {
            (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                .unregisterNetworkCallback(it)
            networkCallback = null
        }
        if (::syncManager.isInitialized) syncManager.stop()
        // Cancel before closing so polls/refreshes stop issuing native calls;
        // one already executing finishes first under the ZanoWalletApi lock.
        scope.cancel()
        if (walletClosing() >= 0) {
            runCatching { api.store() }
            api.closeWallet()
        }
    }

    fun store() {
        if (nativeWalletId >= 0) {
            runCatching { api.store() }
        }
    }

    fun refresh() {
        // May be called by the host app before start() has completed (or after it failed)
        if (!::api.isInitialized || !::syncManager.isInitialized) return
        scope.launch(Dispatchers.IO) {
            fetchBalances()
            fetchTransactions()
        }
    }

    fun setConnectingState(waiting: Boolean) {
        _syncStateFlow.value = SyncState.Connecting(waiting = waiting)
    }

    fun setStartError(message: String?) {
        _syncStateFlow.value = SyncState.NotSynced.StartError(message)
    }

    val receiveAddress: String get() = walletAddress
    val restoreHeight: Long get() = _restoreHeight
    val isDaemonConnected: Boolean get() = if (::syncManager.isInitialized) syncManager.isDaemonConnected else false
    val isInLongRefresh: Boolean get() = if (::syncManager.isInitialized) syncManager.isInLongRefresh else false

    val lastBlockHeight: Long?
        get() = if (::syncManager.isInitialized) syncManager.currentWalletHeight.takeIf { it > 0 } else null

    val lastDaemonHeight: Long?
        get() = if (::syncManager.isInitialized) syncManager.currentDaemonHeight.takeIf { it > 0 } else null

    val lastBlockUpdatedFlow get() = if (::syncManager.isInitialized) syncManager.lastBlockUpdatedFlow else null

    private fun fetchBalances() {
        if (syncManager.isInLongRefresh) return
        val entries = api.getBalances()
        val assets = mutableListOf<AssetInfo>()
        val balances = mutableListOf<BalanceInfo>()

        for (entry in entries) {
            val info = entry.optJSONObject("asset_info") ?: continue
            val assetId = info.optString("asset_id")
            if (assetId.isEmpty()) continue

            assets.add(
                AssetInfo(
                    assetId = assetId,
                    ticker = info.optString("ticker"),
                    fullName = info.optString("full_name"),
                    decimalPoint = info.optInt("decimal_point", 12),
                    totalMaxSupply = info.optLong("total_max_supply"),
                    currentSupply = info.optLong("current_supply"),
                    metaInfo = info.optString("meta_info").takeIf { it.isNotEmpty() },
                )
            )
            balances.add(
                BalanceInfo(
                    assetId = assetId,
                    total = entry.optLong("total"),
                    unlocked = entry.optLong("unlocked"),
                    awaitingIn = entry.optLong("awaiting_in"),
                    awaitingOut = entry.optLong("awaiting_out"),
                )
            )
        }

        storage.updateAssets(assets)
        storage.updateBalances(balances)
        _assetsFlow.value = assets
        _balancesFlow.value = balances
    }

    private fun fetchTransactions() {
        if (syncManager.isInLongRefresh) return
        val transfers = api.getRecentTransactions()
        val sentMap = storage.getAllSentTransfers().associateBy { it.txHash }
        val fetched = mutableListOf<TransactionInfo>()

        for (tx in transfers) {
            val txHash = tx.optString("tx_hash")
            val fee = tx.optLong("fee", 0)
            val height = tx.optLong("height", 0)
            val timestamp = tx.optLong("timestamp", 0)
            val comment = tx.optString("comment").takeIf { it.isNotEmpty() }

            val remoteArr = tx.optJSONArray("remote_addresses")
            var remoteAddress: String? = if (remoteArr != null && remoteArr.length() > 0) remoteArr.getString(0) else null
            if (remoteAddress == null) remoteAddress = sentMap[txHash]?.address

            // get_recent_txs_and_info3 nests subtransfers in groups keyed by payment id
            val subtransfers = mutableListOf<JSONObject>()
            tx.optJSONArray("subtransfers_by_pid")?.let { groups ->
                for (g in 0 until groups.length()) {
                    val arr = groups.getJSONObject(g).optJSONArray("subtransfers") ?: continue
                    for (i in 0 until arr.length()) subtransfers.add(arr.getJSONObject(i))
                }
            }

            // v3 has no top-level is_income; mirror the legacy semantic (native subtransfer's flag)
            val isIncome = subtransfers
                .firstOrNull { it.optString("asset_id").ifEmpty { ZANO_ASSET_ID } == ZANO_ASSET_ID }
                ?.optBoolean("is_income", false)
                ?: tx.optBoolean("is_income", false)

            var recordsCreated = 0

            if (subtransfers.isNotEmpty()) {
                for (sub in subtransfers) {
                    val assetId = sub.optString("asset_id").ifEmpty { ZANO_ASSET_ID }
                    val amount = sub.optLong("amount", 0)
                    val subIsIncome = sub.optBoolean("is_income", isIncome)

                    // Fee is tracked separately; skip the fee-sized outgoing ZANO entry
                    if (!subIsIncome && assetId == ZANO_ASSET_ID && amount == fee) continue

                    val type = if (subIsIncome) TransactionType.incoming else TransactionType.outgoing
                    // For outgoing native ZANO the displayed amount is net (amount minus fee)
                    val storedAmount = if (!subIsIncome && assetId == ZANO_ASSET_ID) amount - fee else amount

                    fetched.add(buildTx(txHash, assetId, type, height, storedAmount, fee, timestamp, comment, remoteAddress))
                    recordsCreated++
                }
            } else {
                // No subtransfers — legacy / fallback path
                val type = if (isIncome) TransactionType.incoming else TransactionType.outgoing
                val rawAmount = tx.optLong("amount", 0)
                val storedAmount = if (isIncome) Math.abs(rawAmount) else Math.abs(rawAmount) - fee
                fetched.add(buildTx(txHash, ZANO_ASSET_ID, type, height, storedAmount, fee, timestamp, comment, remoteAddress))
                recordsCreated++
            }

            // Self-send detection: triggered when no records were created for an outgoing tx
            if (recordsCreated == 0 && !isIncome) {
                val employed = tx.optJSONObject("employed_entries") ?: continue
                val receiveArr = employed.optJSONArray("receive")
                val spentArr = employed.optJSONArray("spent")

                val receivedByAsset = mutableMapOf<String, MutableList<Long>>()
                val spentByAsset = mutableMapOf<String, Long>()

                receiveArr?.let {
                    for (i in 0 until it.length()) {
                        val e = it.getJSONObject(i)
                        val aid = e.optString("asset_id").ifEmpty { ZANO_ASSET_ID }
                        receivedByAsset.getOrPut(aid) { mutableListOf() }.add(e.optLong("amount", 0))
                    }
                }
                spentArr?.let {
                    for (i in 0 until it.length()) {
                        val e = it.getJSONObject(i)
                        val aid = e.optString("asset_id").ifEmpty { ZANO_ASSET_ID }
                        spentByAsset[aid] = (spentByAsset[aid] ?: 0L) + e.optLong("amount", 0)
                    }
                }

                val candidates = mutableListOf<TransactionInfo>()
                for ((aid, amounts) in receivedByAsset) {
                    val totalReceived = amounts.sum()
                    val totalSpent = spentByAsset[aid] ?: continue
                    val matched = if (aid == ZANO_ASSET_ID) totalReceived + fee == totalSpent else totalReceived == totalSpent
                    if (totalReceived > 0 && matched) {
                        val sentAmount = sentMap[txHash]?.takeIf { it.assetId == aid }?.amount ?: amounts.first()
                        val selfAddress = walletAddress.takeIf { it.isNotEmpty() }
                        candidates.add(buildTx(txHash, aid, TransactionType.sentToSelf, height, sentAmount, fee, timestamp, comment, selfAddress))
                    }
                }
                // Prefer non-native asset entry; fall back to ZANO
                val toAdd = candidates.firstOrNull { it.assetId != ZANO_ASSET_ID } ?: candidates.firstOrNull()
                if (toAdd != null) fetched.add(toAdd)
            }
        }

        val sorted = fetched.sortedByDescending { it.timestamp }
        storage.updateTransactions(sorted)
        _transactionsFlow.value = sorted
    }

    private fun buildTx(
        hash: String,
        assetId: String,
        type: TransactionType,
        height: Long,
        amount: Long,
        fee: Long,
        timestamp: Long,
        memo: String?,
        recipientAddress: String?,
    ) = TransactionInfo(
        uid = "${hash}_${assetId}",
        hash = hash,
        assetId = assetId,
        type = type,
        blockHeight = height,
        amount = amount,
        fee = fee,
        isPending = height == 0L,
        isFailed = false,
        timestamp = timestamp,
        memo = memo,
        recipientAddress = recipientAddress,
    )

    /**
     * Moves the wallet to another daemon without closing it: the engine drops its connection and
     * goes on syncing from the new one. While the wallet is not open it only sets where the
     * wallet will start.
     *
     * The engine is one for the whole process, so it is touched only while this kit has its
     * wallet open in it: a kit that was stopped must not move the daemon of the kit that has
     * the engine now.
     */
    @Synchronized
    fun setDaemonAddress(address: String) {
        if (address == daemonAddress) return
        if (nativeWalletId >= 0) {
            ZanoWalletApi.resetConnectionUrl(address)
        }
        _daemonAddressFlow.value = address
        refresh()
    }

    // The wallet is open in the engine from here on. A daemon change made while it was being
    // opened only reached the address, so the engine is told now.
    @Synchronized
    private fun walletOpened(id: Long, openedOn: String) {
        nativeWalletId = id
        if (daemonAddress != openedOn) ZanoWalletApi.resetConnectionUrl(daemonAddress)
    }

    // From here on the engine is no longer this kit's to change. Gives the id the wallet had.
    @Synchronized
    private fun walletClosing(): Long = nativeWalletId.also { nativeWalletId = -1 }

    /** Submits a transfer and caches the sent info for tx enrichment on next poll. */
    suspend fun send(toAddress: String, assetId: String, amount: Long, fee: Long, memo: String?): SendResult {
        val result = SendFlow(
            transfer = { api.transfer(toAddress, assetId, amount, fee, comment = memo) },
            otherDaemonThatAnswers = ::otherDaemonThatAnswers,
            setDaemon = ::setDaemonAddress,
            deliver = { transferDelivery().deliver(it) },
        ).run()
        if (result is SendResult.Sent) {
            storage.saveSentTransfer(result.transactionHash, assetId, amount, toAddress)
            refresh()
        }
        return result
    }

    /**
     * Sends from a watch-only wallet: it builds the transfer, [sign] signs it, and it hands
     * the signed transfer to the daemon. The transfer is built and signed once; a daemon that
     * did not answer before the broadcast is followed by the same signed transfer on another.
     */
    suspend fun sendSigned(
        toAddress: String,
        assetId: String,
        amount: Long,
        fee: Long,
        memo: String?,
        sign: (txUnsignedHex: String) -> String,
    ): SendResult = signedSendMutex.withLock {
        val signedSend = SignedSend(
            buildUnsigned = { api.transferUnsigned(toAddress, assetId, amount, fee, comment = memo) },
            sign = sign,
            submit = api::submitTransfer,
        )
        val result = try {
            SendFlow(
                transfer = signedSend::transfer,
                otherDaemonThatAnswers = ::otherDaemonThatAnswers,
                setDaemon = ::setDaemonAddress,
                deliver = { transferDelivery().deliver(it) },
            ).run()
        } finally {
            // What the wallet set aside for a transfer that is not out is free again. After a
            // broadcast the engine has marked the outputs spent or let them go itself.
            runCatching { api.clearColdSigReservation() }
        }
        if (result is SendResult.Sent) {
            storage.saveSentTransfer(result.transactionHash, assetId, amount, toAddress)
            refresh()
        }
        result
    }

    /** What the engine says of the open wallet's file: that it holds no spend key. */
    @Volatile
    internal var fileIsWatchOnly = false
        private set

    /** The address of a watch-only wallet; null for a wallet that holds its spend key. */
    val watchOnlyAddress: String? get() = (wallet as? ZanoWallet.WatchOnly)?.address

    // One signed send at a time: letting go of what a transfer set aside lets go of all of it
    private val signedSendMutex = Mutex()

    /**
     * Writes the key images of the outputs the closed watch-only wallet has seen into its
     * file. The wallet syncs again from its start when it is next opened.
     */
    fun restoreKeyImages(secretDerivation: ByteArray) {
        check(wallet is ZanoWallet.WatchOnly) { "The wallet holds its spend key" }
        try {
            ZanoWalletApi.restoreKeyImages(secretDerivation, walletFile(walletDir()).path, walletPassword)
        } catch (e: ZanoException) {
            // A wallet that has seen no output has nothing a key image could be made of
            if (e.message?.contains(NOTHING_SEEN) != true) throw e
        }
    }

    // The fastest of the other daemons the kit may use that is ready for a wallet
    private suspend fun otherDaemonThatAnswers(): String? {
        val others = fallbackDaemonAddresses() - daemonAddress
        if (others.isEmpty()) return null
        return NodePinger(socksProxy).ping(others).filter { it.isValid }.minByOrNull { it.responseTime }?.daemonAddress
    }

    // Through the proxy the engine was started with
    private fun transferDelivery() = TransferDelivery(
        DaemonRpc(socksProxy),
        ownDaemon = daemonAddress,
        otherDaemons = fallbackDaemonAddresses() - daemonAddress,
    )

    fun getBalance(assetId: String): BalanceInfo? = storage.getBalance(assetId)

    private fun restoreFromBip39(wallet: ZanoWallet.Bip39): String? {
        val secretDerivation = deriveZanoSecretKey(wallet.mnemonic, wallet.passphrase)
        val params = JSONObject().apply {
            put("pass", walletPassword)
            put("path", "wallet")  // relative — native prepends workingDir/wallets/ internally
            put("secret_derivation", secretDerivation)
            put("is_auditable", false)
            put("creation_timestamp", wallet.creationTimestamp)
        }.toString()
        return ZanoWalletApi.syncCall("restore_from_derivations", 0, params)
    }

    private fun walletDir(): String {
        val base = context.filesDir.absolutePath
        return "$base/ZanoKit/$walletId/network_${networkType.value}/zano_core"
    }

    fun walletDirPath(): String = walletDir()
}

// The engine's words for a watch-only wallet file without a single output in it
private const val NOTHING_SEEN = "has been reset or not yet synced"

class RestoreHeightDontMatchException : ZanoException("restore_height_dont_match")
