package com.rfsentinel.app.service

import android.Manifest
import android.app.Application
import com.rfsentinel.app.MainActivity
import com.rfsentinel.app.util.Permissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** The Quick Settings tile with the app closed: a scan without "Allow all the time" hears nothing until the app shows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ScanTileTest {
    private val app: Application = RuntimeEnvironment.getApplication()

    private fun tap(vararg extra: String) {
        ScanForegroundService.isRunning = false
        shadowOf(app).grantPermissions(*(Permissions.required() + extra).toTypedArray())
        Robolectric.buildService(ScanTileService::class.java).create().get().onClick()
    }

    @Test fun `location while in use, the scan starts and the app opens`() {
        tap()
        assertEquals(ScanForegroundService::class.java.name, shadowOf(app).nextStartedService.component?.className)
        assertEquals(MainActivity::class.java.name, shadowOf(app).nextStartedActivity.component?.className)
    }

    @Test fun `location all the time, the app stays closed`() {
        tap(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        assertEquals(ScanForegroundService::class.java.name, shadowOf(app).nextStartedService.component?.className)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun `refused by Android, the app that opens may start it, once`() {
        assertEquals(false, ScanTileService.takeStart())
        ScanForegroundService.isRunning = false
        val refusing = object : android.content.ContextWrapper(app) {
            override fun startForegroundService(service: android.content.Intent?) = throw IllegalStateException("refused")
        }
        shadowOf(app).grantPermissions(*Permissions.required().toTypedArray())
        val tile = Robolectric.buildService(ScanTileService::class.java).create().get()
        org.robolectric.util.ReflectionHelpers.setField(android.content.ContextWrapper::class.java, tile, "mBase", refusing)
        tile.onClick()
        assertEquals(MainActivity::class.java.name, shadowOf(app).nextStartedActivity.component?.className)
        assertTrue(ScanTileService.takeStart())
        assertEquals(false, ScanTileService.takeStart())
    }

    @Test fun `no location permission, only the app opens`() {
        ScanForegroundService.isRunning = false
        Robolectric.buildService(ScanTileService::class.java).create().get().onClick()
        assertNull(shadowOf(app).nextStartedService)
        assertTrue(shadowOf(app).nextStartedActivity.component?.className == MainActivity::class.java.name)
    }
}
