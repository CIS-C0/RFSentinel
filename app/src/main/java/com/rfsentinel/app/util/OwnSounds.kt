package com.rfsentinel.app.util

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import java.io.File

/**
 * The user's own alert sounds, one for each kind of alert: a copy of the picked file, kept on the phone. It replaces
 * the beeps or the detector effect; a file that no longer plays falls back to them.
 */
object OwnSounds {

    enum class Level(val label: String) {
        STRONG("Strong alert"), PROBABLE("Probable alert"), WEAK("Weak alert"), FOLLOWING("Something following you")
    }

    /** An alert is cut here: the voice waits for its end, and music stays low meanwhile. */
    const val MAX_MS = 5_000
    private const val MAX_BYTES = 5 * 1024 * 1024
    private const val TAG = "OwnSounds"

    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null

    fun level(rank: Int) = when {
        rank >= VoiceQueue.FOLLOWING -> Level.FOLLOWING
        rank == VoiceQueue.STRONG -> Level.STRONG
        rank == VoiceQueue.PROBABLE -> Level.PROBABLE
        else -> Level.WEAK
    }

    fun file(context: Context, level: Level) = File(File(context.filesDir, "alert_sounds"), level.name.lowercase())

    /** The picked file's name, or null while the built-in sound is used. */
    fun name(context: Context, level: Level): String? =
        if (file(context, level).isFile) Prefs.ownSoundName(context, level.name).ifBlank { "Your sound" } else null

    /** Copies [uri]; false, with the sound before it kept, when it isn't audio the phone plays or is over 5 MB. */
    fun set(context: Context, level: Level, uri: Uri): Boolean {
        val to = file(context, level)
        val tmp = File(to.path + ".new")
        return runCatching {
            to.parentFile!!.mkdirs()
            context.contentResolver.openInputStream(uri)!!.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        require(total <= MAX_BYTES) { "over 5 MB" }
                        out.write(buf, 0, n)
                    }
                }
            }
            require(playable(tmp)) { "not audio" }
            check(tmp.renameTo(to) || (to.delete() && tmp.renameTo(to))) { "not saved" }
            Prefs.setOwnSoundName(context, level.name, displayName(context, uri))
            true
        }.getOrElse { android.util.Log.w(TAG, "Sound not taken: ${it.message}"); tmp.delete(); false }
    }

    fun clear(context: Context, level: Level) { stop(); file(context, level).delete() }

    private fun playable(f: File): Boolean {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(f.path)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) != null &&
                (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) > 0
        } finally { runCatching { r.release() } }
    }

    private fun displayName(context: Context, uri: Uri) = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull().orEmpty().substringBeforeLast('.').take(40)

    /** Plays [level]'s own sound; returns how long it sounds (ms), or 0 when there is none or it doesn't play. */
    @Synchronized
    fun play(context: Context, attributes: AudioAttributes, level: Level): Int {
        val f = file(context, level)
        if (!f.isFile) return 0
        stop()
        val mp = MediaPlayer()
        return runCatching {
            mp.setAudioAttributes(attributes)
            mp.setDataSource(f.path)
            Beeper.gain(Prefs.alertSoundPercent(context)).let { mp.setVolume(it, it) }
            mp.prepare()
            mp.setOnCompletionListener { ended(it) }
            mp.start()
            player = mp
            main.postDelayed({ ended(mp) }, MAX_MS.toLong())
            mp.duration.coerceIn(1, MAX_MS)
        }.getOrElse { android.util.Log.w(TAG, "Own sound didn't play, built-in one used", it); mp.release(); 0 }
    }

    /** [mp] finished or ran its [MAX_MS]; nothing when another sound took its place, which released it. */
    @Synchronized
    private fun ended(mp: MediaPlayer) { if (player === mp) stop() }

    @Synchronized
    fun stop() {
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
    }
}
