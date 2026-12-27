package io.horizontalsystems.zanokit

import android.content.Context
import android.util.Log
import io.horizontalsystems.zanokit.storage.ZanoDatabase
import io.horizontalsystems.zanokit.storage.ZanoStorage
import io.horizontalsystems.zanokit.util.RestoreHeight
import io.horizontalsystems.zanokit.util.deriveZanoSecretKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors

class ZanoKit private constructor(
    private val core: ZanoCore,
    private val storage: ZanoStorage,
    private val kitId: String,
) {
    companion object {
        const val ZANO_ASSET_ID = "d6329b5b1f7c0805b5c345f4957554002a2f557845f64d7645dae0e051a6498a"
        const val CONFIRMATIONS_THRESHOLD = 10

        // Mainnet asset ids of https://api.zano.org/assets_whitelist.json, pinned into
        // the wallet's local whitelist on start so these assets stay visible even when
        // the runtime global-whitelist fetch fails (endpoint down, DNS blocked, offline).
        val GLOBAL_WHITELIST_ASSET_IDS = listOf(
            "93da681503353509367e241cda3234299dedbbad9ec851de31e900490807bf0c", // ETHX Wrapped Ethereum
            "040a180aca4194a158c17945dd115db42086f6f074c1f77838621a4927fffa91", // BTCX Wrapped Bitcoin
            "86143388bd056a8f0bab669f78f14873fac8e2dd8d57898cdb725a2d5e2e4f8f", // FUSD Freedom Dollar
            "3de9ad7243afa49e0ade6839e97a9f10a527c4958ece2fc9cb1b87a44032167d", // BCHX Wrapped Bitcoin Cash
            "bfa6609a94e39f418d9adb000f89edc7bd180fd120f1cd272201220e3070fb4f", // TONX Wrapped TON
            "65b3bc549c8bc2c773781d5436f25f7af84644e61baaabd675d9867b007d17b4", // SOLX Wrapped Solana
            "6ca3fa07f1b6a75b6e195d2918c32228765968b54ea691c75958affa1c4073fb", // BNBX Wrapped BNB
            "24819c4b65786c3ac424e05d9ef4ab212de6222cc73bc5c4b012df5a3107eea4", // DAIX Wrapped Dai
        )

        /**
         * @param walletPassword what the wallet file, which holds the keys, is encrypted with:
         * made up and kept by the app, and the same on every start. Not empty.
         * @param legacyWalletPassword the password of a wallet an earlier version made, which
         * was the empty one. The wallet is given [walletPassword] the first time it is opened,
         * and [ZanoKit.openedWithPasswordFlow] tells when that is done. Null when the wallet
         * has been opened with [walletPassword] before.
         */
        fun getInstance(
            context: Context,
            wallet: ZanoWallet,
            walletId: String,
            walletPassword: String,
            daemonAddress: String,
            networkType: NetworkType = NetworkType.MainNet,
            pinnedAssetIds: List<String>? = null,
            legacyWalletPassword: String? = null,
            fallbackDaemonAddresses: () -> List<String> = { emptyList() },
        ): ZanoKit {
            require(walletPassword.isNotEmpty()) { "The wallet password is empty" }
            return newInstance(
                context, wallet, walletId, daemonAddress, networkType, pinnedAssetIds, fallbackDaemonAddresses,
                walletPassword, legacyWalletPassword,
            )
        }

        @Deprecated("Leaves the wallet's keys in a file anyone can open. Give a wallet password.")
        fun getInstance(
            context: Context,
            wallet: ZanoWallet,
            walletId: String,
            daemonAddress: String,
            networkType: NetworkType = NetworkType.MainNet,
            pinnedAssetIds: List<String>? = null,
            fallbackDaemonAddresses: () -> List<String> = { emptyList() },
        ): ZanoKit =
            newInstance(context, wallet, walletId, daemonAddress, networkType, pinnedAssetIds, fallbackDaemonAddresses, "", null)

        private fun newInstance(
            context: Context,
            wallet: ZanoWallet,
            walletId: String,
            daemonAddress: String,
            networkType: NetworkType,
            pinnedAssetIds: List<String>?,
            fallbackDaemonAddresses: () -> List<String>,
            walletPassword: String,
            legacyWalletPassword: String?,
        ): ZanoKit {
            val db = ZanoDatabase.build(context, "Zano-${networkType.name}-${walletId}")
            val storage = ZanoStorage(db)

            // The default pinned ids are mainnet assets; they don't exist on testnet
            val pinned = pinnedAssetIds
                ?: if (networkType == NetworkType.MainNet) GLOBAL_WHITELIST_ASSET_IDS else emptyList()

            val core = ZanoCore(
                context, wallet, walletId, daemonAddress, networkType, storage, pinned, fallbackDaemonAddresses,
                walletPassword, legacyWalletPassword,
            )
            return ZanoKit(core, storage, UUID.randomUUID().toString())
        }

        /** The ids of the wallets that have files on this device, running or not. */
        fun walletIds(context: Context): List<String> =
            File(context.filesDir, "ZanoKit").listFiles { file -> file.isDirectory }.orEmpty().map { it.name }

        /**
         * Gives the files of a wallet that is not running their password, as a start of its
         * kit would: see [getInstance]. For the wallets the app does not open.
         *
         * @return true when each of the wallet's files opens with [walletPassword] now. A
         * failure is false as well, and leaves the file as it was. False
         * also when a kit is running: the engine is one for the whole process, and cannot
         * open another wallet beside the kit's.
         */
        suspend fun setWalletPassword(
            context: Context,
            walletId: String,
            walletPassword: String,
            legacyWalletPassword: String?,
        ): Boolean {
            require(walletPassword.isNotEmpty()) { "The wallet password is empty" }
            val id = UUID.randomUUID().toString()
            if (!KitManager.tryRun(id)) return false
            try {
                return KitManager.lifecycleMutex.withLock {
                    withContext(Dispatchers.IO) {
                        try {
                            WalletFileOpening.setPassword(File(context.filesDir, "ZanoKit/$walletId"), walletPassword, legacyWalletPassword)
                        } catch (e: Exception) {
                            Log.e("ZanoKit", "the wallet files were not given their password", e)
                            false
                        }
                    }
                }
            } finally {
                KitManager.removeRunning(id)
            }
        }

        private val nodePinger by lazy { NodePinger() }

        /**
         * Asks each daemon for its state, all at once, and reports how long each took and
         * the height of those a wallet can sync from. Needs no wallet, so it can run at app
         * start or for a node that is not the current one. A daemon that does not answer
         * within 5 seconds is reported as not valid.
         */
        suspend fun pingNodes(daemonAddresses: List<String>): List<NodePingResult> =
            nodePinger.ping(daemonAddresses)

        fun isValidAddress(address: String): Boolean = ZanoWalletApi.isValidAddress(address)

        fun restoreHeightForDate(date: Date): Long = RestoreHeight.getHeight(date)

        fun dateForRestoreHeight(height: Long): Date = RestoreHeight.getDate(height)

        // Derives the wallet address offline without opening the wallet.
        fun address(wallet: ZanoWallet): String? = when (wallet) {
            is ZanoWallet.Legacy ->
                ZanoWalletApi.generateAddress(wallet.seed, wallet.seedPassword)
                    ?.takeIf { it.isNotEmpty() }

            is ZanoWallet.Bip39 -> {
                val hex = deriveZanoSecretKey(wallet.mnemonic, wallet.passphrase)
                ZanoWalletApi.generateAddressFromDerivation(hex, false)
                    ?.takeIf { it.isNotEmpty() }
            }

            is ZanoWallet.WatchOnly -> wallet.address
        }

        /**
         * The secret key of the wallet a BIP39 phrase gives, 32 bytes: what a watch-only
         * wallet is made from ([watchOnly]) and what signs its sends. Wipe it after use.
         */
        fun secretKey(mnemonic: List<String>, passphrase: String): ByteArray =
            deriveZanoSecretKey(mnemonic, passphrase).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        /**
         * The watch-only form of the wallet [secretKey] gives: its address and its private
         * view key, without the spend key. The same wallet as [ZanoWallet.Bip39] of the phrase
         * the key came from, so it has the same address and sees the same payments.
         *
         * @param secretKey from [secretKey]. The kit keeps no reference to it.
         * @throws ZanoException when the key gives no wallet.
         */
        fun watchOnly(secretKey: ByteArray, creationTimestamp: Long): ZanoWallet.WatchOnly {
            requireSecretKey(secretKey)
            // address:view key, and the timestamp when there is one
            val parts = ZanoWalletApi.trackingSeed(secretKey, creationTimestamp).split(":")
            if (parts.size < 2) throw ZanoException("The engine gave no tracking seed")
            return ZanoWallet.WatchOnly(parts[0], parts[1], creationTimestamp)
        }

        private fun requireSecretKey(secretKey: ByteArray) {
            require(secretKey.size == SECRET_KEY_BYTES) { "The secret key is not $SECRET_KEY_BYTES bytes" }
        }

        private const val SECRET_KEY_BYTES = 32
    }

    private val lifecycleDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val lifecycleScope = CoroutineScope(lifecycleDispatcher + SupervisorJob())
    private var started = false

    // Reactive state
    val syncStateFlow: StateFlow<SyncState> get() = core.syncStateFlow
    val assetsFlow: StateFlow<List<AssetInfo>> get() = core.assetsFlow
    val balancesFlow: StateFlow<List<BalanceInfo>> get() = core.balancesFlow
    val transactionsFlow: StateFlow<List<TransactionInfo>> get() = core.transactionsFlow

    val receiveAddress: String get() = core.receiveAddress

    /**
     * True once the wallet has opened with the password given to the kit, a wallet made by an
     * earlier version after it was given that password. From then on no legacy password is
     * needed for it.
     */
    val openedWithPasswordFlow: StateFlow<Boolean> get() = core.openedWithPasswordFlow

    /**
     * True when the wallet's file was not there at the last start and was made from the seed
     * again: on a first start, and after the kit found a file it could not read. A watch-only
     * wallet has then lost the key images it kept; see [importKeyImages].
     */
    val builtAnewFlow: StateFlow<Boolean> get() = core.builtAnewFlow

    val lastBlockHeight: Long?
        get() = core.lastBlockHeight ?: storage.getBlockHeights()?.walletHeight?.takeIf { it > 0 }

    val daemonBlockHeight: Long?
        get() = core.lastDaemonHeight ?: storage.getBlockHeights()?.daemonHeight?.takeIf { it > 0 }

    val lastBlockUpdatedFlow: Flow<Unit> get() = core.lastBlockUpdatedFlow ?: emptyFlow()

    val nativeBalance: BalanceInfo
        get() = storage.getBalance(ZANO_ASSET_ID) ?: BalanceInfo(ZANO_ASSET_ID, 0, 0, 0, 0)

    fun balance(assetId: String): BalanceInfo? = storage.getBalance(assetId)

    fun transactions(
        assetId: String? = null,
        descending: Boolean = true,
        type: TransactionFilterType? = null,
        limit: Int? = null,
    ): List<TransactionInfo> = storage.getTransactions(assetId, descending, type, limit)

    // Lifecycle

    fun start() { lifecycleScope.launch { _start() } }
    fun stop()  { lifecycleScope.launch { _stop() } }

    private suspend fun _start() {
        if (started) return
        started = true

        core.setConnectingState(waiting = true)

        var kitState = KitManager.checkAndGetInitialState(kitId)
        while (kitState == KitManager.KitState.Waiting) {
            delay(1_000)
            if (!started) return  // stop() was called while waiting
            kitState = KitManager.checkAndGetState(kitId)
        }
        if (kitState != KitManager.KitState.Running) return

        // Global lock (shared across ALL kits) taken only here, AFTER the
        // KitManager wait loop, so a concurrent stop() can still flip `started`
        // (polled by the loop above) to break us out of waiting — no deadlock.
        KitManager.lifecycleMutex.withLock {
            if (!started) return  // stop() superseded us before we opened anything
            core.setConnectingState(waiting = false)
            startCore()
        }
    }

    private suspend fun _stop() {
        if (!started) return
        started = false
        // Same lock _start() uses: an in-flight startCore() finishes first, so we
        // never tear down a wallet mid-open. stopCore() always runs: every started
        // wallet is stopped, no skipping. The lifecycle scope stays alive so the
        // kit can be started again.
        KitManager.lifecycleMutex.withLock {
            stopCore()
            KitManager.removeRunning(kitId)
        }
    }

    // Never throws: every failure ends up published via syncStateFlow as
    // NotSynced.StartError.
    private fun startCore(): Boolean {
        try {
            try {
                core.start()
            } catch (_: RestoreHeightDontMatchException) {
                recreateWalletAndStart()
            } catch (e: ZanoException) {
                // WRONG_PASSWORD: no password the kit was given opens the file, so nothing in
                // it can be read any more
                if (e.message in WalletFileOpening.UNREADABLE) {
                    recreateWalletAndStart()
                } else {
                    throw e
                }
            }
            return true
        } catch (e: Exception) {
            // core.start() publishes StartError itself before rethrowing; setting it
            // here as well covers exceptions thrown by the recreate path.
            core.setStartError(e.message ?: e.javaClass.simpleName)
            return false
        }
    }

    private fun recreateWalletAndStart() {
        File(core.walletDirPath()).deleteRecursively()
        storage.clearAll()
        core.start()
    }

    private fun stopCore() {
        runCatching { core.stop() }
    }

    fun store() { lifecycleScope.launch { runCatching { core.store() } } }

    fun refresh() = core.refresh()

    // Sending

    suspend fun send(
        toAddress: String,
        assetId: String = ZANO_ASSET_ID,
        amount: SendAmount,
        priority: SendPriority = SendPriority.default,
        memo: String? = null,
    ): SendResult {
        val fee = estimateFee(priority)
        val amountValue = when (val value = amountToSend(assetId, amount, fee)) {
            is AmountToSend.Value -> value.amount
            is AmountToSend.None -> return value.result
        }
        return core.send(toAddress, assetId, amountValue, fee, memo)
    }

    /**
     * Sends from a watch-only wallet ([ZanoWallet.WatchOnly]), as [send] does from a wallet
     * that holds its spend key. The wallet builds the transfer; it is signed with [secretKey]
     * in a wallet the engine makes in memory for this call, and the watch-only wallet hands
     * it to the daemon. The secret key reaches no file.
     *
     * @param secretKey from [secretKey], the key of this wallet. It is the caller's: the kit
     * keeps no reference to it past this call, and the caller wipes it.
     */
    suspend fun send(
        toAddress: String,
        assetId: String = ZANO_ASSET_ID,
        amount: SendAmount,
        priority: SendPriority = SendPriority.default,
        memo: String? = null,
        secretKey: ByteArray,
    ): SendResult = withContext(Dispatchers.IO) {
        try {
            requireOwnSecretKey(secretKey)
        } catch (e: IllegalArgumentException) {
            return@withContext SendResult.NotSent(SendResult.Reason.Failed, e.message)
        } catch (e: ZanoException) {
            return@withContext SendResult.NotSent(SendResult.Reason.Failed, e.message)
        }
        val fee = estimateFee(priority)
        val amountValue = when (val value = amountToSend(assetId, amount, fee)) {
            is AmountToSend.Value -> value.amount
            is AmountToSend.None -> return@withContext value.result
        }
        core.sendSigned(toAddress, assetId, amountValue, fee, memo) { unsigned ->
            ZanoWalletApi.signTransfer(secretKey, unsigned)
        }
    }

    /**
     * Has a watch-only wallet learn which of its outputs are spent. It tells a spent output
     * from an unspent one only by its key image, which takes the secret key to make, and
     * until then counts spent outputs in its balance. The wallet keeps the key images of
     * what it sends itself, so this is for a wallet that was built anew ([builtAnewFlow])
     * after it had sent, and for what was spent from elsewhere.
     *
     * The wallet is closed, given the key images of all it has seen, and opened again; it
     * then syncs from its start once more, which takes as long as its first sync. Call it
     * when the wallet is synced: outputs it has not seen yet get no key image.
     *
     * @param secretKey as in [send].
     * @throws ZanoException with the reason when the wallet did not take the key images.
     * @throws IllegalStateException when the wallet is not started.
     */
    suspend fun importKeyImages(secretKey: ByteArray) = withContext(lifecycleDispatcher) {
        requireOwnSecretKey(secretKey)
        KitManager.lifecycleMutex.withLock {
            check(started && KitManager.isRunning(kitId)) { "The wallet is not started" }
            stopCore()
            try {
                core.restoreKeyImages(secretKey)
            } finally {
                startCore()
            }
        }
    }

    // A key of another wallet would sign nothing the daemon takes; it is refused before a
    // transfer is built for it
    private fun requireOwnSecretKey(secretKey: ByteArray) {
        val ownAddress = core.watchOnlyAddress ?: throw ZanoException("The wallet holds its spend key")
        requireSecretKey(secretKey)
        val address = ZanoWalletApi.trackingSeed(secretKey, 0).substringBefore(":")
        if (address != ownAddress) throw ZanoException("The secret key is not this wallet's")
    }

    private sealed class AmountToSend {
        class Value(val amount: Long) : AmountToSend()
        class None(val result: SendResult) : AmountToSend()
    }

    private fun amountToSend(assetId: String, amount: SendAmount, fee: Long): AmountToSend = when (amount) {
        is SendAmount.Value -> AmountToSend.Value(amount.amount)
        is SendAmount.All -> {
            val bal = core.getBalance(assetId)
            val spendable = bal?.let { if (assetId == ZANO_ASSET_ID) it.unlocked - fee else it.unlocked }
            when {
                spendable == null ->
                    AmountToSend.None(SendResult.NotSent(SendResult.Reason.Failed, "No balance for asset $assetId"))
                spendable <= 0 ->
                    AmountToSend.None(SendResult.NotSent(SendResult.Reason.InsufficientFunds, "Insufficient funds"))
                else -> AmountToSend.Value(spendable)
            }
        }
    }

    // Daemon

    /** The daemon the wallet syncs from. It changes when [setDaemonAddress] is called, and when
     *  a send had to move to one of the fallback daemons. */
    val daemonAddressFlow: StateFlow<String> get() = core.daemonAddressFlow

    /** Moves the wallet to another daemon without closing it. */
    fun setDaemonAddress(address: String) = core.setDaemonAddress(address)

    fun estimateFee(priority: SendPriority = SendPriority.default): Long =
        ZanoWalletApi.getCurrentTxFee(priority.value)

    fun statusInfo(): Map<String, Any> {
        val info = LinkedHashMap<String, Any>()
        info["Sync State"] = syncStateFlow.value.toString()
        info["Last Block Height"] = lastBlockHeight ?: 0L
        info["Daemon Height"] = daemonBlockHeight ?: 0L
        info["Restore Height"] = core.restoreHeight
        info["Is Daemon Connected"] = core.isDaemonConnected
        info["Is In Long Refresh"] = core.isInLongRefresh
        info["Network"] = core.networkType.name
        info["Node"] = core.daemonAddress
        return info
    }
}
