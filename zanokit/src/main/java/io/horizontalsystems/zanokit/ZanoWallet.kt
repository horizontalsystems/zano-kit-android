package io.horizontalsystems.zanokit

import io.horizontalsystems.zanokit.util.RestoreHeight

sealed class ZanoWallet {

    class Bip39(
        val mnemonic: List<String>,
        val passphrase: String,
        val creationTimestamp: Long,
    ) : ZanoWallet()

    class Legacy(
        val mnemonic: List<String>,
        val passphrase: String,
    ) : ZanoWallet()

    /**
     * A wallet without its spend key: it sees what comes in and builds its transfers, and each
     * transfer is signed with the secret key the caller brings for that one send
     * ([ZanoKit.send] with a secret key). [ZanoKit.watchOnly] makes one from the secret key.
     *
     * It tells a spent output from an unspent one only by its key image, which takes the
     * spend key to make. It keeps the key images of what it sent itself; a wallet that was
     * built anew ([ZanoKit.builtAnewFlow]) or was spent from elsewhere counts spent outputs
     * in its balance until [ZanoKit.importKeyImages].
     *
     * @param viewSecretKey the private view key as hex. It shows every incoming payment.
     */
    class WatchOnly(
        val address: String,
        val viewSecretKey: String,
        val creationTimestamp: Long,
    ) : ZanoWallet() {
        // What the engine restores a watch-only wallet from
        internal val trackingSeed: String
            get() = "$address:$viewSecretKey" + if (creationTimestamp > 0) ":$creationTimestamp" else ""
    }

    val seed: String
        get() = when (this) {
            is Bip39 -> mnemonic.joinToString(" ")
            is Legacy -> mnemonic.joinToString(" ")
            is WatchOnly -> trackingSeed
        }

    val seedPassword: String
        get() = when (this) {
            is Bip39 -> passphrase
            is Legacy -> passphrase
            is WatchOnly -> ""
        }

    val restoreHeight: Long
        get() = when (this) {
            is Bip39 -> RestoreHeight.getHeight(creationTimestamp)
            is WatchOnly -> RestoreHeight.getHeight(creationTimestamp)
            is Legacy -> {
                val timestampWord = if (mnemonic.size >= 25) mnemonic[24] else ""
                RestoreHeight.getHeight(ZanoWalletApi.getTimestampFromWord(timestampWord))
            }
        }
}
