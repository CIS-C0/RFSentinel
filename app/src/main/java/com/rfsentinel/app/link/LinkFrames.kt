package com.rfsentinel.app.link

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Messages over a Bluetooth GATT link: the link carries a byte stream in pieces of up to MTU - 3 bytes,
 * so every message goes as a 4-byte length and then its bytes, and the other side puts them back together.
 */
object LinkFrames {
    /** Far above any real batch: a bigger length means a broken stream. */
    const val MAX_FRAME = 512 * 1024

    fun frame(payload: ByteArray): ByteArray = ByteBuffer.allocate(4 + payload.size).putInt(payload.size).put(payload).array()

    /** [frame] cut into pieces for writes / notifications of up to [size] bytes. */
    fun chunks(frame: ByteArray, size: Int): List<ByteArray> {
        val n = size.coerceAtLeast(20)
        return (frame.indices step n).map { frame.copyOfRange(it, minOf(it + n, frame.size)) }
    }

    /** Longest first message of a phone that proved nothing yet (its hello or linking request: under 300 bytes). */
    const val MAX_STRANGER_FRAME = 1024

    /** Puts pieces back into whole messages of up to [maxFrame] bytes. */
    class Reassembler(var maxFrame: Int = MAX_FRAME) {
        private val head = ByteArray(4)
        private var headLen = 0
        private var left = 0
        private var body = ByteArrayOutputStream()

        /** The messages completed by [chunk]; throws on a stream that can't be valid (the link is then closed). */
        fun feed(chunk: ByteArray): List<ByteArray> {
            val out = mutableListOf<ByteArray>()
            var at = 0
            while (at < chunk.size) {
                if (headLen < 4) {
                    head[headLen++] = chunk[at++]
                    if (headLen == 4) {
                        left = ByteBuffer.wrap(head).int
                        require(left in 1..maxFrame) { "bad frame length $left" }
                    }
                    continue
                }
                val n = minOf(left, chunk.size - at)
                body.write(chunk, at, n)
                at += n
                left -= n
                if (left == 0) {
                    out += body.toByteArray()
                    body = ByteArrayOutputStream()
                    headLen = 0
                }
            }
            return out
        }
    }
}
