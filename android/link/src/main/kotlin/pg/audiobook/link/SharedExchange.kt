package pg.audiobook.link

import java.util.Base64
import pg.audiobook.domain.Copies
import pg.audiobook.domain.SharedPart
import pg.audiobook.domain.SyncedBooks

/**
 * Brings the shared data of both devices together over one connection. Each side sends what the other has not received,
 * one portion at a time, and goes on with changes made later. The same on both devices.
 */
internal class SharedExchange(
    private val books: SyncedBooks, private val partner: Greeting, private val send: (LinkMessage) -> Unit,
    /** Both sides have everything from before the connection, so the files of every book are known in their order. */
    private val onReady: suspend () -> Unit,
    /** The other device has just learned about these editions. */
    private val onAnnounced: suspend (List<String>) -> Unit,
) {
    private var sent = partner.received[books.installation] ?: 0
    private var target = sent
    private var sentCopies: Map<String, Copies>? = null
    private val waiting = ArrayDeque<SharedPart>()
    private var inFlight: LinkMessage? = null
    private val announced = mutableListOf<String>()

    /** A received portion whose pictures are still on their way. */
    private class Incomplete(val message: LinkMessage, val part: SharedPart, val covers: ArrayDeque<String>)

    private var incomplete: Incomplete? = null
    private var hasSentAll = false
    private var hasReceivedAll = false
    val isReady get() = hasSentAll && hasReceivedAll

    suspend fun pump() {
        if (inFlight != null) return
        if (waiting.isEmpty() && !collect()) return
        val part = waiting.removeFirst()
        announced += part.editions.map { it.uid }
        inFlight = message("SHARED", LinkBody(shared = part)).also(send)
    }

    /** `false` when there is nothing to send. */
    private suspend fun collect(): Boolean {
        val copies = books.copies()
        val series = books.changedSince(sent) ?: return false
        val known = sentCopies
        val changed = if (known == null) copies
        else copies.filter { (uid, state) -> known[uid] != state } + (known.keys - copies.keys).associateWith { Copies.NONE } +
            // The other device may not have known these books when it heard about their files.
            series.parts.flatMap { part -> part.editions.map { it.uid } }.associateWith { copies[it] ?: Copies.NONE }
        if (known != null && series.isEmpty && changed.isEmpty()) return false
        sentCopies = copies
        target = series.seq
        waiting += series.parts.dropLast(1)
        waiting += series.parts.last().copy(copies = changed, areCopiesComplete = known == null)
        return true
    }

    /** `false` when the message is damaged or cannot be saved, so the connection has to close. */
    suspend fun handle(message: LinkMessage): Boolean {
        when (message.type) {
            "SHARED" -> {
                val part = message.body.shared ?: return false
                if (!part.isValid || incomplete != null) return false
                incomplete = Incomplete(message, part, ArrayDeque(books.missingCovers(part)))
                return askForCover()
            }
            "SHARED_ACK" -> {
                if (message.re != inFlight?.id) return true
                inFlight = null
                if (waiting.isEmpty()) {
                    sent = target
                    val wasReady = isReady
                    hasSentAll = true
                    val editions = announced.toList()
                    announced.clear()
                    if (!wasReady && isReady) onReady() else if (wasReady && editions.isNotEmpty()) onAnnounced(editions)
                }
                pump()
            }
            "COVER_GET" -> {
                val hash = message.body.cover ?: return false
                val jpeg = books.cover(hash)?.let { Base64.getEncoder().encodeToString(it) }
                send(message("COVER", LinkBody(cover = hash, jpeg = jpeg), message.id))
            }
            "COVER" -> {
                val waits = incomplete ?: return true
                val hash = waits.covers.firstOrNull() ?: return true
                if (message.body.cover != hash) return true
                val jpeg = try {
                    message.body.jpeg?.let { Base64.getDecoder().decode(it) }
                } catch (_: IllegalArgumentException) {
                    return false
                }
                if (jpeg != null && !books.saveCover(hash, jpeg)) return false
                waits.covers.removeFirst()
                return askForCover()
            }
        }
        return true
    }

    private suspend fun askForCover(): Boolean {
        val waits = incomplete ?: return true
        waits.covers.firstOrNull()?.let {
            send(message("COVER_GET", LinkBody(cover = it)))
            return true
        }
        if (!books.take(waits.part, partner.installation)) return false
        incomplete = null
        send(message("SHARED_ACK", re = waits.message.id))
        if (waits.part.seq != null && !hasReceivedAll) {
            hasReceivedAll = true
            if (isReady) onReady()
        }
        // What came may have to go back under a new number.
        pump()
        return true
    }

    companion object {
        val TYPES = setOf("SHARED", "SHARED_ACK", "COVER_GET", "COVER")
    }
}
