package io.horizontalsystems.zanokit

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * A transfer the engine built and signed, taken from the error of a broadcast that did not end
 * in a clear answer.
 *
 * @param blobHex the signed transaction, or null when the engine gave only its id.
 */
internal class SignedTransfer(val hash: String, val blobHex: String?)

/**
 * The SOCKS proxy the JVM is set to use, which an embedded Tor installs: the one the engine is
 * given at start. [Proxy.NO_PROXY] when none is set. The address is left unresolved, so host
 * names are looked up by the proxy and not on the device.
 */
internal fun jvmSocksProxy(): Proxy {
    val host = System.getProperty("socksProxyHost").orEmpty()
    if (host.isEmpty()) return Proxy.NO_PROXY

    // Same default as the JVM's own SOCKS sockets when only the host is set
    val rawPort = System.getProperty("socksProxyPort")
    val port = if (rawPort == null) 1080 else rawPort.toIntOrNull() ?: -1
    // Fail rather than connect in a way that differs from what the JVM proxy settings ask for
    if (port !in 1..65535) throw ZanoException("Invalid SOCKS proxy port: $rawPort")

    return Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(host, port))
}

/**
 * The two daemon calls a transfer is settled with, made by the kit itself and not through the
 * wallet engine, so they can go to a daemon the wallet is not connected to.
 *
 * @param proxy where every request goes through. It is set on the client, which then never
 * connects any other way: with a SOCKS proxy that does not answer the calls fail.
 */
internal class DaemonRpc(proxy: Proxy, timeoutMs: Long = TIMEOUT_MS) {

    private val client = OkHttpClient.Builder()
        .proxy(proxy)
        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .build()

    /** Hands the daemon a signed transaction. True only when it answers that it took it. */
    suspend fun broadcast(daemonAddress: String, blobHex: String): Boolean {
        val params = JSONObject().put("tx_as_hex", blobHex)
        val result = call(daemonAddress, "sendrawtransaction", params)?.optJSONObject("result")
        return result?.optString("status") == STATUS_OK
    }

    /**
     * Whether the daemon has the transaction, in a block or in its pool. Null when it did not
     * say: it could not be reached, or it answered something else, as a daemon that is busy does.
     */
    suspend fun hasTransaction(daemonAddress: String, hash: String): Boolean? {
        val params = JSONObject().put("tx_hash", hash)
        val answer = call(daemonAddress, "get_tx_details", params) ?: return null
        val result = answer.optJSONObject("result")
        return when {
            result?.optString("status") == STATUS_OK && result.optJSONObject("tx_info") != null -> true
            answer.optJSONObject("error")?.optInt("code") == CODE_NOT_FOUND -> false
            else -> null
        }
    }

    // Cancelling the coroutine cancels the request in flight, so a caller's deadline is not
    // held up by a daemon that never answers
    private suspend fun call(daemonAddress: String, method: String, params: JSONObject): JSONObject? {
        val request = try {
            val body = JSONObject().put("jsonrpc", "2.0").put("id", 0).put("method", method).put("params", params)
            Request.Builder()
                .url(NodePinger.url(daemonAddress))
                .post(body.toString().toRequestBody(jsonMediaType))
                .build()
        } catch (_: Exception) {
            return null
        }

        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resume(null)

                override fun onResponse(call: Call, response: Response) {
                    val answer = try {
                        response.use { it.body?.string()?.takeIf { _ -> it.isSuccessful }?.let(::JSONObject) }
                    } catch (_: Exception) {
                        null
                    }
                    continuation.resume(answer)
                }
            })
        }
    }

    companion object {
        private const val TIMEOUT_MS = 8_000L
        private const val STATUS_OK = "OK"

        // The daemon's CORE_RPC_ERROR_CODE_NOT_FOUND: "tx is not found"
        private const val CODE_NOT_FOUND = -14
        private val jsonMediaType = "application/json".toMediaType()
    }
}

/** What the daemons made of a transfer the kit tried to settle. */
internal sealed class Delivery {
    /** This daemon took the transfer or has it: it is in the network. */
    data class Taken(val daemonAddress: String) : Delivery()

    /**
     * The wallet's own daemon answered that it does not have the transfer. Only said of a
     * transfer that daemon refused: it is the one a broadcast would have reached.
     */
    object NotFound : Delivery()

    /** No daemon took it or has it, and none could say it is not out there. */
    object Unsettled : Delivery()
}

/**
 * Settles a transfer whose broadcast did not end in a clear answer: the daemon may have taken
 * it, or not. The same signed transaction is handed to each daemon in turn, which cannot pay
 * twice, and each is asked whether it has it. One daemon that took it or has it is enough: the
 * transfer is in the network.
 *
 * @param ownDaemon the daemon the wallet is on, which the engine broadcast through.
 * @param otherDaemons the other daemons the kit may use, in order.
 */
internal class TransferDelivery(
    private val broadcast: suspend (daemonAddress: String, blobHex: String) -> Boolean,
    private val hasTransaction: suspend (daemonAddress: String, hash: String) -> Boolean?,
    private val ownDaemon: String,
    private val otherDaemons: List<String>,
    private val timeoutMs: Long = TIMEOUT_MS,
) {
    constructor(rpc: DaemonRpc, ownDaemon: String, otherDaemons: List<String>) :
        this(rpc::broadcast, rpc::hasTransaction, ownDaemon, otherDaemons)

    suspend fun deliver(transfer: SignedTransfer): Delivery =
        withTimeoutOrNull(timeoutMs) {
            if (transfer.blobHex == null) lookUp(transfer.hash) else handOver(transfer.hash, transfer.blobHex)
        } ?: Delivery.Unsettled

    // An unanswered broadcast. The other daemons first: the wallet's own has just failed to
    // answer, and a transaction any daemon takes reaches the rest of the network. A daemon
    // answers a transaction it already holds in a block with a refusal, so a broadcast that
    // was not taken is followed by the question.
    private suspend fun handOver(hash: String, blobHex: String): Delivery =
        (otherDaemons + ownDaemon)
            .firstOrNull { broadcast(it, blobHex) || hasTransaction(it, hash) == true }
            ?.let { Delivery.Taken(it) }
            ?: Delivery.Unsettled

    // A transaction the wallet's daemon refused, which comes without its bytes. That daemon is
    // the one an earlier broadcast would have reached, so its answer settles it; the others are
    // asked only when it gives none.
    private suspend fun lookUp(hash: String): Delivery =
        when (hasTransaction(ownDaemon, hash)) {
            true -> Delivery.Taken(ownDaemon)
            false -> Delivery.NotFound
            null -> otherDaemons.firstOrNull { hasTransaction(it, hash) == true }?.let { Delivery.Taken(it) }
                ?: Delivery.Unsettled
        }

    companion object {
        private const val TIMEOUT_MS = 30_000L
    }
}

/**
 * One send, start to end, with what the kit does about a daemon that fails.
 *
 * Before the broadcast nothing was sent, so the wallet moves to another daemon and the transfer
 * is built again there, once. After a broadcast that did not end in a clear answer the same
 * signed transaction is settled with the daemons, and the wallet follows it to the daemon that
 * has it. Nothing is ever built a second time once a broadcast may have gone out.
 *
 * @param transfer builds, signs and broadcasts through the wallet's daemon; gives the id.
 * @param otherDaemonThatAnswers another daemon the kit may use that is ready, or null.
 * @param deliver see [TransferDelivery.deliver].
 */
internal class SendFlow(
    private val transfer: suspend () -> String,
    private val otherDaemonThatAnswers: suspend () -> String?,
    private val setDaemon: (String) -> Unit,
    private val deliver: suspend (SignedTransfer) -> Delivery,
) {
    suspend fun run(): SendResult =
        try {
            SendResult.Sent(transferOnAWorkingDaemon())
        } catch (error: InsufficientFundsException) {
            SendResult.NotSent(SendResult.Reason.InsufficientFunds, error.message)
        } catch (error: NodeUnreachableException) {
            SendResult.NotSent(SendResult.Reason.NodeUnreachable, error.message)
        } catch (error: BroadcastUnconfirmedException) {
            SendResult.Unknown(error.transfer?.hash, error.message)
        } catch (error: ZanoException) {
            SendResult.NotSent(SendResult.Reason.Failed, error.message)
        }

    private suspend fun transferOnAWorkingDaemon(): String =
        try {
            settledTransfer()
        } catch (error: NodeUnreachableException) {
            val other = otherDaemonThatAnswers() ?: throw error
            setDaemon(other)
            settledTransfer()
        }

    private suspend fun settledTransfer(): String =
        try {
            transfer()
        } catch (error: ZanoException) {
            // The daemon may have taken the transaction although the wallet was told it failed:
            // its answer was lost, or it refused a repeat of a broadcast it already had. The
            // engine names the transaction, so it is settled with the daemons directly.
            val signed = error.transfer ?: throw error
            when (val delivery = deliver(signed)) {
                is Delivery.Taken -> {
                    setDaemon(delivery.daemonAddress)
                    signed.hash
                }
                // The daemon that refused it does not have it: it never went out
                Delivery.NotFound -> throw error
                // No daemon said. A refusal is then no proof either: it may be out there
                Delivery.Unsettled -> throw error as? BroadcastUnconfirmedException
                    ?: BroadcastUnconfirmedException(error.message, signed)
            }
        }
}

/**
 * One transfer of a watch-only wallet on its way out: built and signed once, then handed to
 * as many daemons as the send goes through. The wallet sets outputs aside when it builds a
 * transfer, and a transfer signed twice would be two transactions, so nothing is built again
 * once there is a signed one.
 *
 * @param buildUnsigned the watch-only wallet builds the transfer; nothing is sent.
 * @param sign what holds the spend key signs it.
 * @param submit the watch-only wallet hands the signed transfer to its daemon; gives the id.
 */
internal class SignedSend(
    private val buildUnsigned: () -> String,
    private val sign: (txUnsignedHex: String) -> String,
    private val submit: (txSignedHex: String) -> String,
) {
    private var signed: String? = null

    fun transfer(): String {
        val transfer = signed ?: sign(buildUnsigned()).also { signed = it }
        return submit(transfer)
    }
}
