package com.rfsentinel.app.alpr

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.rfsentinel.app.util.Online
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Camera locations not allowed: the maps fetch nothing and never say a download failed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CamerasOffTest {
    private val ctx = ApplicationProvider.getApplicationContext<Application>()

    @After fun reset() {
        Online.setForTest(emptySet())
        AlprStore.lastAutoFailureAt = 0L
        CctvStore.lastFailureAt = 0L
    }

    @Test
    fun aRefusedServiceIsNotAFailedDownload() = runBlocking {
        Online.setForTest(Online.Service.entries.toSet() - Online.Service.CAMERAS)
        // One that failed before the service was turned off is forgotten too.
        AlprStore.lastAutoFailureAt = 1L
        CctvStore.lastFailureAt = 1L
        assertFalse(AlprStore.autoDownload(ctx, 10.50, -20.51, 10.51, -20.50))
        assertFalse(CctvStore.autoDownload(ctx, 10.50, -20.51, 10.51, -20.50))
        assertEquals(0L, AlprStore.lastAutoFailureAt)
        assertEquals(0L, CctvStore.lastFailureAt)
    }
}
