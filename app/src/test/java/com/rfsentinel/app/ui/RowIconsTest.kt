package com.rfsentinel.app.ui

import com.rfsentinel.app.R
import com.rfsentinel.app.detect.Advert
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.DeviceIntel
import org.junit.Assert.assertEquals
import org.junit.Test

class RowIconsTest {
    @Test
    fun theTypeSaysWhatItIs() {
        for ((type, icon) in listOf(
            "Home router - Bell" to R.drawable.ic_row_router, "Hidden WiFi network" to R.drawable.ic_row_wifi,
            "Vehicle / cellular router" to R.drawable.ic_row_router, "Vehicle WiFi" to R.drawable.ic_row_car,
            "Public WiFi hotspot - Xfinity" to R.drawable.ic_row_wifi, "Phone hotspot" to R.drawable.ic_row_hotspot,
            "Headphones / earbuds" to R.drawable.ic_row_headphones, "Phone" to R.drawable.ic_row_phone,
            "Apple device (iPhone, iPad, Mac or Watch)" to R.drawable.ic_row_devices, "Apple Watch" to R.drawable.ic_row_watch,
            "Drone / controller" to R.drawable.ic_row_drone, "Keyboard, mouse or game controller" to R.drawable.ic_row_keyboard,
            "Smart light / LED controller" to R.drawable.ic_row_light, "Smart TV / streaming device" to R.drawable.ic_row_tv,
            "Security camera / doorbell" to R.drawable.ic_row_cctv, "Dashcam" to R.drawable.ic_set_camera,
            "Mesh radio node (Meshtastic / MeshCore LoRa)" to R.drawable.ic_row_mesh, "Heart-rate sensor / fitness wearable" to R.drawable.ic_row_fitness,
            "Windows Swift Pair accessory" to 0, "Bluetooth device" to 0
        )) assertEquals(type, icon, RowIcons.of(type))
        assertEquals("unknown: its radio", R.drawable.ic_row_bluetooth, DeviceRows.icon(setOf(Advert.Source.BLE), "Bluetooth device"))
    }

    @Test
    fun aMatchShowsTheThingNotOnlyAShield() {
        for ((label, icon) in listOf(
            "Cradlepoint vehicle router (default network name)" to R.drawable.ic_row_router,
            "Motorola Solutions equipment (radio, camera or accessory)" to R.drawable.ic_row_two_way_radio,
            "Rides with P25 radio 1234" to R.drawable.ic_row_two_way_radio,
            "ZOLL medical device (ambulance defibrillator / monitor)" to R.drawable.ic_row_medical,
            "Police car network - Axon Fleet in-car video" to R.drawable.ic_row_car,
            "Gamber Johnson vehicle computer mount / dock" to R.drawable.ic_row_computer,
            "Some agency" to R.drawable.ic_row_shield
        )) assertEquals(label, icon, DeviceRows.icon(Category.PUBLIC_SAFETY, label))
        assertEquals("your own entry: what it is", R.drawable.ic_row_router, DeviceRows.icon(Category.CUSTOM, "Neighbour", "Home router - Bell"))
        assertEquals(R.drawable.ic_nav_flag, DeviceRows.icon(Category.CUSTOM, "Neighbour", "Bluetooth device"))
        assertEquals(R.drawable.ic_row_crash, DeviceRows.icon(Category.POLICE_REPORT, "Accident reported on Waze"))
    }

    @Test
    fun aCameraMakersHubIsNotACamera() {
        val label = "Eufy (Anker) camera, hub or recorder"
        assertEquals(R.drawable.ic_row_router, DeviceRows.icon(Category.NETWORK_CAMERA, label, "Camera hub or recorder - Eufy (Anker)"))
        assertEquals(R.drawable.ic_row_cctv, DeviceRows.icon(Category.NETWORK_CAMERA, label, DeviceIntel.WIFI_CLIENT_TYPE))
        assertEquals(R.drawable.ic_set_camera, DeviceRows.icon(Category.NETWORK_CAMERA, "Phaten (camera OEM) camera, hub or recorder", "Dashcam"))
    }

    @Test
    fun aMakerNameSaysWhatItMostlyMakes() {
        val ble = setOf(Advert.Source.BLE)
        val wifi = setOf(Advert.Source.WIFI)
        for ((type, icon) in listOf(
            "HP Inc. device" to R.drawable.ic_row_print, "Hewlett Packard Enterprise device" to R.drawable.ic_row_router,
            "Sonos, Inc. device" to R.drawable.ic_row_speaker, "Bose Corporation device" to R.drawable.ic_row_headphones,
            "General Motors device" to R.drawable.ic_row_car, "LG Innotek device" to R.drawable.ic_row_bluetooth,
            "Google LLC device" to R.drawable.ic_row_devices, "Google Fast Pair accessory" to R.drawable.ic_row_bluetooth,
            "Samsung device" to R.drawable.ic_row_devices, "Silicon Laboratories device" to R.drawable.ic_row_bluetooth
        )) assertEquals(type, icon, DeviceRows.icon(ble, type))
        assertEquals(R.drawable.ic_row_speaker, DeviceRows.icon(wifi, DeviceIntel.WIFI_CLIENT_TYPE, "Sonos, Inc."))
        assertEquals("a maker of parts: no guess", R.drawable.ic_row_devices, DeviceRows.icon(wifi, DeviceIntel.WIFI_CLIENT_TYPE, "LG Innotek"))
        assertEquals(R.drawable.ic_row_devices, DeviceRows.icon(wifi, DeviceIntel.WIFI_CLIENT_TYPE, null))
        assertEquals("the type wins over the maker", R.drawable.ic_row_router, DeviceRows.icon(wifi, "Home router - Bell", "Sonos, Inc."))
    }
}
