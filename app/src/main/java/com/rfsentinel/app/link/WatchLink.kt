package com.rfsentinel.app.link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import com.rfsentinel.app.car.CarUi
import com.rfsentinel.app.detect.DeviceIntel
import com.rfsentinel.app.receiver.AlertActionReceiver
import com.rfsentinel.app.service.DeviceRegistry
import com.rfsentinel.app.ui.AlertCards
import com.rfsentinel.app.ui.LiveWindow
import com.rfsentinel.app.util.HwLogs
import com.rfsentinel.app.util.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The user's own Wear OS watch (the :wear app) over classic Bluetooth, while scanning and only when turned on: one JSON line
 * whenever what it shows changes. Only a watch already paired with this phone gets in, and Bluetooth encrypts the link.
 */
object WatchLink {
    /** The same in the watch app's LinkService. */
    private val SERVICE: UUID = UUID.fromString("7c2f5a20-3b6e-4d1a-9f0e-52a1c0d3b7e1")
    private const val ROWS = 8

    @Volatile var status = ""; private set
    private var session: Session? = null

    @Synchronized fun start(context: Context) { if (session == null) session = Session(context.applicationContext).also { it.start() } }

    @Synchronized fun stop() { session?.end(); session = null; say("") }

    private fun say(s: String) { HwLogs.watch.logStatus("Watch", s); status = s }

    /** What the watch gets. In discreet mode only counts, and an alert without what it is about. */
    internal fun line(devices: List<DeviceRegistry.Snapshot>, quiet: Boolean, discreet: Boolean, alert: AlertCards.Card?): String {
        val flagged = devices.filter(LiveWindow::alerting)
        val rows = if (discreet) emptyList() else CarUi.sorted(flagged).take(ROWS)
        return JSONObject().put("scan", true).put("near", devices.size).put("flagged", flagged.size).put("quiet", quiet)
            .put("rows", JSONArray(rows.map { d -> JSONObject().put("t", CarUi.title(d)).put("c", CarUi.colorFor(d)).put("s",
                listOfNotNull("Following you".takeIf { d.following }, d.best?.tier?.label?.substringBefore(" -"),
                    DeviceIntel.formatDistance(d.distanceM).takeUnless { d.distanceM.isNaN() }).joinToString(" · ")) }))
            .apply { if (alert != null) put("alert", JSONObject().put("id", alert.atMs).put("t", if (discreet) "New alert" else alert.label)
                .put("s", if (discreet) "" else alert.category.title + if (alert.following) " · following you" else "")) }
            .toString()
    }

    @SuppressLint("MissingPermission") // refused, it ends as a SecurityException below
    private class Session(private val context: Context) : Thread("watch-link") {
        @Volatile private var ended = false
        @Volatile private var server: BluetoothServerSocket? = null
        @Volatile private var link: BluetoothSocket? = null
        @Volatile private var alert: AlertCards.Card? = null
        private val wake = LinkedBlockingQueue<Unit>(1)
        private val unlisten = AlertCards.addListener { alert = it; wake.offer(Unit) }

        fun end() { ended = true; unlisten(); runCatching { server?.close() }; runCatching { link?.close() }; interrupt() }

        override fun run() {
            while (!ended) try {
                val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                if (adapter?.isEnabled != true) { say("Watch: Bluetooth is off"); sleep(15_000); continue }
                adapter.listenUsingRfcommWithServiceRecord("RF Sentinel watch", SERVICE).use { s ->
                    server = s
                    if (ended) return
                    say("Watch: waiting. Open RF Sentinel on it")
                    link = s.accept()
                }
                link?.use { if (it.remoteDevice.bondState == BluetoothDevice.BOND_BONDED) serve(it) }
            } catch (_: InterruptedException) { return
            } catch (_: SecurityException) { say("Watch: allow Nearby devices for RF Sentinel"); return
            } catch (e: IOException) {
                if (!ended) { HwLogs.watch.log("link: ${e.javaClass.simpleName}"); try { sleep(3_000) } catch (_: InterruptedException) { return } }
            }
        }

        private fun serve(s: BluetoothSocket) {
            say("Watch connected")
            alert = null
            Thread({ try { s.inputStream.bufferedReader().forEachLine { heard(it) } } catch (_: IOException) {} finally { runCatching { s.close() }; wake.offer(Unit) } }, "watch-link-in").start()
            var last = ""; var at = 0L
            while (!ended) {
                val now = System.nanoTime() / 1_000_000
                val line = line(DeviceRegistry.snapshot(), Prefs.alertsSilenced(context), Prefs.discreetMode(context), alert)
                // Said again now and then, so that a watch gone out of reach is noticed.
                if (line != last || now - at > 20_000) { s.outputStream.write((line + "\n").toByteArray()); last = line; at = now }
                wake.poll(3, TimeUnit.SECONDS)
            }
        }

        private fun heard(ask: String) {
            when (ask) {
                "snooze" -> AlertActionReceiver.snooze(context)
                "sound" -> { Prefs.setAlertsSnoozedUntil(context, 0); Prefs.setAlertsMuted(context, false) }
                else -> return
            }
            HwLogs.watch.log("from the watch: $ask")
            wake.offer(Unit)
        }
    }
}
