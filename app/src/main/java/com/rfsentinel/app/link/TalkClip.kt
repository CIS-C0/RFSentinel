package com.rfsentinel.app.link

/**
 * Push to talk's clips as they travel: AMR-WB at 12.65 kbit/s, a codec every Android phone can write and read, in frames
 * of 20 ms that each decode without the others. A clip goes as up to [MAX_PARTS] parts of half a second, each in its own
 * sealed packet ([MeshCodec.sealVoice]), so a lost one costs half a second. Plain JVM, so it's unit-tested.
 */
object TalkCodec {
    const val RATE = 16_000
    /** One frame: its header byte, then 253 bits. */
    const val FRAME = 33
    const val FRAME_MS = 20
    /** One frame as 16-bit samples. */
    const val PCM_FRAME = RATE / 1000 * FRAME_MS * 2
    const val PART_FRAMES = 25
    const val PART_BYTES = PART_FRAMES * FRAME
    const val MAX_PARTS = 20
    const val MAX_MS = MAX_PARTS * PART_FRAMES * FRAME_MS

    /** Whole frames of the one rate used, so a decoder never gets anything else. */
    fun valid(frames: ByteArray) = frames.isNotEmpty() && frames.size % FRAME == 0 &&
        (frames.indices step FRAME).all { (frames[it].toInt() shr 3) and 0xF == 2 }

    /** What an encoder gave, cut into parts; null when it isn't what every phone can play. */
    fun parts(amr: ByteArray): List<ByteArray>? =
        if (!valid(amr)) null else (amr.indices step PART_BYTES).take(MAX_PARTS).map { amr.copyOfRange(it, minOf(it + PART_BYTES, amr.size)) }

    /** [pcm], decoded from the parts that came, with silence where one is missing. */
    fun withGaps(pcm: ByteArray, parts: List<ByteArray?>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var at = 0
        for (p in parts.dropLastWhile { it == null }) {
            val n = (p?.size ?: PART_BYTES) / FRAME * PCM_FRAME
            if (p == null) { out.write(ByteArray(n)); continue }
            val end = minOf(at + n, pcm.size)
            out.write(pcm, at, end - at)
            at = end
        }
        return out.toByteArray()
    }
}

/** One part of a clip. [clip]: a random number, the same in each of its [count] parts. */
class TalkPart(val origin: Long, val counter: Int, val time: Long, val clip: Int, val index: Int, val count: Int, val frames: ByteArray)

/** A clip from [origin], recorded at [time] (its clock); a part that never came is null. */
class TalkClip(val origin: Long, val time: Long, val parts: List<ByteArray?>) {
    val complete get() = parts.all { it != null }
    val ms get() = parts.dropLastWhile { it == null }.sumOf { (it?.size ?: TalkCodec.PART_BYTES) / TalkCodec.FRAME * TalkCodec.FRAME_MS }
    /** The frames that came, one after the other. */
    fun frames() = parts.filterNotNull().fold(ByteArray(0)) { a, b -> a + b }
}

/** Puts clips back together, whatever order their parts come in; bounded, so no packet can fill the memory. One thread. */
class TalkInbox {
    private class Open(val time: Long, val parts: Array<ByteArray?>, var at: Long)
    private val open = LinkedHashMap<Pair<Long, Int>, Open>()
    /** Clips given out or dropped: a part coming late doesn't start one again. */
    private val over = LinkedHashSet<Pair<Long, Int>>()

    val waiting get() = open.size

    /** Takes one part; the clip when it was the last one missing. */
    fun add(p: TalkPart, now: Long): TalkClip? {
        if (p.count !in 1..TalkCodec.MAX_PARTS || p.index !in 0 until p.count || !TalkCodec.valid(p.frames)) return null
        // Only the last part may be short: the length of a missing one is known.
        if (p.frames.size > TalkCodec.PART_BYTES || (p.index < p.count - 1 && p.frames.size != TalkCodec.PART_BYTES)) return null
        val key = p.origin to p.clip
        if (key in over) return null
        val o = open[key] ?: run {
            // Too many at once: the one silent for longest goes.
            if (open.size >= MAX_OPEN) end(open.minBy { it.value.at }.key)
            Open(p.time, arrayOfNulls(p.count), now).also { open[key] = it }
        }
        if (o.parts.size != p.count) return null
        o.at = now
        if (o.parts[p.index] == null) o.parts[p.index] = p.frames
        if (o.parts.any { it == null }) return null
        end(key)
        return TalkClip(p.origin, o.time, o.parts.toList())
    }

    /** Clips whose missing parts had [WAIT_MS] to come: each with whether enough of it came to be worth hearing. */
    fun late(now: Long): List<Pair<TalkClip, Boolean>> = open.filter { now - it.value.at >= WAIT_MS }.map { (key, o) ->
        end(key)
        TalkClip(key.first, o.time, o.parts.toList()) to (o.parts.count { it != null } * 2 >= o.parts.size)
    }

    fun clear() { open.clear(); over.clear() }

    private fun end(key: Pair<Long, Int>) {
        open.remove(key)
        over += key
        if (over.size > MAX_OVER) over.remove(over.first())
    }

    companion object {
        /** Clips coming in at once. */
        const val MAX_OPEN = 4
        const val WAIT_MS = 8_000L
        private const val MAX_OVER = 200
    }
}
