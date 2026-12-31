package com.rfsentinel.app.link

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.rfsentinel.app.util.HwLogs
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * Commands to an RFS-32 board of the group (firmware 0.5.0 and later): start or stop watching without the phone, save
 * power, restart (0.5.5), or say how it is. Over Bluetooth or USB when the board is linked to this phone, else over LoRa through this
 * phone's node or another one's of the group, sealed with the group's key ([MeshCodec.sealCommand]). Each carries a number the board takes only when
 * it is higher than the last one, so a recorded command can't be sent again. The board answers with its state.
 */
object BoardControl {
    const val STATE = 0
    const val WATCH = 1
    const val STOP = 2
    const val SAVE_POWER = 3
    const val FULL_POWER = 4
    const val RESTART = 5

    private const val BIT_WATCHING = 1
    private const val BIT_SAVING = 2
    private const val BIT_ANSWER = 4
    private const val ANSWER_MS = 45_000L
    private const val TRIES = 2

    /** What a board said about itself; [lastSeq] is the number of the last command it took. */
    class State(val lastSeq: Long, val bits: Int, val upMinutes: Int, val battery: Int?, val sent: Long, val word: String) {
        val watching get() = bits and BIT_WATCHING != 0
        val saving get() = bits and BIT_SAVING != 0
        val answer get() = bits and BIT_ANSWER != 0
    }

    private class Waiting(val command: Int, val seq: Long, val tries: Int, val since: Long)

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val told = ConcurrentHashMap<Long, Pair<State, Long>>()
    private val waiting = ConcurrentHashMap<Long, Waiting>()
    private val problem = ConcurrentHashMap<Long, String>()

    /** The body of a state packet, after its flags and time. */
    internal fun read(body: ByteBuffer): State {
        val seq = body.int.toLong() and 0xFFFFFFFFL
        val bits = body.get().toInt() and 0xFF
        val up = body.short.toInt() and 0xFFFF
        val battery = (body.get().toInt() and 0xFF).takeIf { it <= 100 }
        val sent = body.int.toLong() and 0xFFFFFFFFL
        val word = ByteArray(body.get().toInt() and 0xFF).also { body.get(it) }
        return State(seq, bits, up, battery, sent, String(word, Charsets.US_ASCII).filter { it in 'a'..'z' })
    }

    /** The next command's number: the time, so any phone of the group can command it, but always above the last one. */
    internal fun nextSeq(nowMs: Long, last: Long) = maxOf(nowMs / 1000, last + 1).coerceAtMost(0xFFFFFFFFL)

    fun isBoard(c: Context, id: Long) = LinkStore.boardSeq(c, id) != null
    fun state(id: Long): State? = told[id]?.first

    /** The board linked to this phone over Bluetooth or USB said its id: a board this phone can command. */
    fun linked(c: Context, id: Long) { if (!isBoard(c, id)) LinkStore.setBoardSeq(c, id, 0) }

    /** Sends [command]; null, or why it can't. */
    fun send(c: Context, id: Long, command: Int): String? {
        problem.remove(id)
        com.rfsentinel.app.esp.SentinelBoard.linked(id)?.let { board ->
            waiting.remove(id)
            if (command == RESTART && !board.canRestart) return "Update the board's firmware first: this needs 0.5.5 or newer"
            board.control(command)
            return null
        }
        return overMesh(c.applicationContext, id, command, 1)
    }

    private fun overMesh(c: Context, id: Long, command: Int, tries: Int): String? {
        val key = LinkStore.groupKey(c) ?: return "Link up a Sentinel first"
        // Without a node here, a phone of the group that has one passes it on ([MeshGateway]).
        val viaNet = !MeshNode.canSend && MqttRelay.ready
        val near = !MeshNode.canSend && PhoneLink.linked.isNotEmpty()
        if (!MeshNode.canSend && !viaNet && !near) return "The command goes over LoRa: connect this phone's Meshtastic node, or link up with a phone that has one"
        val now = System.currentTimeMillis()
        val seq = nextSeq(now, LinkStore.boardSeq(c, id) ?: 0)
        LinkStore.setBoardSeq(c, id, seq)
        val packet = MeshCodec.sealCommand(MeshCodec.messageKey(key), LinkStore.myId(c), LinkStore.nextMeshCounter(c), now, seq, id, command)
        if (near) PhoneLink.sendHardware(packet)
        val relayed = viaNet && PhoneLink.onGateway?.let { it(packet); true } == true // off the main thread
        if (!near && !relayed && !MeshNode.send(packet, urgent = true)) return "The Meshtastic node isn't ready"
        val w = Waiting(command, seq, tries, now)
        waiting[id] = w
        HwLogs.link.log("Sentinel Link: board command $command sent ${if (near || relayed) "through another phone" else "over the mesh"}, try $tries")
        main.postDelayed({ if (waiting[id] === w) again(c, id, w, "No answer: out of range, asleep, or older firmware") }, ANSWER_MS)
        return null
    }

    private fun again(c: Context, id: Long, w: Waiting, why: String) {
        waiting.remove(id)
        val failed = if (w.tries < TRIES) overMesh(c, id, w.command, w.tries + 1) else why
        if (failed != null) { problem[id] = failed; HwLogs.link.log("Sentinel Link: board command ${w.command} not confirmed") }
        PhoneLink.boardChanged()
    }

    /** A board's state came over the mesh. */
    fun received(c: Context, id: Long, s: State, now: Long) {
        told[id] = s to now
        // The highest number either side knows: it may have taken another phone's command.
        LinkStore.setBoardSeq(c, id, maxOf(LinkStore.boardSeq(c, id) ?: 0, s.lastSeq))
        val w = waiting[id] ?: return
        when {
            s.answer && s.lastSeq == w.seq -> { waiting.remove(id); problem.remove(id); HwLogs.link.log("Sentinel Link: board command ${w.command} confirmed") }
            s.lastSeq >= w.seq -> main.post { if (waiting[id] === w) again(c.applicationContext, id, w, "Another phone commanded it at the same time: try again") }
        }
    }

    /** The linked board's details: "ctl" as in a state packet's bits. */
    fun received(c: Context, id: Long, info: Map<String, String>) {
        val bits = info["ctl"]?.toIntOrNull(16) ?: return
        linked(c, id)
        told[id] = State(0, bits, 0, null, info["sent"]?.toLongOrNull() ?: 0, info["state"].orEmpty()) to System.currentTimeMillis()
    }

    /** One line for the Sentinel Link list; "" while nothing is known. */
    fun text(id: Long): String {
        val (s, _) = told[id] ?: (null to 0L)
        val parts = ArrayList<String>()
        if (s != null) {
            parts += if (s.watching) (if (s.saving) "Watching, saving power" else "Watching") else "Not watching"
            s.battery?.let { parts += "battery $it%" }
            if (s.watching) com.rfsentinel.app.esp.BoardAlone.what(s.word).takeIf { it.isNotEmpty() && s.word != "sending" }?.let { parts += it }
        }
        when {
            waiting[id] != null -> parts += "waiting for its answer…"
            problem[id] != null -> parts += problem[id]!!
        }
        return parts.joinToString(" · ")
    }
}
