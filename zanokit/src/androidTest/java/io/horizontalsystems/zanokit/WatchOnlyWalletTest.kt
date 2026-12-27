package io.horizontalsystems.zanokit

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.horizontalsystems.zanokit.storage.ZanoDatabase
import io.horizontalsystems.zanokit.storage.ZanoStorage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * A watch-only wallet and the calls that take its secret key, with the engine itself. No
 * daemon is needed, so no transfer is built here: that takes outputs to spend.
 */
@RunWith(AndroidJUnit4::class)
class WatchOnlyWalletTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val walletId = "watch-only-test-${UUID.randomUUID()}"
    private val databases = mutableListOf<ZanoDatabase>()

    private val secretKey = ZanoKit.secretKey(MNEMONIC, "")
    private val watchOnly = ZanoKit.watchOnly(secretKey, CREATED)

    private fun core(wallet: ZanoWallet = watchOnly): ZanoCore {
        val database = ZanoDatabase.build(context, "Zano-MainNet-$walletId").also { databases.add(it) }
        return ZanoCore(
            context, wallet, walletId, DAEMON, NetworkType.MainNet, ZanoStorage(database),
            walletPassword = PASSWORD,
        )
    }

    @After
    fun cleanUp() {
        databases.forEach { it.close() }
        context.deleteDatabase("Zano-MainNet-$walletId")
        File(context.filesDir, "ZanoKit/$walletId").deleteRecursively()
    }

    private fun <T> started(core: ZanoCore, check: (ZanoCore) -> T): T {
        core.start()
        try {
            return check(core)
        } finally {
            core.stop()
        }
    }

    @Test
    fun theWatchOnlyWallet_isTheWalletOfThePhrase_withoutItsSpendKey() {
        assertEquals(ZanoKit.address(ZanoWallet.Bip39(MNEMONIC, "", CREATED)), watchOnly.address)
        assertEquals(64, watchOnly.viewSecretKey.length)
        assertNotEquals(secretKey.joinToString("") { "%02x".format(it) }, watchOnly.viewSecretKey)
        assertEquals(watchOnly.address, ZanoKit.address(watchOnly))
    }

    @Test
    fun anotherPhrase_givesAnotherWallet() {
        val other = ZanoKit.watchOnly(ZanoKit.secretKey(OTHER_MNEMONIC, ""), CREATED)

        assertNotEquals(watchOnly.address, other.address)
        assertNotEquals(watchOnly.viewSecretKey, other.viewSecretKey)
    }

    @Test
    fun aKeyOfTheWrongLength_givesNoWallet() {
        assertThrows(IllegalArgumentException::class.java) { ZanoKit.watchOnly(ByteArray(31), CREATED) }
    }

    @Test
    fun aWatchOnlyWallet_isMadeAndOpensAgain() {
        val address = started(core()) {
            assertTrue(it.builtAnewFlow.value)
            it.receiveAddress
        }

        assertEquals(watchOnly.address, address)
        // The engine refused to open a watch-only wallet's file before patches/0009
        started(core()) {
            assertFalse(it.builtAnewFlow.value)
            assertEquals(address, it.receiveAddress)
        }
    }

    @Test
    fun aWatchOnlyWalletsFile_holdsNoSpendKey() {
        started(core()) {}

        assertTrue(started(core()) { it.fileIsWatchOnly })
    }

    @Test
    fun aWalletOfThePhrase_holdsItsSpendKey() {
        assertFalse(started(core(ZanoWallet.Bip39(MNEMONIC, "", CREATED))) { it.fileIsWatchOnly })
    }

    @Test
    fun aTransferThatIsNotOne_isNotSigned() {
        val error = assertThrows(ZanoException::class.java) { ZanoWalletApi.signTransfer(secretKey, "00ff00ff") }

        assertTrue(error.message, error.message!!.startsWith("sign:"))
        assertThrows(ZanoException::class.java) { ZanoWalletApi.signTransfer(secretKey, "not hex") }
    }

    @Test
    fun aWalletThatHasSeenNothing_takesNoKeyImages_andOpensAsBefore() {
        val address = started(core()) { it.receiveAddress }

        core().restoreKeyImages(secretKey)

        assertEquals(address, started(core()) { it.receiveAddress })
    }

    @Test
    fun keyImagesAreNotMade_withAnotherWalletsKey() {
        started(core()) {}

        assertThrows(ZanoException::class.java) {
            ZanoWalletApi.restoreKeyImages(ZanoKit.secretKey(OTHER_MNEMONIC, ""), File(core().walletDirPath(), "wallets/wallet").path, PASSWORD)
        }
        assertEquals(watchOnly.address, started(core()) { it.receiveAddress })
    }

    @Test
    fun aWalletThatHoldsItsSpendKey_isNotGivenKeyImages() {
        assertThrows(IllegalStateException::class.java) {
            core(ZanoWallet.Bip39(MNEMONIC, "", CREATED)).restoreKeyImages(secretKey)
        }
    }

    private companion object {
        // Nothing listens here: a closed port answers at once
        const val DAEMON = "http://127.0.0.1:1"
        const val PASSWORD = "f3a1c0de5b7e4d2a9c8b7a6f5e4d3c2b1a0f9e8d7c6b5a4f3e2d1c0b9a8f7e6d"
        const val CREATED = 1_750_000_000L

        // BIP39 test vectors, not wallets of anyone
        val MNEMONIC = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" ")
        val OTHER_MNEMONIC = "legal winner thank year wave sausage worth useful legal winner thank yellow".split(" ")
    }
}
