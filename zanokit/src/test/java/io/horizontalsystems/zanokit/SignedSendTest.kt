package io.horizontalsystems.zanokit

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SignedSendTest {

    private var built = 0
    private val signedFrom = mutableListOf<String>()
    private val submitted = mutableListOf<String>()

    // What each call of the step does, in turn
    private val builds = ArrayDeque<() -> String>()
    private val submits = ArrayDeque<(String) -> String>()

    private val signedSend = SignedSend(
        buildUnsigned = {
            built++
            builds.removeFirst()()
        },
        sign = {
            signedFrom.add(it)
            "signed($it)"
        },
        submit = {
            submitted.add(it)
            submits.removeFirst()(it)
        },
    )

    private val daemons = mutableListOf<String>()

    private fun send(): SendResult = runBlocking {
        SendFlow(
            transfer = signedSend::transfer,
            otherDaemonThatAnswers = { "other" },
            setDaemon = { daemons.add(it) },
            deliver = { Delivery.Unsettled },
        ).run()
    }

    @Test
    fun aTransfer_isBuiltSignedAndSubmitted() {
        builds.add { "unsigned" }
        submits.add { "hash" }

        assertEquals("hash", signedSend.transfer())
        assertEquals(listOf("unsigned"), signedFrom)
        assertEquals(listOf("signed(unsigned)"), submitted)
    }

    @Test
    fun aDaemonThatDoesNotAnswerTheBuild_isFollowedByABuildOnAnother() {
        builds.add { throw NodeUnreachableException("no connection to daemon, request = getrandom_outs3.bin") }
        builds.add { "unsigned" }
        submits.add { "hash" }

        assertEquals("hash", (send() as SendResult.Sent).transactionHash)
        assertEquals(2, built)
        assertEquals(listOf("other"), daemons)
        assertEquals(listOf("unsigned"), signedFrom)
    }

    @Test
    fun aDaemonThatDoesNotAnswerBeforeTheBroadcast_isFollowedByTheSameSignedTransferOnAnother() {
        builds.add { "unsigned" }
        submits.add { throw NodeUnreachableException("no connection to daemon, request = call_COMMAND_RPC_COMMAND_RPC_CHECK_KEYIMAGES") }
        submits.add { "hash" }

        assertEquals("hash", (send() as SendResult.Sent).transactionHash)
        assertEquals(1, built)
        assertEquals(listOf("unsigned"), signedFrom)
        assertEquals(listOf("signed(unsigned)", "signed(unsigned)"), submitted)
    }

    @Test
    fun aTransferThatIsNotSigned_isNotSubmitted() {
        val failing = SignedSend(
            buildUnsigned = { "unsigned" },
            sign = { throw ZanoException("sign: keys missmatch") },
            submit = { error("submitted") },
        )

        val result = runBlocking {
            SendFlow(failing::transfer, { null }, {}, { Delivery.Unsettled }).run()
        } as SendResult.NotSent

        assertEquals(SendResult.Reason.Failed, result.reason)
    }

    @Test
    fun anUnsignedTransfer_isReadFromTheWalletsAnswer() {
        assertEquals("0a0b", parseUnsignedTransferResponse("""{"id":0,"jsonrpc":"2.0","result":{"tx_hash":"","tx_size":0,"tx_unsigned_hex":"0a0b"}}"""))
    }

    @Test
    fun anAnswerWithoutAnUnsignedTransfer_isAFailure_notAnUnknownOutcome() {
        // What a wallet that holds its spend key answers, and no answer at all
        val sent = """{"id":0,"jsonrpc":"2.0","result":{"tx_hash":"${"ab".repeat(32)}","tx_size":1}}"""
        assertThrows(SendFailedException::class.java) { parseUnsignedTransferResponse(sent) }
        assertThrows(SendFailedException::class.java) { parseUnsignedTransferResponse(null) }
        assertThrows(SendFailedException::class.java) { parseUnsignedTransferResponse("not json") }
    }

    @Test
    fun aBuildTheDaemonDidNotAnswer_canBeTriedOnAnotherDaemon() {
        // Nothing is signed yet, so a call the kit does not know by name cannot be a broadcast
        val answer = """{"error":{"code":-4,"message":"no connection to daemon, request = some_new_call"},"id":0,"jsonrpc":"2.0"}"""

        assertThrows(NodeUnreachableException::class.java) { parseUnsignedTransferResponse(answer) }
    }

    @Test
    fun theKeyImageCheckBeforeABroadcast_isACallThatOnlyReads() {
        val error = parseTransferError("no connection to daemon, request = call_COMMAND_RPC_COMMAND_RPC_CHECK_KEYIMAGES")

        assertTrue(error is NodeUnreachableException)
    }
}
