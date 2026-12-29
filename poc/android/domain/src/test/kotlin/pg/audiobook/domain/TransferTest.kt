package pg.audiobook.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import pg.audiobook.domain.IncomingTransfer.Event as In
import pg.audiobook.domain.OutgoingTransfer.Event as Out
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TransferTest {
    @Serializable
    data class Step(
        val at: Long, val event: String, val effects: List<String>, val refusal: SyncRefusal? = null,
        val needsTap: Boolean = false, val playing: Boolean = false,
    )

    @Serializable
    data class TransferCase(val name: String, val role: String, val steps: List<Step>)

    @Serializable
    data class PrepareCase(
        val name: String, val busy: Boolean, val recognizing: Boolean, val copy: String, val isOpen: Boolean,
        val question: Boolean, val saved: Boolean, val device: SyncRefusal?, val refusal: SyncRefusal?,
    )

    private inline fun <reified T> cases(file: String): List<T> =
        Json.decodeFromString<List<T>>(File(System.getProperty("sharedCases"), file).readText()).also { assertTrue(it.isNotEmpty()) }

    private fun outgoing(step: Step): Out = when (step.event) {
        "WAITING" -> Out.Waiting
        "READY" -> Out.Ready
        "REFUSED" -> Out.Refused(step.refusal)
        "CANCELLED" -> Out.Cancelled
        "FAILED" -> Out.Failed
        "INTERRUPTED" -> Out.Interrupted
        "STARTED" -> Out.Started
        "notSaved" -> Out.NotSaved
        "stopped" -> Out.Stopped
        "touched" -> Out.Touched
        "disconnected" -> Out.Disconnected
        "connected" -> Out.Connected
        "tick" -> Out.Tick
        else -> error(step.event)
    }

    private fun incoming(step: Step): In = when (step.event) {
        "REFUSED" -> In.Refused(step.refusal)
        "offered" -> In.Offered
        "checked" -> In.Checked(step.refusal, step.needsTap)
        "tap" -> In.Tapped(step.refusal)
        "start" -> In.Start(step.refusal)
        "grows" -> In.Grows
        "saved" -> In.Saved
        "notSaved" -> In.NotSaved
        "CANCEL" -> In.Cancel
        "disturbed" -> In.Disturbed
        "acted" -> In.Acted
        "closed" -> In.Closed
        "disconnected" -> In.Disconnected
        "tick" -> In.Tick
        else -> error(step.event)
    }

    @Test
    fun `transfers match shared cases`() = cases<TransferCase>("transfer.json").forEach { case ->
        var source: OutgoingTransfer? = null
        var receiver: IncomingTransfer? = null
        for (step in case.steps) {
            val effects = when {
                case.role == "source" && step.event == "begin" -> {
                    source = OutgoingTransfer("t", step.at)
                    listOf(TransferEffect.Do.PREPARE)
                }
                case.role == "source" && step.event == "restored" -> {
                    source = OutgoingTransfer.restored("t")
                    emptyList()
                }
                case.role == "source" -> assertNotNull(source).on(outgoing(step), step.at, step.playing)
                step.event == "take" -> {
                    receiver = IncomingTransfer.taking("t", step.at)
                    listOf(TransferEffect.Do.TAKE)
                }
                step.event == "offered" && receiver == null -> {
                    receiver = IncomingTransfer.offered("t")
                    emptyList()
                }
                else -> assertNotNull(receiver).on(incoming(step), step.at)
            }
            assertEquals(step.effects, effects.map { it.toString() }, "${case.name}, ${step.at} ${step.event}")
        }
    }

    @Test
    fun `prepare refusal matches shared cases`() = cases<PrepareCase>("transfer-prepare.json").forEach {
        val copy = CopyMatch.valueOf(it.copy.uppercase())
        assertEquals(it.refusal, prepareRefusal(it.busy, it.recognizing, copy, it.isOpen, it.question, it.saved, it.device), it.name)
    }
}
