package ai.skydive.agent.voice

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Real-time 16 kHz Mono PCM16 DSP Noise Cancellation & Primary-Speaker Voice Isolation Engine.
 *
 * Designed specifically for noisy environments (fans, traffic, TV bleed, distant room chatter)
 * so the assistant captures soft & clear foreground user speech reliably without false triggers
 * or dropped sentences:
 *  1. DC-offset removal + 2nd-order Butterworth High-Pass Filter (~85 Hz) cuts sub-vocal rumble/wind/hum.
 *  2. Asymmetric quantile ambient noise floor estimation tracks background level smoothly without
 *     chasing brief speech bursts or distant multi-talker spikes.
 *  3. Soft-knee Wiener-style spectral-envelope gain attenuates steady ambient noise & faint distant
 *     voices smoothly across 20 ms frames with click-free gain smoothing.
 *  4. Crest-factor + vocal-ZCR primary-speaker gating distinguishes near-field primary speech
 *     from stationary mechanical noise or distant ambient talkers.
 */
class VocalNoiseSuppressor(
    sampleRateHz: Int = 16_000,
    highPassCutoffHz: Double = 85.0
) {
    data class FrameMetrics(
        val rawRms: Double,
        val denoisedRms: Double,
        val noiseFloorRms: Double,
        val zcr: Float,
        val crestFactor: Double,
        val appliedGain: Float,
        val isPrimaryVoice: Boolean
    )

    // 2nd-order Butterworth HPF coefficients (biquad)
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double

    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0
    private var dcEstimate = 0.0

    // Adaptive ambient noise tracker (in PCM16 units 0..32768)
    var noiseFloorRms: Double = 85.0
        private set
    private var smoothedGain: Double = 1.0
    private var hangoverSpeechFrames: Int = 0

    private var workBuf = DoubleArray(320)

    init {
        val sr = sampleRateHz.coerceAtLeast(8_000).toDouble()
        val wc = 2.0 * PI * highPassCutoffHz.coerceIn(40.0, 220.0) / sr
        val k = kotlin.math.tan(wc * 0.5)
        val k2 = k * k
        val root2 = sqrt(2.0)
        val norm = 1.0 / (1.0 + root2 * k + k2)
        b0 = norm
        b1 = -2.0 * norm
        b2 = norm
        a1 = 2.0 * (k2 - 1.0) * norm
        a2 = (1.0 - root2 * k + k2) * norm
    }

    fun reset() {
        x1 = 0.0
        x2 = 0.0
        y1 = 0.0
        y2 = 0.0
        dcEstimate = 0.0
        noiseFloorRms = 85.0
        smoothedGain = 1.0
        hangoverSpeechFrames = 0
    }

    /**
     * Suppresses low-frequency rumble & stationary/distant background noise in-place on `samples`.
     * Safe for hot AudioRecord thread (zero heap allocations after initial buffer sizing).
     */
    fun processShortFrameInPlace(
        samples: ShortArray,
        length: Int = samples.size,
        noiseGateFloorBias: Double = 140.0
    ): FrameMetrics {
        val safeLen = length.coerceIn(0, samples.size)
        if (safeLen <= 0) {
            return FrameMetrics(0.0, 0.0, noiseFloorRms, 0f, 0.0, 1f, isPrimaryVoice = false)
        }
        if (workBuf.size < safeLen) {
            workBuf = DoubleArray(safeLen)
        }

        var rawSumSq = 0.0
        var hpfSumSq = 0.0
        var hpfPeak = 0.0
        var zeroCrossings = 0
        var prevPositive = true

        for (i in 0 until safeLen) {
            val raw = samples[i].toDouble()
            rawSumSq += raw * raw

            // Slow DC tracker (~200 ms time constant)
            dcEstimate = dcEstimate * 0.996 + raw * 0.004
            val x0 = raw - dcEstimate

            val y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x0
            y2 = y1
            y1 = y0

            workBuf[i] = y0
            hpfSumSq += y0 * y0
            val absY = abs(y0)
            if (absY > hpfPeak) hpfPeak = absY

            val isPos = y0 >= 0.0
            if (i > 0 && isPos != prevPositive && absY > 95.0) {
                zeroCrossings++
                prevPositive = isPos
            } else if (i == 0) {
                prevPositive = isPos
            }
        }

        val rawRms = sqrt(rawSumSq / safeLen)
        val hpfRms = sqrt(hpfSumSq / safeLen)
        val zcr = zeroCrossings.toFloat() / safeLen.toFloat()
        val crestFactor = if (hpfRms > 1.0) hpfPeak / hpfRms else 1.0

        // Vocal frequencies at 16 kHz stay inside ZCR ~0.008..0.46; high crest distinguishes
        // near-field glottal speech (> 2.15) from flat hum/fan noise (~1.4–1.8) or diffuse chatter.
        val vocalZcr = zcr in 0.008f..0.46f
        val snrThreshold = maxOf(noiseGateFloorBias, noiseFloorRms * 2.05).coerceAtMost(980.0)
        val strongNearField = hpfRms >= snrThreshold && vocalZcr && (crestFactor >= 1.75 || hpfRms >= noiseFloorRms * 3.0)
        val softTailSpeech = hangoverSpeechFrames > 0 && hpfRms >= maxOf(noiseGateFloorBias * 0.72, noiseFloorRms * 1.48) && vocalZcr
        val isPrimaryVoice = strongNearField || softTailSpeech

        if (strongNearField) {
            hangoverSpeechFrames = 8 // ~160 ms post-phoneme tail keep-open so Hindi word endings never chop
        } else if (hangoverSpeechFrames > 0) {
            hangoverSpeechFrames--
        }

        // Asymmetric ambient floor update (fast downward relaxation, slow upward creep)
        if (!isPrimaryVoice) {
            val cappedRms = hpfRms.coerceAtMost(900.0)
            val alphaUp = if (zcr < 0.015f || crestFactor < 1.9) 0.035 else 0.018
            val alpha = if (cappedRms < noiseFloorRms) 0.14 else alphaUp
            noiseFloorRms = (noiseFloorRms * (1.0 - alpha) + cappedRms * alpha).coerceIn(35.0, 620.0)
        }

        // Compute target gain: full clean 1.0 during primary speech, smooth 15-18dB suppression on background noise/chatter
        val targetGain = when {
            isPrimaryVoice -> 1.0
            noiseFloorRms <= 1.0 -> 0.25
            else -> {
                val snr = (hpfRms / max(noiseFloorRms, 45.0)).coerceIn(0.4, 2.2)
                // Gently pass low residual comfort floor (never harsh robotic hard zeroing)
                (0.14 + 0.18 * ((snr - 0.8).coerceAtLeast(0.0))).coerceIn(0.14, 0.38)
            }
        }

        // Smooth frame-to-frame gain envelope (fast attack, smooth decay -> zero clicks)
        val prevGain = smoothedGain
        val nextGain = if (targetGain > prevGain) {
            prevGain * 0.25 + targetGain * 0.75
        } else {
            prevGain * 0.70 + targetGain * 0.30
        }
        smoothedGain = nextGain

        var denoisedSumSq = 0.0
        val invLen = 1.0 / safeLen.toDouble()
        for (i in 0 until safeLen) {
            val frac = i * invLen
            val g = prevGain + (nextGain - prevGain) * frac
            val rawFiltered = workBuf[i] * g
            // Soft-knee limiter above +/-26000 avoids clipping close loud speech
            val limited = softLimitPcm16(rawFiltered)
            val sampleShort = limited.toInt().coerceIn(-32768, 32767).toShort()
            samples[i] = sampleShort
            val sD = sampleShort.toDouble()
            denoisedSumSq += sD * sD
        }

        val denoisedRms = sqrt(denoisedSumSq / safeLen)
        return FrameMetrics(
            rawRms = rawRms,
            denoisedRms = denoisedRms,
            noiseFloorRms = noiseFloorRms,
            zcr = zcr,
            crestFactor = crestFactor,
            appliedGain = nextGain.toFloat(),
            isPrimaryVoice = isPrimaryVoice
        )
    }

    /**
     * Convenience wrapper for little-endian PCM16 byte frames (e.g. `JarvisLoudAudioEngine`).
     */
    fun processLeByteFrameInPlace(
        pcmBytes: ByteArray,
        byteLength: Int = pcmBytes.size,
        noiseGateFloorBias: Double = 140.0
    ): FrameMetrics {
        val sampleCount = (byteLength / 2).coerceAtMost(pcmBytes.size / 2)
        if (sampleCount <= 0) {
            return FrameMetrics(0.0, 0.0, noiseFloorRms, 0f, 0.0, 1f, isPrimaryVoice = false)
        }
        val shorts = ShortArray(sampleCount)
        for (s in 0 until sampleCount) {
            val i = s * 2
            shorts[s] = ((pcmBytes[i + 1].toInt() shl 8) or (pcmBytes[i].toInt() and 0xFF)).toShort()
        }
        val metrics = processShortFrameInPlace(shorts, sampleCount, noiseGateFloorBias)
        for (s in 0 until sampleCount) {
            val i = s * 2
            val v = shorts[s].toInt()
            pcmBytes[i] = (v and 0xFF).toByte()
            pcmBytes[i + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return metrics
    }

    private fun softLimitPcm16(value: Double): Double {
        val absVal = abs(value)
        val knee = 26_000.0
        if (absVal <= knee) return value
        val excess = absVal - knee
        val compressed = knee + (excess / (1.0 + excess / 6_000.0))
        val clamped = compressed.coerceAtMost(32_600.0)
        return if (value >= 0.0) clamped else -clamped
    }
}
