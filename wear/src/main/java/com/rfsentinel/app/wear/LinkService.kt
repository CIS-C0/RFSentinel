package com.rfsentinel.app.wear

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Keeps the Bluetooth link to the phone, vibrates on its alerts, and ends when stopped or when no phone was there for [GIVE_UP_MS]. */
class LinkService : Service() {
    private var worker: Worker? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP || !allowed(this)) { stopSelf(); return START_NOT_STICKY }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(LINK, "Phone link", NotificationManager.IMPORTANCE_LOW))
        // The vibration is the app's own, so that Snooze on the phone counts here too.
        nm.createNotificationChannel(NotificationChannel(ALERTS, "Alerts", NotificationManager.IMPORTANCE_HIGH).apply { enableVibration(false); setSound(null, null) })
        try {
            startForeground(1, Notification.Builder(this, LINK).setSmallIcon(R.drawable.ic_tile_scan).setContentTitle("Linked to your phone")
                .setContentIntent(open()).setOngoing(true)
                .addAction(Notification.Action.Builder(null, "Stop", PendingIntent.getService(this, 1,
                    Intent(this, LinkService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)).build()).build())
        } catch (e: RuntimeException) { // not allowed from the background, or the permission went away
            Log.w(TAG, "Can't run: ${e.javaClass.simpleName}"); stopSelf(); return START_NOT_STICKY
        }
        if (worker == null) worker = Worker().also { it.start() }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        worker?.end(); worker = null
        tell(null, "Stopped")
        super.onDestroy()
    }

    private fun open() = PendingIntent.getActivity(this, 0, Intent(this, WatchActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun alert(a: PhoneState.Alert, quiet: Boolean) {
        getSystemService(NotificationManager::class.java).notify(2, Notification.Builder(this, ALERTS).setSmallIcon(R.drawable.ic_tile_scan)
            .setContentTitle(a.title).setContentText(a.text).setContentIntent(open()).setAutoCancel(true).setLocalOnly(true).build())
        @Suppress("DEPRECATION") // its replacement needs Android 12
        if (!quiet) (getSystemService(Context.VIBRATOR_SERVICE) as Vibrator).vibrate(VibrationEffect.createWaveform(longArrayOf(0, 250, 120, 250, 120, 400), -1))
    }

    @SuppressLint("MissingPermission") // onStartCommand checks it; taken away later, it ends as a SecurityException below
    private inner class Worker : Thread("phone-link") {
        @Volatile private var ended = false
        @Volatile private var socket: BluetoothSocket? = null
        private var lastAlert = 0L

        fun end() { ended = true; close(); interrupt() }
        private fun close() { runCatching { socket?.close() } }

        override fun run() {
            var seenAt = SystemClock.elapsedRealtime()
            try {
                while (!ended) {
                    tell(null, "Looking for your phone…")
                    if (phones().any { !ended && follow(it) }) seenAt = SystemClock.elapsedRealtime()
                    if (ended) return
                    tell(null, "Phone not found. On the phone: start scanning and turn on Settings, Hardware, Watch.")
                    if (!shown && SystemClock.elapsedRealtime() - seenAt > GIVE_UP_MS) break
                    sleep(if (shown) 5_000 else 60_000)
                }
            } catch (_: InterruptedException) {
            } catch (_: SecurityException) { Log.w(TAG, "Bluetooth not allowed") }
            if (!ended) stopSelf()
        }

        /** The one that answered last time first, then phones, then the rest of what is paired. */
        private fun phones(): List<BluetoothDevice> {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled } ?: return emptyList()
            val last = getSharedPreferences("link", MODE_PRIVATE).getString("phone", null)
            return adapter.bondedDevices.orEmpty().sortedWith(compareByDescending<BluetoothDevice> { it.address == last }
                .thenByDescending { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.PHONE })
        }

        /** Shows what [phone] says until the link ends; false when RF Sentinel doesn't answer there. */
        private fun follow(phone: BluetoothDevice): Boolean {
            var heard = false
            try {
                val s = phone.createRfcommSocketToServiceRecord(SERVICE).also { socket = it }
                if (ended) return false
                s.connect()
                asks.clear()
                val sender = Thread({
                    try { while (true) { s.outputStream.write((asks.take() + "\n").toByteArray()) } } catch (_: IOException) {} catch (_: InterruptedException) {}
                }, "phone-link-out").apply { start() }
                try {
                    s.inputStream.bufferedReader().useLines { lines -> for (line in lines) {
                        val state = PhoneState.parse(line) ?: continue
                        if (!heard) { heard = true; getSharedPreferences("link", MODE_PRIVATE).edit().putString("phone", phone.address).apply() }
                        tell(state, "")
                        state.alert?.let { if (it.id != lastAlert) { lastAlert = it.id; alert(it, state.quiet) } }
                        if (ended) break
                    } }
                } finally { sender.interrupt() }
            } catch (e: IOException) { Log.i(TAG, "Link: ${e.javaClass.simpleName}") } finally { close() }
            return heard
        }
    }

    companion object {
        private const val TAG = "PhoneLink"
        private const val LINK = "link"
        private const val ALERTS = "alerts"
        const val STOP = "stop"
        private val GIVE_UP_MS = TimeUnit.MINUTES.toMillis(30)
        /** The same in the phone app's WatchLink. */
        val SERVICE: UUID = UUID.fromString("7c2f5a20-3b6e-4d1a-9f0e-52a1c0d3b7e1")

        /** What the screen shows: the phone's last word, or in [note] why there is none. */
        @Volatile var state: PhoneState? = null; private set
        @Volatile var note = ""; private set
        @Volatile var shown = false
        @Volatile var onChange: (() -> Unit)? = null
        private val main = Handler(Looper.getMainLooper())
        private val asks = LinkedBlockingQueue<String>(4)

        /** "snooze" or "sound", to the phone. */
        fun ask(what: String) { asks.offer(what) }

        private fun tell(s: PhoneState?, n: String) { state = s; note = n; main.post { onChange?.invoke() } }

        fun allowed(c: Context) = Build.VERSION.SDK_INT < 31 || c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }
}
