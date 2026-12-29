package com.rfsentinel.app.link

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Watchlist › Share by code: your own entries, sealed on the phone (AES-256-GCM, key from a fresh random secret) and
 * left as a retained message on public MQTT brokers. The code holds the secret; the brokers only see sealed bytes,
 * a topic made from the secret, and the phone's IP. The importer refuses shares older than [MAX_AGE_MS].
 */
object WatchlistShare {
    /** A public broker that keeps retained messages, with its public login if it needs one. */
    class Server(val broker: MqttRelay.Broker, val user: String? = null, val password: String? = null)
    /**
     * Both get the share; the importer tries them in turn. Public, TLS with a checked certificate, and checked to
     * keep retained messages (broker.emqx.io doesn't, 2026-11-28).
     */
    val SERVERS = listOf(
        Server(MqttRelay.Broker(true, "broker.hivemq.com", 8883)),
        Server(MqttRelay.Broker(true, "public.cloud.shiftr.io", 8883), "public", "public"))
    /** The servers by name, for what the app says before it uses them. */
    val hosts get() = SERVERS.joinToString(" and ") { it.broker.host }
    const val MAX_AGE_MS = 7 * 86_400_000L
    /** Under the MQTT reader's 64 KB packet cap. */
    const val MAX_BYTES = 60_000
    /** Unpacked: anyone can make a code whose few KB unpack to hundreds of MB. */
    private const val MAX_UNPACKED = 4 * 1024 * 1024
    /** Base-32 characters a share may add to the link: keeps the QR code readable by a phone camera off a screen. */
    const val MAX_INLINE_CHARS = 2_000
    /** What the app opens (the web page forwards to it). */
    const val LINK = "rfsentinel://w/"
    /** What gets shared: a tappable link; the code after # never reaches the website. */
    const val WEB = "https://cis-c0.github.io/RFSentinel/w.html#"
    private const val SECRET_BYTES = 16
    private const val CODE_CHARS = 26 // 128 bits in base 32
    private const val VERSION: Byte = 1
    private const val WAIT_MS = 8_000
    // Crockford base 32: no I, L, O, U, so a code read aloud or typed can't be mistaken.
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    class Opened(val json: String, val sharedAt: Long)

    fun newSecret(): ByteArray = LinkCrypto.random(SECRET_BYTES)

    /** "ABCD-EFGH-…" (7 groups). */
    fun code(secret: ByteArray): String = base32(secret).chunked(4).joinToString("-")

    /** The secret in a typed or scanned code or link; null when it isn't one. Case, spaces and dashes don't matter. */
    fun secretOf(text: String): ByteArray? = parts(text)?.first

    /** The sealed share carried inside the link itself, or null when the link or code only points at the brokers. */
    fun inlineOf(text: String): ByteArray? = parts(text)?.second

    /** Secret, then the sealed share when the link carries it (base 32 right after the 26-character code). */
    private fun parts(text: String): Pair<ByteArray, ByteArray?>? {
        val t = text.trim()
        // A link, alone or in a message: the code is the run of letters and digits after its # or w/.
        val after = if ('#' in t) t.substringAfterLast('#') else if ("w/" in t) t.substringAfterLast("w/") else null
        val raw = if (after != null) Regex("[0-9A-Za-z]+").find(after)?.value.orEmpty()
            else t.filterNot { it == '-' || it.isWhitespace() }
        val clean = raw.uppercase().replace('O', '0').replace('I', '1').replace('L', '1')
        if (clean.length < CODE_CHARS) return null
        val secret = unbase32(clean.take(CODE_CHARS))?.takeIf { it.size == SECRET_BYTES } ?: return null
        if (clean.length == CODE_CHARS) return secret to null
        return unbase32(clean.drop(CODE_CHARS))?.let { secret to it }
    }

    private fun base32(bytes: ByteArray): String {
        val sb = StringBuilder()
        var buf = 0
        var bits = 0
        for (b in bytes) {
            buf = ((buf shl 8) or (b.toInt() and 0xFF)) and 0xFFFF; bits += 8
            while (bits >= 5) { bits -= 5; sb.append(ALPHABET[(buf shr bits) and 31]) }
        }
        if (bits > 0) sb.append(ALPHABET[(buf shl (5 - bits)) and 31])
        return sb.toString()
    }

    private fun unbase32(clean: String): ByteArray? {
        val out = ByteArrayOutputStream()
        var buf = 0
        var bits = 0
        for (c in clean) {
            val v = ALPHABET.indexOf(c).takeIf { it >= 0 } ?: return null
            buf = ((buf shl 5) or v) and 0xFFFF; bits += 5
            if (bits >= 8) { bits -= 8; out.write((buf shr bits) and 0xFF) }
        }
        if (buf and ((1 shl bits) - 1) != 0) return null // the last character's spare bits are always zero
        return out.toByteArray()
    }

    /** The web link; with [sealed] the share rides inside it (no server), the part after # never reaching the website. */
    fun link(secret: ByteArray, sealed: ByteArray? = null) = WEB + base32(secret) + (sealed?.let(::base32) ?: "")

    /** Small enough to go inside the link and QR code instead of the brokers. */
    fun fitsInLink(sealed: ByteArray) = (sealed.size * 8 + 4) / 5 <= MAX_INLINE_CHARS

    fun topic(secret: ByteArray) = "rfsentinel/w/" +
        LinkCrypto.hkdf(secret, SALT, "topic", 16).joinToString("") { "%02x".format(it) }

    private fun key(secret: ByteArray) = LinkCrypto.hkdf(secret, SALT, "key")
    private val SALT = "rfs-watchlist-share".toByteArray()

    /** [VERSION] + sealed(gzip(share time + JSON)). Each secret seals once, so a fixed counter is safe. */
    fun seal(secret: ByteArray, json: String, now: Long): ByteArray {
        val plain = ByteArrayOutputStream().also { o ->
            GZIPOutputStream(o).use { it.write(ByteBuffer.allocate(8).putLong(now).array()); it.write(json.toByteArray()) }
        }.toByteArray()
        return byteArrayOf(VERSION) + LinkCrypto.seal(key(secret), 0, plain)
    }

    /** Null when the bytes were altered, sealed with another code, or aren't a share. */
    fun open(secret: ByteArray, bytes: ByteArray): Opened? {
        if (bytes.size < 2 || bytes[0] != VERSION) return null
        val plain = LinkCrypto.open(key(secret), 0, bytes.copyOfRange(1, bytes.size)) ?: return null
        return runCatching {
            val all = LinkCodec.Capped(GZIPInputStream(plain.inputStream()), MAX_UNPACKED).use { it.readBytes() }
            Opened(String(all, 8, all.size - 8), ByteBuffer.wrap(all, 0, 8).long)
        }.getOrNull()
    }

    /** Leaves the share on each broker and checks it was kept; how many kept it. Network: call off the main thread. */
    fun upload(secret: ByteArray, sealed: ByteArray): Int {
        val topic = topic(secret)
        return SERVERS.count { b ->
            runCatching {
                session(b) { input, out ->
                    out.write(MqttCodec.publish(topic, sealed, retain = true))
                    out.write(MqttCodec.subscribe(1, topic)); out.flush()
                    // The broker sends retained messages to new subscribers: getting ours back means it was kept.
                    waitFor(input, topic)?.contentEquals(sealed) == true
                }
            }.onFailure { log("upload to a server failed", it) }.getOrDefault(false)
        }
    }

    /** The sealed share from the first broker that has it, or null. Network: call off the main thread. */
    fun download(secret: ByteArray): ByteArray? {
        val topic = topic(secret)
        for (b in SERVERS) {
            runCatching {
                session(b) { input, out ->
                    out.write(MqttCodec.subscribe(1, topic)); out.flush()
                    waitFor(input, topic)
                }
            }.onFailure { log("download from a server failed", it) }
                .getOrNull()?.let { return it }
        }
        return null
    }

    /** The error's type only: its message can name the server. */
    private fun log(what: String, e: Throwable) = com.rfsentinel.app.util.HwLogs.relay.log("Watchlist share: $what (${e.javaClass.simpleName})")

    private fun <T> session(b: Server, body: (DataInputStream, java.io.OutputStream) -> T): T {
        val s = MqttRelay.open(b.broker, checkCert = true)
        try {
            s.soTimeout = WAIT_MS
            val input = DataInputStream(BufferedInputStream(s.getInputStream()))
            val out = s.getOutputStream()
            val id = "rfs-" + LinkCrypto.random(6).joinToString("") { "%02x".format(it) }
            out.write(MqttCodec.connect(id, b.user, b.password, 30)); out.flush()
            val ack = MqttCodec.read(input)
            if (ack.type != MqttCodec.CONNACK || ack.body.size < 2 || ack.body[1].toInt() != 0) throw IOException("refused")
            return body(input, out).also { runCatching { out.write(MqttCodec.DISCONNECT); out.flush() } }
        } finally {
            runCatching { s.close() }
        }
    }

    /** The first payload on [topic] within [WAIT_MS], or null. */
    private fun waitFor(input: DataInputStream, topic: String): ByteArray? {
        val end = System.currentTimeMillis() + WAIT_MS
        while (System.currentTimeMillis() < end) {
            val p = try { MqttCodec.read(input) } catch (e: SocketTimeoutException) { return null }
            if (p.type == MqttCodec.PUBLISH) MqttCodec.payload(p)?.let { (t, data) -> if (t == topic) return data }
        }
        return null
    }
}
