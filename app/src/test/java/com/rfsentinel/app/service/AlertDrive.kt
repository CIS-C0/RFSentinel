package com.rfsentinel.app.service

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.location.Location
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.rfsentinel.app.detect.AddressType
import com.rfsentinel.app.detect.Advert
import com.rfsentinel.app.detect.Hit
import com.rfsentinel.app.util.Prefs
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.ConcurrentHashMap

/** Replays adverts through the real [ScanForegroundService] pipeline and keeps the alerts it posted. Times are the adverts' own. */
internal class AlertDrive {
    class Alert(val mac: String, val at: Long, val title: String) { val following get() = title.startsWith("May be following") }

    val app: Application = ApplicationProvider.getApplicationContext()
    private val nm = app.getSystemService(NotificationManager::class.java)
    val controller = Robolectric.buildService(ScanForegroundService::class.java).create()
    val service: ScanForegroundService = controller.get()
    val alerts = ArrayList<Alert>()

    init { nm.cancelAll() }

    fun hear(a: Advert) {
        service.process(a)
        val posted = shadowOf(nm).allNotifications
        if (posted.isEmpty()) return
        posted.forEach { alerts += Alert(a.mac, a.timestamp, it.extras.getCharSequence(Notification.EXTRA_TITLE).toString()) }
        nm.cancelAll()
    }

    /** [hits] as an ESP32 board reports them, for a device whose advert isn't known any more (history). */
    @Suppress("UNCHECKED_CAST")
    fun evidence(mac: String, hits: List<Hit>, now: Long) {
        (field("espHits") as HashMap<String, Pair<Long, List<Hit>>>)[mac] = now to hits
        (field("classified") as ConcurrentHashMap<String, *>).remove(mac)
    }

    private fun field(name: String) = ScanForegroundService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(service)!!

    /** What the housekeeping loop does every 10 s that the alerts depend on. */
    fun tick(now: Long) {
        DeviceRegistry.snapshot(now)
        service.pruneTimestamps(now)
    }

    fun at(lat: Double, lon: Double) {
        service.lastLocation = Location("test").apply {
            latitude = lat; longitude = lon; accuracy = 5f; elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
    }

    /** onDestroy's last step needs the real application class; everything the tests look at runs before it. */
    fun destroy() { runCatching { controller.destroy() } }

    companion object {
        const val WINDOW_MS = 5 * 60_000L

        fun quiet(app: Application) { Prefs.setSoundEnabled(app, false); Prefs.setVibrateEnabled(app, false) }

        fun ble(mac: String, at: Long, name: String? = null, maker: Int? = null, service: Int? = null, tag: String? = null,
                rssi: Int = -70, type: AddressType = AddressType.PUBLIC) = Advert(mac, Advert.Source.BLE, rssi, name,
            manufacturerData = maker?.let { mapOf(it to byteArrayOf(1, 2, 3)) }.orEmpty(),
            serviceUuids = listOfNotNull(service?.let(Advert::uuid16)),
            serviceData = tag?.let { mapOf(Advert.uuid16(0xFDAA) to it.toByteArray()) }.orEmpty(),
            addressType = type, timestamp = at)

        fun wifi(mac: String, at: Long, name: String, rssi: Int = -70) = Advert(mac, Advert.Source.WIFI, rssi, name,
            wifi = Advert.WifiInfo(2437, "[WPA2-PSK-CCMP][ESS]", null, emptyList()), addressType = AddressType.ofWifi(mac), timestamp = at)
    }
}
