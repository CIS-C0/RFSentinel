package com.rfsentinel.app.sdr

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.rfsentinel.app.esp.SerialPort
import com.rfsentinel.app.util.HwLogs
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * A Uniden scanner on the same WiFi (SDS200 by its network port, BCD536HP by its WiFi dongle): the USB commands, one a datagram,
 * on UDP port 50536. A long XML answer comes in numbered datagrams, each with its own header, the last one marked EOT="1"
 * (Uniden's "Virtual Serial on Network"; facts from github.com/seesharp15/uniden-api). No password and no encryption: Uniden's design.
 */
class UnidenWifi(private val host: String, private val port: Int = PORT, private val prepare: (DatagramSocket, InetAddress) -> Unit = { _, _ -> }) : SerialPort {
    private var socket: DatagramSocket? = null
    private val packet = ByteArray(65_535)
    private val parts = sortedMapOf<Int, String>()
    private var left = ByteArray(0)
    private var failed = ""

    override fun write(text: String) = write(text.toByteArray())

    override fun write(bytes: ByteArray) {
        parts.clear(); left = ByteArray(0)
        try {
            val s = socket ?: InetAddress.getByName(host).let { a ->
                DatagramSocket().also { socket = it; prepare(it, a); it.connect(a, port) }
            }
            s.send(DatagramPacket(bytes, bytes.size))
        } catch (e: IOException) { drop(e) }
    }

    override fun read(buf: ByteArray, timeoutMs: Int): Int {
        if (left.isEmpty()) left = receive(timeoutMs.coerceAtLeast(1))?.toByteArray() ?: return 0
        val n = minOf(left.size, buf.size)
        left.copyInto(buf, 0, 0, n); left = left.copyOfRange(n, left.size)
        return n
    }

    private fun receive(ms: Int): String? {
        val s = socket ?: run { Thread.sleep(ms.toLong()); return null }
        return try {
            s.soTimeout = ms
            val p = DatagramPacket(packet, packet.size)
            s.receive(p)
            failed = ""
            join(parts, String(p.data, 0, p.length))
        } catch (_: SocketTimeoutException) {
            // Some never mark the last part: with nothing more coming, what came is the answer.
            if (parts.isEmpty()) null else merged(parts)
        } catch (e: IOException) { drop(e); Thread.sleep(ms.toLong()); null }
    }

    /** The WiFi went away, or nothing listens there: the next question opens a new socket. The address stays out of the log. */
    private fun drop(e: IOException) {
        val why = e.javaClass.simpleName
        if (why != failed) HwLogs.uniden.log("WiFi: $why")
        failed = why
        close()
    }

    override fun close() { socket?.close(); socket = null }

    /** A scanner that answered [find]. */
    class Found(val model: String, val name: String, val address: String)

    companion object {
        const val PORT = 50536
        private val FOOT = Regex("<Foot(?:er)?\\s+No=\"(\\d{1,4})\"\\s+EOT=\"(\\d)\"\\s*/?>")
        private val ROOT = Regex("<ScannerInfo\\b[^>]*>")

        /** One datagram: the whole answer when it completes one, null when more is to come or a part is missing (it is asked again). */
        internal fun join(parts: MutableMap<Int, String>, text: String): String? {
            val foot = FOOT.find(text) ?: return text
            val no = foot.groupValues[1].toInt()
            if (no == 1) parts.clear()
            parts[no] = text
            return if (foot.groupValues[2] == "0") null else merged(parts)
        }

        private fun merged(parts: MutableMap<Int, String>): String? {
            val all = parts.toSortedMap()
            parts.clear()
            if (all.keys.toList() != (1..all.size).toList()) return null
            return all.entries.joinToString("") { (no, t) ->
                (if (no == 1) t else ROOT.find(t)?.let { t.substring(it.range.last + 1) } ?: t).replace(FOOT, "").replace("</ScannerInfo>", "")
            } + "</ScannerInfo>\r"
        }

        /** Sends over the WiFi even when Android prefers mobile data: a scanner's own WiFi has no internet. */
        fun overWifi(context: Context): (DatagramSocket, InetAddress) -> Unit = { s, to ->
            val cm = context.getSystemService(ConnectivityManager::class.java)
            if (to.isSiteLocalAddress || to.isLinkLocalAddress || to.address.all { it == (-1).toByte() }) @Suppress("DEPRECATION") // the replacement is a callback that comes later
                cm?.allNetworks?.firstOrNull { n -> cm.getNetworkCapabilities(n)?.let {
                    it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) } == true }?.bindSocket(s)
        }

        /** Asks the whole WiFi which scanners are there, for [ms]. Not on the main thread. */
        fun find(context: Context, ms: Long = 4_000): List<Found> = try {
            DatagramSocket().use { s ->
                val all = InetAddress.getByName("255.255.255.255")
                overWifi(context)(s, all)
                s.broadcast = true
                s.soTimeout = 500
                val ask = "SUS,UNIDEN,SCANNER\r".toByteArray()
                val found = LinkedHashMap<String, Found>()
                val until = System.nanoTime() + ms * 1_000_000
                var asked = 0
                while (System.nanoTime() < until) {
                    if (asked++ % 4 == 0) s.send(DatagramPacket(ask, ask.size, all, PORT))
                    val p = DatagramPacket(ByteArray(512), 512)
                    try { s.receive(p) } catch (_: SocketTimeoutException) { continue }
                    val from = p.address.hostAddress ?: continue
                    found(String(p.data, 0, p.length), from)?.let { found[from] = it }
                }
                HwLogs.uniden.log("WiFi search: ${found.size} found")
                found.values.toList()
            }
        } catch (e: IOException) { HwLogs.uniden.log("WiFi search: ${e.javaClass.simpleName}"); emptyList() }

        /** "SUS,[model],[name],[serial],[address]": [from], where it came from, is the address used. */
        internal fun found(answer: String, from: String): Found? {
            val f = answer.trim().split(',').map { it.trim() }
            return if (f.size < 3 || f[0] != "SUS" || f[1] == "UNIDEN") null else Found(f[1].take(20), f[2].take(32), from)
        }
    }
}
