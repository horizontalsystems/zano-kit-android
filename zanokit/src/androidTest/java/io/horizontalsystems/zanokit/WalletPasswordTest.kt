package io.horizontalsystems.zanokit

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.horizontalsystems.zanokit.storage.ZanoDatabase
import io.horizontalsystems.zanokit.storage.ZanoStorage
import kotlinx.coroutines.runBlocking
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

/** The wallet file and its password, with the engine itself. No daemon is needed. */
@RunWith(AndroidJUnit4::class)
class WalletPasswordTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val walletId = "password-test-${UUID.randomUUID()}"
    private val wallet = ZanoWallet.Bip39(MNEMONIC, "", creationTimestamp = 1_750_000_000)
    private val databases = mutableListOf<ZanoDatabase>()

    private val otherWalletId = "password-test-other-${UUID.randomUUID()}"
    private val otherWallet = ZanoWallet.Bip39(OTHER_MNEMONIC, "", creationTimestamp = 1_750_000_000)

    private fun core(
        password: String,
        legacyPassword: String? = null,
        walletId: String = this.walletId,
        wallet: ZanoWallet = this.wallet,
    ): ZanoCore {
        val database = ZanoDatabase.build(context, "Zano-MainNet-$walletId").also { databases.add(it) }
        return ZanoCore(
            context, wallet, walletId, DAEMON, NetworkType.MainNet, ZanoStorage(database),
            walletPassword = password, legacyWalletPassword = legacyPassword,
        )
    }

    private fun walletFile(core: ZanoCore) = File(core.walletDirPath(), "wallets/wallet")

    @After
    fun cleanUp() {
        databases.forEach { it.close() }
        context.deleteDatabase("Zano-MainNet-$walletId")
        File(context.filesDir, "ZanoKit/$walletId").deleteRecursively()
        context.deleteDatabase("Zano-MainNet-$otherWalletId")
        File(context.filesDir, "ZanoKit/$otherWalletId").deleteRecursively()
    }

    private fun <T> started(core: ZanoCore, check: (ZanoCore) -> T): T {
        core.start()
        try {
            return check(core)
        } finally {
            core.stop()
        }
    }

    private fun startFails(core: ZanoCore): String? {
        val error = assertThrows(ZanoException::class.java) { core.start() }
        core.stop()
        return error.message
    }

    @Test
    fun aNewWallet_opensOnlyWithItsPassword() {
        val address = started(core(PASSWORD)) {
            assertTrue(it.openedWithPasswordFlow.value)
            it.receiveAddress
        }

        assertEquals("WRONG_PASSWORD", startFails(core("")))
        assertEquals("WRONG_PASSWORD", startFails(core("another password")))
        assertEquals(address, started(core(PASSWORD)) { it.receiveAddress })
    }

    @Test
    fun aWalletMadeWithTheEmptyPassword_isGivenThePasswordWhenItIsOpened() {
        val address = started(core("")) {
            assertFalse(it.openedWithPasswordFlow.value)
            it.receiveAddress
        }

        val migrated = core(PASSWORD, legacyPassword = "")
        started(migrated) {
            assertTrue(it.openedWithPasswordFlow.value)
            assertEquals(address, it.receiveAddress)
        }
        assertFalse(File(walletFile(migrated).path + WalletPasswordChange.KEPT_SUFFIX).exists())

        assertEquals("WRONG_PASSWORD", startFails(core("")))
        // No legacy password is needed from here on
        assertEquals(address, started(core(PASSWORD)) { it.receiveAddress })
    }

    @Test
    fun aWalletMadeWithTheEmptyPassword_doesNotOpen_whenNoLegacyPasswordIsGiven() {
        started(core("")) { }

        assertEquals("WRONG_PASSWORD", startFails(core(PASSWORD)))
        // and it is left as it was
        started(core("")) { }
    }

    // What an interrupted change leaves: the file as it was, kept beside one nothing opens
    @Test
    fun aChangeThatWasCutShort_isMadeAgainFromTheKeptFile() {
        val first = core("")
        val address = started(first) { it.receiveAddress }
        val file = walletFile(first)
        file.copyTo(File(file.path + WalletPasswordChange.KEPT_SUFFIX))
        file.writeBytes(ByteArray(file.length().toInt()) { 7 })

        started(core(PASSWORD, legacyPassword = "")) {
            assertEquals(address, it.receiveAddress)
        }

        assertFalse(File(file.path + WalletPasswordChange.KEPT_SUFFIX).exists())
        assertEquals(address, started(core(PASSWORD)) { it.receiveAddress })
    }

    // The engine is one for the whole process. Left on the directory of a wallet whose start
    // failed, it would open that wallet's file for the next one
    @Test
    fun aStartThatFailed_leavesTheEngineFreeForAnotherWallet() {
        val address = started(core(PASSWORD)) { it.receiveAddress }
        val otherAddress = started(core(OTHER_PASSWORD, walletId = otherWalletId, wallet = otherWallet)) { it.receiveAddress }
        assertNotEquals(address, otherAddress)

        assertEquals("WRONG_PASSWORD", startFails(core("another password")))

        val other = core(OTHER_PASSWORD, walletId = otherWalletId, wallet = otherWallet)
        assertEquals(otherAddress, started(other) { it.receiveAddress })
    }

    @Test
    fun aWalletThatIsNotRunning_isGivenItsPassword() = runBlocking {
        val address = started(core("")) { it.receiveAddress }
        assertTrue(walletId in ZanoKit.walletIds(context))

        assertTrue(ZanoKit.setWalletPassword(context, walletId, PASSWORD, legacyWalletPassword = ""))

        assertEquals("WRONG_PASSWORD", startFails(core("")))
        assertEquals(address, started(core(PASSWORD)) { it.receiveAddress })
        // Asked again, there is nothing to change
        assertTrue(ZanoKit.setWalletPassword(context, walletId, PASSWORD, legacyWalletPassword = ""))
        assertEquals(address, started(core(PASSWORD)) { it.receiveAddress })
    }

    @Test
    fun aWalletNeitherPasswordOpens_isNotGivenOne_andIsLeftAsItIs() = runBlocking {
        started(core("some other password")) { }

        assertFalse(ZanoKit.setWalletPassword(context, walletId, PASSWORD, legacyWalletPassword = ""))

        started(core("some other password")) { }
    }

    private companion object {
        const val DAEMON = "http://127.0.0.1:1"
        const val OTHER_PASSWORD = "9b3d6c52e8a1f4b7d0c3962e5a8b1f4c7d0e3a694f1c7a9e2b6d8035c1e4a7f0"
        val OTHER_MNEMONIC = "legal winner thank year wave sausage worth useful legal winner thank yellow".split(" ")
        const val PASSWORD = "4f1c7a9e2b6d8035c1e4a7f09b3d6c52e8a1f4b7d0c3962e5a8b1f4c7d0e3a69"

        // The BIP39 test vector everyone knows; it holds nothing
        val MNEMONIC = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" ")
    }
}
