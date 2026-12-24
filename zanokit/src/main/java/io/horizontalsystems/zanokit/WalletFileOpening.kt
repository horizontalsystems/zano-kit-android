package io.horizontalsystems.zanokit

import org.json.JSONObject
import java.io.File

/**
 * Opens a wallet file with its password in the engine, which has to be initialised on the
 * wallet's directory. A file that still has the legacy password is given the new one first:
 * see [WalletPasswordChange].
 *
 * @param open opens the file with a password and gives the engine's answer.
 */
internal class WalletFileOpening(
    private val walletFile: File,
    private val open: (String) -> String?,
) {
    /**
     * The engine's answer to the open that stands. It is an error when neither password opens
     * the file: the answer to the first open then, which says why.
     *
     * A wallet that opens with the legacy password and could not be given the new one is not
     * that. Its file is left as it was and this throws, so the next start tries again. The
     * same goes for a legacy open that failed for another reason than the file itself.
     */
    fun open(password: String, legacyPassword: String?): String? {
        val change = WalletPasswordChange(walletFile, engine)

        val response = open(password)
        if (isOpened(response)) {
            change.confirm()
            return response
        }

        val legacy = legacyPassword?.takeIf { it != password } ?: return response

        return when (change.run(legacy, password)) {
            WalletPasswordChange.Result.NotOpened -> response
            WalletPasswordChange.Result.Failed -> throw ZanoException("The wallet's password was not changed")
            WalletPasswordChange.Result.Changed -> {
                val reopened = open(password)
                if (!isOpened(reopened)) {
                    change.putBack()
                    throw ZanoException("The wallet did not open with its password")
                }
                change.confirm()
                reopened
            }
        }
    }

    private val engine = object : WalletPasswordChange.Engine {
        override fun changePassword(from: String, to: String): WalletPasswordChange.Result {
            val id = try {
                openedWallet(open(from)).getLong("wallet_id")
            } catch (e: Exception) {
                // Only these say that the file is of no use with this password. Any other
                // failure may pass, and the file may well open the next time
                return if (e.message in UNREADABLE) WalletPasswordChange.Result.NotOpened else WalletPasswordChange.Result.Failed
            }
            // The close is what writes the file. Whether it did is seen when the wallet is
            // opened with the new password, which comes next
            return try {
                if (ZanoWalletApi.resetWalletPassword(id, to)) {
                    WalletPasswordChange.Result.Changed
                } else {
                    WalletPasswordChange.Result.Failed
                }
            } finally {
                ZanoWalletApi.closeWallet(id)
            }
        }
    }

    companion object {
        /** The engine's errors for a file that cannot be read: with this password, or at all. */
        val UNREADABLE = listOf("INVALID_FILE", "FAILED_TO_LOAD_FILE", "WRONG_PASSWORD")

        fun isOpened(response: String?) = runCatching { openedWallet(response) }.isSuccess

        /** The result of an open or a restore that left a wallet open in the engine. */
        fun openedWallet(response: String?): JSONObject {
            response ?: throw ZanoException("Failed to open/restore wallet")

            // Check for error in response (e.g. WRONG_SEED)
            val parsed = JSONObject(response)
            val errorCode = parsed.optJSONObject("error")?.optString("code")
            if (!errorCode.isNullOrEmpty() && errorCode != "0") {
                throw ZanoException(errorCode)
            }

            // The answer is not quoted: with a result in it, it carries the wallet's keys
            val result = parsed.optJSONObject("result") ?: throw ZanoException("No result in open/restore response")
            if (result.optLong("wallet_id", -1) < 0) throw ZanoException("Invalid wallet_id in open/restore response")
            return result
        }

        /**
         * Gives every wallet file of [walletId] its password, for a wallet no kit is running.
         * The caller has the engine to itself. True when each file opens with [password] now.
         */
        fun setPassword(walletRoot: File, password: String, legacyPassword: String?): Boolean {
            val dirs = walletRoot.listFiles { file -> file.isDirectory && file.name.startsWith("network_") }.orEmpty()
            var allSet = true
            for (dir in dirs.map { File(it, "zano_core") }) {
                // The two places a wallet file can be in: see ZanoCore.doStart()
                val files = listOf(File(dir, "wallets/wallet") to "wallet", File(dir, "wallet") to File(dir, "wallet").path)
                for ((file, path) in files.filter { it.first.isFile }) {
                    // Opening a wallet needs no daemon, so the engine is given none
                    ZanoWalletApi.init("http://127.0.0.1", "1", dir.path, 0)
                    try {
                        val opening = WalletFileOpening(file) { ZanoWalletApi.openWallet(path, it) }
                        val opened = runCatching { openedWallet(opening.open(password, legacyPassword)) }.getOrNull()
                        if (opened != null) ZanoWalletApi.closeWallet(opened.getLong("wallet_id")) else allSet = false
                    } finally {
                        ZanoWalletApi.deinit()
                    }
                }
            }
            return allSet
        }
    }
}
