package com.rfsentinel.app.data

import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DevicePhotosTest {
    private val c = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val mac = "5A:10:20:30:40:70"

    @Test
    fun aPhotoIsKeptSmallerByAddressAndABadFileChangesNothing() {
        val big = File(c.cacheDir, "big.jpg")
        big.outputStream().use { Bitmap.createBitmap(4000, 1000, Bitmap.Config.RGB_565).compress(Bitmap.CompressFormat.JPEG, 80, it) }
        assertNull(DevicePhotos.get(c, mac))
        assertTrue(DevicePhotos.set(c, mac, Uri.fromFile(big)))
        // From its bytes: decodeFile keeps the file open here, and Windows then refuses to delete it.
        val bytes = DevicePhotos.get(c, mac.lowercase())!!.readBytes()
        val kept = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertEquals(1600 to 400, kept.width to kept.height)
        val before = DevicePhotos.get(c, mac)!!.length()
        assertFalse(DevicePhotos.set(c, mac, Uri.fromFile(File(c.cacheDir, "x.txt").apply { writeText("not a picture") })))
        assertEquals(before, DevicePhotos.get(c, mac)!!.length())
        DevicePhotos.delete(c, mac)
        assertNull(DevicePhotos.get(c, mac))
    }

    @Test
    fun hugePhotosAreReadInPart() {
        assertEquals(1, DevicePhotos.sample(1600, 1200)); assertEquals(4, DevicePhotos.sample(8000, 6000))
    }
}
