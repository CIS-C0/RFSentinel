package com.rfsentinel.app.sdr

import kotlin.math.PI
import kotlin.math.sin

/** Audio tones, one per bit with no phase jump, sent over FM ([deviationHz]) or AM ([deviationHz] 0). */
internal fun TestRadio.tones(tones: DoubleArray, baud: Double, offsetHz: Double, amp: Double, noise: Double, deviationHz: Double) {
    val rate = P25Demod.SAMPLE_RATE
    val n = (tones.size * rate / baud).toInt()
    val audio = DoubleArray(n)
    var phase = 0.0
    for (k in 0 until n) { phase += 2 * PI * tones[minOf(tones.size - 1, (k * baud / rate).toInt())] / rate; audio[k] = sin(phase) }
    if (deviationHz > 0) add(n, offsetHz, amp, noise) { audio[it] * deviationHz }
    else add(n, offsetHz, amp, noise, { 1 + 0.8 * audio[it] })
}
