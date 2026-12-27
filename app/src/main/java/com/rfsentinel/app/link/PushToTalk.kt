package com.rfsentinel.app.link

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import com.rfsentinel.app.util.AlertPlayer
import com.rfsentinel.app.util.HwLog
import com.rfsentinel.app.util.HwLogs
import com.rfsentinel.app.util.Permissions
import com.rfsentinel.app.util.Prefs
import com.rfsentinel.app.util.Voice
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Push to talk between linked phones ([LinkStore.talkOn], off until turned on): while its button on the Sentinel Link
 * screen or the main screen is held, the microphone records up to 10 s; let go, the clip goes to the group, sealed, over
 * Bluetooth ([PhoneLink.sendVoice]) and the internet relay, and over Meshtastic when asked ([LinkStore.talkMesh]): up to
 * 5 s then, as [MeshVoice]. The microphone is never open any other way. Clips are kept in memory only, the last few.
 */
object PushToTalk {
    /** Shorter is a tap, not speech. */
    private const val MIN_MS = 400
    private const val KEEP = 5
    /** Clips waiting to play; more are only listed. */
    private const val MAX_WAITING = 3
    private const val QUIET_MS = 400L
    private const val WAIT_FOR_QUIET_MS = 60_000L
    private const val CODEC_TIMEOUT_MS = 10_000L
    private const val TYPE = MediaFormat.MIMETYPE_AUDIO_AMR_WB

    class Heard(val name: String, val at: Long, val clip: TalkClip) {
        /** Played, or started to: a clip held back is offered until then. */
        @Volatile var played = false
    }

    /** The oldest clip held back and not heard yet: what the main screen offers. */
    val unheard: Heard? get() = clips.lastOrNull { !it.played }

    /** Over the mesh as well: asked for, and the node would take it. */
    fun overMesh(c: Context) = LinkStore.talkMesh(c) && LinkStore.meshOn(c) && MeshNode.canSend

    /** The ways a clip would go now, in words; empty: nobody in reach. */
    fun ways(c: Context): List<String> {
        val near = PhoneLink.linked.size
        return listOfNotNull("$near phone${if (near == 1) "" else "s"} over Bluetooth".takeIf { near > 0 },
            "the internet relay".takeIf { MqttRelay.ready }, "the mesh".takeIf { overMesh(c) })
    }
    fun maxMs(c: Context) = if (overMesh(c)) TalkCodec.MESH_MS else TalkCodec.MAX_MS

    /** The last clips heard, newest first. */
    @Volatile var clips: List<Heard> = emptyList()
        private set

    /** One press of the button. */
    private class Take(val since: Long) {
        /** Null while the button is held; then whether to send. */
        @Volatile var send: Boolean? = null
        @Volatile var why: String? = null
        @Synchronized fun end(send: Boolean, why: String? = null) { if (this.send == null) { this.why = why; this.send = send } }
    }

    @Volatile private var take: Take? = null
    /** When the recording running now started (elapsedRealtime), 0 with none: the screen shows it. */
    val recordingSince: Long get() = take?.takeIf { it.send == null }?.since ?: 0L

    private val main = Handler(Looper.getMainLooper())
    private val player = Executors.newSingleThreadExecutor { Thread(it, "rf-talk-play").apply { isDaemon = true } }
    private val waiting = AtomicInteger()

    private fun log(s: String) = HwLogs.link.log("Push to talk: $s")

    fun micAllowed(c: Context) = Permissions.granted(c, android.Manifest.permission.RECORD_AUDIO)

    /** Turned off, or the group changed: nothing stays. */
    fun clear() {
        take?.end(false)
        clips = emptyList()
        PhoneLink.boardChanged()
    }

    // ---------------------------------------------------------------- talking

    /** Records until [release], [maxMs], or a call; [done] (main thread) then gets what to tell, null when it went out. */
    fun hold(context: Context, done: (String?) -> Unit) {
        val c = context.applicationContext
        if (take != null || !LinkStore.talkOn(c) || !micAllowed(c)) return
        val t = Take(SystemClock.elapsedRealtime())
        take = t
        Thread({
            val said = try {
                val pcm = try { record(c, t) } finally { take = null }
                if (t.send == true) send(c, pcm) else (t.why ?: "Not sent").also { log("recording dropped") }
            } catch (e: Exception) {
                log("recording failed: ${HwLog.describe(e)}")
                "The microphone or its encoder didn't work, nothing was sent"
            }
            main.post { done(said) }
        }, "rf-talk").start()
    }

    /** The button was let go ([send]), or the screen was left (not sent). */
    fun release(send: Boolean) { take?.end(send, if (send) null else "Not sent: the screen was left") }

    @SuppressLint("MissingPermission") // hold() checks it
    private fun record(c: Context, t: Take): ByteArray {
        val am = c.getSystemService(AudioManager::class.java)
        val out = ByteArrayOutputStream()
        val most = maxMs(c) / TalkCodec.FRAME_MS * TalkCodec.PCM_FRAME
        val buf = ByteArray(TalkCodec.PCM_FRAME)
        val r = AudioRecord(MediaRecorder.AudioSource.MIC, TalkCodec.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(AudioRecord.getMinBufferSize(TalkCodec.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), buf.size * 10))
        // Music pauses while the microphone listens.
        val focus = focus(am, AudioManagerCompat.AUDIOFOCUS_GAIN_TRANSIENT, AlertPlayer.alertSpeech(c))
        try {
            check(r.state == AudioRecord.STATE_INITIALIZED) { "no microphone" }
            r.startRecording()
            check(r.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "the microphone is busy" }
            log("recording")
            while (t.send == null) {
                val n = r.read(buf, 0, buf.size)
                check(n > 0) { "the microphone stopped, $n" }
                out.write(buf, 0, n)
                if (inCall(am)) t.end(false, "Not sent: a call came in")
                if (out.size() >= most) t.end(true)
            }
        } finally {
            runCatching { r.stop() }
            r.release()
            AudioManagerCompat.abandonAudioFocusRequest(am, focus)
        }
        return out.toByteArray()
    }

    /** What to tell, null when it went out. */
    private fun send(c: Context, pcm: ByteArray): String? {
        val ms = pcm.size / TalkCodec.PCM_FRAME * TalkCodec.FRAME_MS
        if (ms < MIN_MS) return "Hold the button while you speak"
        // Android hands out silence when its microphone switch is off.
        if (pcm.all { it.toInt() == 0 }) { log("only silence came from the microphone"); return "Nothing heard: is the phone's microphone switched off?" }
        val key = LinkStore.groupKey(c) ?: return "Not linked"
        val mesh = overMesh(c)
        val near = PhoneLink.linked.size
        val parts = if (near == 0 && !MqttRelay.ready) emptyList() else TalkCodec.parts(encode(pcm))
        if (parts == null) log("the encoder gave another format")
        if (parts == null && !mesh) return "This phone's encoder didn't work, nothing was sent"
        val now = System.currentTimeMillis()
        val clip = LinkCrypto.randomId().toInt()
        val me = LinkStore.myId(c)
        fun seal(l: List<ByteArray>, small: Boolean) = l.mapIndexed { i, p ->
            MeshCodec.sealVoice(MeshCodec.messageKey(key), TalkPart(me, LinkStore.nextMeshCounter(c), now, clip, i, l.size, p, small))
        }
        val packets = seal(parts.orEmpty(), false)
        // The same clip number both ways: a phone reached twice plays it once.
        val meshed = if (mesh) seal(TalkCodec.meshParts(MeshVoice.encode(pcm)), true).count { MeshNode.send(it, urgent = true) } else 0
        if (near > 0) PhoneLink.sendVoice(packets)
        val relayed = packets.count { MqttRelay.send(it) }
        log("$ms ms in ${packets.size} parts, ${packets.sumOf { it.size }} bytes: to $near over Bluetooth, $relayed parts through the internet relay, $meshed packets over the mesh")
        return if (near == 0 && relayed == 0 && meshed == 0) "No phone in reach, nothing was sent" else null
    }

    // ---------------------------------------------------------------- hearing

    /** A clip of the group came in, whole or with parts missing. */
    fun received(context: Context, name: String, clip: TalkClip) {
        val c = context.applicationContext
        val h = Heard(name, System.currentTimeMillis(), clip)
        synchronized(this) { clips = (listOf(h) + clips).take(KEEP) }
        PhoneLink.boardChanged()
        if (LinkStore.talkHeld(c)) log("a clip waits for a tap") else play(c, h, asked = false)
    }

    /** Plays [h] once nothing else speaks. [asked]: tapped on the screen, so it plays though alerts are muted. */
    fun play(context: Context, h: Heard, asked: Boolean) {
        val c = context.applicationContext
        if (waiting.get() >= MAX_WAITING) { log("a clip not played: $MAX_WAITING are waiting"); return }
        h.played = true
        PhoneLink.boardChanged()
        waiting.incrementAndGet()
        player.execute {
            try { playNow(c, h.clip, asked) } catch (e: Exception) { log("playing failed: ${HwLog.describe(e)}") } finally { waiting.decrementAndGet() }
        }
    }

    private fun playNow(c: Context, clip: TalkClip, asked: Boolean) {
        fun off() = !LinkStore.talkOn(c) || (!asked && Prefs.alertsSilenced(c))
        if (off()) { log("a clip not played: muted"); return }
        val am = c.getSystemService(AudioManager::class.java)
        val pcm = TalkCodec.withGaps(if (clip.mesh) MeshVoice.decode(clip.frames()) else decode(clip.frames()), clip.parts, clip.mesh)
        if (!awaitQuiet(am)) { log("a clip not played: something else kept speaking"); return }
        if (off()) { log("a clip not played: muted"); return }
        val attrs = AlertPlayer.alertSpeech(c)
        val focus = focus(am, AudioManagerCompat.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, attrs)
        val format = AudioFormat.Builder().setSampleRate(TalkCodec.RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        var track: AudioTrack? = null
        try {
            val min = AudioTrack.getMinBufferSize(TalkCodec.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack(attrs, format, maxOf(min, TalkCodec.PCM_FRAME * 5), AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
            track = t
            t.play()
            var at = 0
            while (at < pcm.size) {
                if (off()) { log("a clip stopped: muted"); t.pause(); return }
                // An alert goes first: the clip stops for it, then goes on.
                if (!quiet(am)) {
                    t.pause()
                    if (!awaitQuiet(am)) { log("a clip stopped: something else kept speaking"); return }
                    t.play()
                }
                val n = t.write(pcm, at, minOf(TalkCodec.PCM_FRAME, pcm.size - at))
                check(n > 0) { "the speaker refused, $n" }
                at += n
            }
            t.stop() // plays what it still holds
            val end = SystemClock.elapsedRealtime() + 1_000
            while (t.playbackHeadPosition < pcm.size / 2 && SystemClock.elapsedRealtime() < end) Thread.sleep(20)
            log("a clip played, ${clip.ms} ms" + if (clip.complete) "" else ", ${clip.parts.count { it == null }} of ${clip.parts.size} parts missing")
        } finally {
            track?.release()
            AudioManagerCompat.abandonAudioFocusRequest(am, focus)
        }
    }

    /** No alert speaking or beeping, no call, and the microphone isn't open. */
    private fun quiet(am: AudioManager) = Voice.busyPriority == 0 && !AlertPlayer.sounding && take == null && !inCall(am)

    /** Quiet for [QUIET_MS] (an alert's words follow its beeps after a moment); false when it takes too long. */
    private fun awaitQuiet(am: AudioManager): Boolean {
        val end = SystemClock.elapsedRealtime() + WAIT_FOR_QUIET_MS
        var since = SystemClock.elapsedRealtime()
        while (true) {
            val now = SystemClock.elapsedRealtime()
            if (!quiet(am)) since = now
            if (now - since >= QUIET_MS) return true
            if (now > end) return false
            Thread.sleep(50)
        }
    }

    private fun inCall(am: AudioManager) = am.mode != AudioManager.MODE_NORMAL

    private fun focus(am: AudioManager, gain: Int, attrs: android.media.AudioAttributes): AudioFocusRequestCompat =
        AudioFocusRequestCompat.Builder(gain).setAudioAttributes(AudioAttributesCompat.wrap(attrs)!!).setOnAudioFocusChangeListener { }.build()
            .also { AudioManagerCompat.requestAudioFocus(am, it) }

    // ---------------------------------------------------------------- Android's own codec

    private fun encode(pcm: ByteArray): ByteArray = run(MediaCodec.createEncoderByType(TYPE), pcm, TalkCodec.PCM_FRAME, true)

    private fun decode(frames: ByteArray): ByteArray = run(MediaCodec.createDecoderByType(TYPE), frames, TalkCodec.FRAME, false)

    /** Everything [codec] makes of [input], given one frame of [step] bytes at a time. */
    private fun run(codec: MediaCodec, input: ByteArray, step: Int, encode: Boolean): ByteArray {
        try {
            val format = MediaFormat.createAudioFormat(TYPE, TalkCodec.RATE, 1)
            if (encode) format.setInteger(MediaFormat.KEY_BIT_RATE, 12_650)
            codec.configure(format, null, null, if (encode) MediaCodec.CONFIGURE_FLAG_ENCODE else 0)
            codec.start()
            val out = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            val end = SystemClock.elapsedRealtime() + CODEC_TIMEOUT_MS
            var at = 0
            var fed = false
            while (true) {
                check(SystemClock.elapsedRealtime() < end) { "the codec took too long" }
                if (!fed) codec.dequeueInputBuffer(5_000).takeIf { it >= 0 }?.let { i ->
                    val n = minOf(step, input.size - at)
                    val time = at / step * TalkCodec.FRAME_MS * 1_000L
                    if (n == step) {
                        codec.getInputBuffer(i)!!.apply { clear(); put(input, at, n) }
                        codec.queueInputBuffer(i, 0, n, time, 0)
                        at += n
                    } else {
                        // Done; a piece of a frame at the end isn't worth a codec's surprise.
                        codec.queueInputBuffer(i, 0, 0, time, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        fed = true
                    }
                }
                val o = codec.dequeueOutputBuffer(info, if (fed) 5_000L else 0L)
                if (o < 0) continue
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val b = ByteArray(info.size)
                    codec.getOutputBuffer(o)!!.apply { position(info.offset); get(b) }
                    out.write(b)
                }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return out.toByteArray()
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
    }
}
