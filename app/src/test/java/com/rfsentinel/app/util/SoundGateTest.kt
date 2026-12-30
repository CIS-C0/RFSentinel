package com.rfsentinel.app.util

import org.junit.Assert.assertEquals
import org.junit.Test

class SoundGateTest {

    @Test
    fun onlyAMoreUrgentSoundGoesOverOneStillPlaying() {
        val g = SoundGate()
        assertEquals(0L, g.foldedFor(VoiceQueue.WEAK, 0))
        g.sounds(VoiceQueue.PROBABLE, 0, 1_000)
        assertEquals(900L, g.foldedFor(VoiceQueue.WEAK, 100))
        assertEquals(900L, g.foldedFor(VoiceQueue.PROBABLE, 100))
        assertEquals(0L, g.foldedFor(VoiceQueue.STRONG, 100))
        assertEquals(0L, g.foldedFor(VoiceQueue.FOLLOWING, 100))
        assertEquals(0L, g.foldedFor(VoiceQueue.WEAK, 1_000)) // over: the next one plays
        g.sounds(VoiceQueue.FOLLOWING, 2_000, 1_000)
        g.clear() // muted: nothing is sounding any more
        assertEquals(0L, g.foldedFor(VoiceQueue.WEAK, 2_100))
    }

    @Test
    fun theSameLevelCanSoundAgainWhenAsked() {
        val g = SoundGate()
        g.sounds(VoiceQueue.PROBABLE, 0, 1_000)
        assertEquals(0L, g.foldedFor(VoiceQueue.PROBABLE, 100, sameAgain = true))
        assertEquals(900L, g.foldedFor(VoiceQueue.WEAK, 100, sameAgain = true))
    }
}
