package com.rfsentinel.app.link

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.rfsentinel.app.esp.MeshBle
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Bluetooth switched off while a board is linked: both links say so at once, whatever they were doing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class BluetoothOffTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val adapter = app.getSystemService(BluetoothManager::class.java).adapter
    private val board = "AA:BB:CC:00:00:01"

    @Before fun on() {
        shadowOf(app).grantPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION, "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION") // what the build adds for receivers
        // Another test's app may have their receiver already: each test has an app of its own.
        for (o in listOf(MeshBle, MeshNode)) o::class.java.getDeclaredField("watchingBluetooth").apply { isAccessible = true }.setBoolean(null, false)
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter.getRemoteDevice(board)).setBondState(BluetoothDevice.BOND_BONDED)
    }

    @After fun stop() { MeshBle.stop(); MeshNode.stop(); idle() }

    private fun idle(ms: Long = 0) {
        val node = MeshNode::class.java.getDeclaredField("h").apply { isAccessible = true }.get(MeshNode) as android.os.Handler
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
            // Not idle(): on a thread that ended it waits for ever, and the whole build with it.
            val done = CountDownLatch(1)
            node.post { done.countDown() }
            assertTrue("the node's thread is stuck or ended", done.await(20, TimeUnit.SECONDS))
        }
    }

    private fun off() {
        shadowOf(adapter).setEnabled(false)
        app.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF))
        idle()
    }

    private fun drop() {
        shadowOf(adapter.getRemoteDevice(board)).bluetoothGatts.forEach { g ->
            shadowOf(g).gattCallback.onConnectionStateChange(g, 0, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED)
        }
    }

    @Test fun theBoardsLinkSaysSo() {
        MeshBle.start(app, listOf(board), null) {}
        idle(2_000)
        assertTrue(MeshBle.status, "connecting" in MeshBle.status)
        off()
        assertTrue(MeshBle.status, "Bluetooth is off" in MeshBle.status)
    }

    @Test fun theNodesLinkSaysSoEvenWhenItDroppedFirst() {
        MeshNode.start(app, board, ByteArray(32)) {}
        idle(2_000)
        val before = MeshNode.status
        assertTrue(before, before.isNotEmpty() && "Bluetooth is off" !in before)
        drop() // "out of reach" comes just before Bluetooth says it's off
        idle()
        assertTrue(MeshNode.status, "Bluetooth is off" !in MeshNode.status)
        off()
        assertTrue(MeshNode.status, "Bluetooth is off" in MeshNode.status)
    }
}
