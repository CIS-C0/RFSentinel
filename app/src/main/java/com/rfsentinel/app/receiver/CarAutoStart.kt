package com.rfsentinel.app.receiver

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.launch
import com.rfsentinel.app.RFSentinelApp
import com.rfsentinel.app.service.ScanForegroundService
import com.rfsentinel.app.service.TripRecorder
import com.rfsentinel.app.util.Permissions
import com.rfsentinel.app.util.Prefs

/**
 * Starts scanning (and, if chosen, a trace) when the phone connects to your car (its
 * Bluetooth, chosen in Settings, or Android Auto) and stops it when you leave - but only
 * if it was started this way, so a scan or trace you started yourself is never cut off.
 *
 * Android lets an app start a foreground service from the background for
 * Bluetooth broadcasts that need BLUETOOTH_CONNECT, which is what makes this work.
 */
object CarAutoStart {

    private const val TAG = "CarAutoStart"
    /** "Wait before stopping": wireless Android Auto drops now and then and is back within seconds, only a car gone this long is one you left. */
    private const val LEFT_MS = 60_000L
    private val main = Handler(Looper.getMainLooper())
    private var leaving: Runnable? = null

    fun onCarConnected(context: Context, why: String) {
        leaving?.let {
            main.removeCallbacks(it); leaving = null
            com.rfsentinel.app.util.HwLogs.phone.log("The car is back ($why): scanning went on")
        }
        val scan = Prefs.carAutoStart(context)
        val record = Prefs.carAutoRecord(context)
        if (!scan && !record) return
        if (Permissions.missingRequired(context).isNotEmpty()) return
        try {
            if (!ScanForegroundService.isRunning) {
                ScanForegroundService.start(context)
                Prefs.setStartedByCar(context, true)
                Log.i(TAG, "Scanning started: $why")
                com.rfsentinel.app.util.HwLogs.phone.log("Scanning started by the car: $why")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not start scanning ($why)", e)
            return
        }
        if (record && !TripRecorder.isRecording) {
            val app = context.applicationContext as RFSentinelApp
            app.appScope.launch {
                runCatching { TripRecorder.start(app) }.onFailure { Log.w(TAG, "Could not start the trace ($why)", it) }.getOrNull() ?: return@launch
                Prefs.setRecordingByCar(app, true)
                Log.i(TAG, "Trace started: $why")
                refreshLocation(app)
            }
        }
    }

    fun onCarDisconnected(context: Context, why: String) {
        if (!Prefs.startedByCar(context) && !Prefs.recordingByCar(context)) return
        // Not running any more (stopped by hand, or Android started this process just for the broadcast): nothing to wait for.
        if (!ScanForegroundService.isRunning) { left(context, why); return }
        val app = context.applicationContext
        leaving?.let(main::removeCallbacks)
        leaving = Runnable {
            leaving = null
            // The car's Bluetooth went but Android Auto still runs: its own end stops the scan.
            if (!com.rfsentinel.app.car.CarState.connected) left(app, why)
        }
        // Posted without the wait too: Android Auto's end is told just before [CarState.connected] says so.
        if (!Prefs.carStopWait(context)) { main.post(leaving!!); return }
        main.postDelayed(leaving!!, LEFT_MS)
        com.rfsentinel.app.util.HwLogs.phone.log("The car went ($why): scanning stops in ${LEFT_MS / 1000} s if it isn't back")
    }

    private fun left(context: Context, why: String) {
        if (Prefs.recordingByCar(context)) {
            Prefs.setRecordingByCar(context, false)
            // Detached at once, so the scan stopping next can't end it a second time; written in the app's scope.
            TripRecorder.detach()?.let { trip ->
                val app = context.applicationContext as RFSentinelApp
                app.appScope.launch { runCatching { TripRecorder.persist(app, trip) } }
                Log.i(TAG, "Trace saved: $why")
                if (!Prefs.startedByCar(context)) refreshLocation(app)
            }
        }
        if (!Prefs.startedByCar(context)) return
        Prefs.setStartedByCar(context, false)
        if (ScanForegroundService.isRunning) {
            ScanForegroundService.stop(context)
            Log.i(TAG, "Scanning stopped: $why")
            com.rfsentinel.app.util.HwLogs.phone.log("Scanning stopped by the car: $why (USB adapters stop with it)")
        }
    }

    /** The running scan switches its GPS rate for the trace starting or ending. */
    private fun refreshLocation(context: Context) {
        if (ScanForegroundService.isRunning) runCatching {
            context.startService(Intent(context, ScanForegroundService::class.java).setAction(ScanForegroundService.ACTION_REFRESH_LOCATION))
        }
    }
}

/** Bluetooth connect / disconnect of one of the chosen car devices. */
class CarBluetoothReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
        val address = device?.address ?: return
        if (address !in Prefs.carDevices(context)) return
        when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                CarAutoStart.onCarConnected(context, "car Bluetooth connected")
                if (Prefs.carMusic(context)) Prefs.carMusicApp(context)?.let { CarMusic.play(context, it, goAsync()) }
            }
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> CarAutoStart.onCarDisconnected(context, "car Bluetooth disconnected")
        }
    }
}
