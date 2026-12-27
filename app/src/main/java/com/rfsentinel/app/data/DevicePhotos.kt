package com.rfsentinel.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import java.io.File

/**
 * Your own photo of a device, kept by its address (so the list, watchlist and whitelist show the same one) in the app's
 * private folder. Saved as a new, smaller picture: the original's place, date and camera details aren't copied.
 */
object DevicePhotos {
    private const val MAX_SIDE = 1600

    private fun file(c: Context, mac: String) = File(File(c.filesDir, "photos").apply { mkdirs() }, mac.uppercase().replace(Regex("[^0-9A-Z]"), "") + ".jpg")

    fun get(c: Context, mac: String): File? = file(c, mac).takeIf { it.length() > 0 }

    fun delete(c: Context, mac: String) { file(c, mac).delete() }

    /** Where the camera app puts its full picture until [set] has read it. */
    fun shot(c: Context) = File(File(c.cacheDir, "exports").apply { mkdirs() }, "device-photo.jpg")

    /** False when [from] isn't a picture that can be read; the photo already there is then kept. */
    fun set(c: Context, mac: String, from: Uri): Boolean = runCatching {
        fun open() = c.contentResolver.openInputStream(from)!!
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, size) }
        if (size.outWidth <= 0 || size.outHeight <= 0) return false
        val turn = runCatching {
            when (open().use { ExifInterface(it) }.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) { 3 -> 180f; 6 -> 90f; 8 -> 270f; else -> 0f }
        }.getOrDefault(0f)
        val picture = open().use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample(size.outWidth, size.outHeight) }) } ?: return false
        val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(picture.width, picture.height))
        val small = Bitmap.createBitmap(picture, 0, 0, picture.width, picture.height, Matrix().apply { postScale(scale, scale); postRotate(turn) }, true)
        val part = File(file(c, mac).path + ".part")
        val saved = part.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        (saved && part.renameTo(file(c, mac))).also { if (!it) part.delete() }
    }.getOrDefault(false)

    /** The largest power of two that still leaves [MAX_SIDE] pixels: a 50 megapixel photo is never read whole. */
    internal fun sample(w: Int, h: Int): Int { var s = 1; while (maxOf(w, h) / (s * 2) >= MAX_SIDE) s *= 2; return s }
}
