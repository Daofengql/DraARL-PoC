package cn.silverdragon.draarl.poc.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class VoiceRsEstimatorTest {

    @Test
    fun cleanVoiceProducesHighReadabilityAndStrength() {
        val estimator = VoiceRsEstimator()
        val frames = synthesizeSpeechFrames(frameCount = 24, amplitude = 0.28, noiseStd = 0.001, seed = 1)
        var latest: RsReport? = null
        for (frame in frames) {
            estimator.processFrame(frame)?.let { latest = it }
        }
        assertNotNull("Expected real-time RS update", latest)
        assertEquals(5, latest!!.readability)
        assertTrue("Expected strong S8..S9, got ${latest!!.strength}", latest!!.strength >= 8)

        val finalReport = estimator.finalizeAndReset()
        assertNotNull(finalReport)
        assertEquals(5, finalReport!!.readability)
        assertTrue("Expected final S8..S9, got ${finalReport.strength}", finalReport.strength >= 8)
    }

    @Test
    fun quietCleanVoiceKeepsHighReadabilityButLowersStrength() {
        val estimator = VoiceRsEstimator()
        // ~ -38 dBFS clean voice: intelligible but very soft microphone gain
        val frames = synthesizeSpeechFrames(frameCount = 20, amplitude = 0.025, noiseStd = 0.0001, seed = 2)
        for (frame in frames) estimator.processFrame(frame)

        val report = estimator.finalizeAndReset()
        assertNotNull(report)
        assertEquals("Quiet clean speech should remain R5", 5, report!!.readability)
        assertTrue("Very quiet speech should not report S9, got S${report.strength}", report.strength in 4..7)
    }

    @Test
    fun heavilyClippedVoicePenalizesReadabilityWhileKeepingHighStrength() {
        val estimator = VoiceRsEstimator()
        val frames = synthesizeSpeechFrames(
            frameCount = 20,
            amplitude = 1.8, // Drives hard clipping well beyond full scale
            noiseStd = 0.001,
            seed = 3
        )
        for (frame in frames) estimator.processFrame(frame)

        val report = estimator.finalizeAndReset()
        assertNotNull(report)
        assertTrue("Heavy clipping must degrade R <= 4, got R${report!!.readability}", report.readability <= 4)
        assertTrue("Loud clipped signal should still have strong S >= 7, got S${report.strength}", report.strength >= 7)
    }

    @Test
    fun widebandFmHissDegradesBothReadabilityAndStrength() {
        val estimator = VoiceRsEstimator()
        // Simulated noisy FM fringe signal with pauses exposing high noise floor + wideband hiss
        val frames = synthesizeSpeechWithPauses(
            speechFrames = 14,
            pauseFrames = 8,
            speechAmp = 0.16,
            noiseStd = 0.055,
            seed = 4
        )
        for (frame in frames) estimator.processFrame(frame)

        val report = estimator.finalizeAndReset()
        assertNotNull(report)
        assertTrue("Noisy FM fringe should have R <= 4, got R${report!!.readability}", report.readability <= 4)
        assertTrue("Noisy FM fringe should have S <= 6, got S${report.strength}", report.strength <= 6)
    }

    @Test
    fun bandLimitedPureWhiteNoiseIsMarkedUnreadable() {
        val estimator = VoiceRsEstimator()
        // Even if a hardware 3 kHz low-pass filter strips >3.5kHz hiss, in-band white noise must score R1..R2.
        val frames = synthesizeBandLimitedNoiseFrames(frameCount = 16, std = 0.15, seed = 5)
        for (frame in frames) estimator.processFrame(frame)

        val report = estimator.finalizeAndReset()
        assertNotNull(report)
        assertTrue("Pure in-band noise must be unreadable (R <= 2), got R${report!!.readability}", report.readability <= 2)
        assertTrue("Pure noise should have low S <= 3, got S${report.strength}", report.strength <= 3)
    }

    @Test
    fun packetDropsDegradeReadabilityComparedToCleanNetwork() {
        val cleanEst = VoiceRsEstimator()
        val lossyEst = VoiceRsEstimator()
        val frames = synthesizeSpeechFrames(frameCount = 24, amplitude = 0.25, noiseStd = 0.002, seed = 6)

        var cleanTs = 1_000L
        var lossyTs = 1_000L
        for (i in frames.indices) {
            if (i % 2 == 0) {
                cleanEst.onPacketArrived(cleanTs)
                cleanTs += 120L

                lossyEst.onPacketArrived(lossyTs)
                // Inject periodic 360ms gap (~2 missed packets every 3 received packets)
                lossyTs += if ((i / 2) % 3 == 1) 420L else 120L
            }
            cleanEst.processFrame(frames[i])
            lossyEst.processFrame(frames[i])
        }

        val cleanReport = cleanEst.finalizeAndReset()!!
        val lossyReport = lossyEst.finalizeAndReset()!!
        assertEquals(5, cleanReport.readability)
        assertTrue(
            "Packet loss should lower readability: clean=${cleanReport.readability}, lossy=${lossyReport.readability}",
            lossyReport.readability < cleanReport.readability
        )
    }

    @Test
    fun digitalSilenceAndBriefSquelchClickAreIgnored() {
        val estimator = VoiceRsEstimator()
        val silence = ShortArray(OpusFormat.FRAME_SAMPLES)
        for (i in 0 until 10) {
            assertNull(estimator.processFrame(silence))
        }
        assertNull("Pure digital silence should not emit a final RS", estimator.finalizeAndReset())

        // Brief 2-frame glitch (< MIN_FINAL_FRAMES=3) should not overwrite last valid session
        val clickFrames = synthesizeSpeechFrames(frameCount = 2, amplitude = 0.2, noiseStd = 0.001, seed = 7)
        for (f in clickFrames) estimator.processFrame(f)
        assertNull("Very brief glitch should not finalize as a full QSO turn", estimator.finalizeAndReset())
    }

    private fun synthesizeSpeechFrames(
        frameCount: Int,
        amplitude: Double,
        noiseStd: Double,
        seed: Long
    ): List<ShortArray> {
        val rng = Random(seed)
        val out = ArrayList<ShortArray>(frameCount)
        var sampleIdx = 0
        for (f in 0 until frameCount) {
            val pcm = ShortArray(OpusFormat.FRAME_SAMPLES)
            // Harmonic vocal-tract approximation (F0 ~ 180-220Hz + formants in 350..2200Hz)
            val f0 = 185.0 + 25.0 * sin(f * 0.4)
            for (i in pcm.indices) {
                val t = sampleIdx / OpusFormat.SAMPLE_RATE.toDouble()
                val harmonic =
                    0.50 * sin(2.0 * PI * f0 * t) +
                        0.30 * sin(2.0 * PI * (f0 * 2.0) * t) +
                        0.18 * sin(2.0 * PI * (f0 * 3.0) * t) +
                        0.10 * sin(2.0 * PI * (f0 * 5.0) * t)
                val v = harmonic * amplitude + rng.nextGaussian() * noiseStd
                pcm[i] = (v * 32767.0).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                sampleIdx++
            }
            out.add(pcm)
        }
        return out
    }

    private fun synthesizeSpeechWithPauses(
        speechFrames: Int,
        pauseFrames: Int,
        speechAmp: Double,
        noiseStd: Double,
        seed: Long
    ): List<ShortArray> {
        val rng = Random(seed)
        val total = speechFrames + pauseFrames
        val out = ArrayList<ShortArray>(total)
        var sampleIdx = 0
        for (f in 0 until total) {
            val isPause = f % 3 == 0 && (f / 3) < pauseFrames
            val pcm = ShortArray(OpusFormat.FRAME_SAMPLES)
            val f0 = 200.0
            for (i in pcm.indices) {
                val t = sampleIdx / OpusFormat.SAMPLE_RATE.toDouble()
                val voice = if (isPause) {
                    0.0
                } else {
                    (0.55 * sin(2.0 * PI * f0 * t) +
                        0.30 * sin(2.0 * PI * 400.0 * t) +
                        0.15 * sin(2.0 * PI * 800.0 * t)) * speechAmp
                }
                val v = voice + rng.nextGaussian() * noiseStd
                pcm[i] = (v * 32767.0).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                sampleIdx++
            }
            out.add(pcm)
        }
        return out
    }

    private fun synthesizeBandLimitedNoiseFrames(
        frameCount: Int,
        std: Double,
        seed: Long
    ): List<ShortArray> {
        val rng = Random(seed)
        val out = ArrayList<ShortArray>(frameCount)
        // Simple first-order low-pass + high-pass cascade (~300..2800Hz)
        var lp = 0.0
        var hpPrevX = 0.0
        var hpPrevY = 0.0
        val lpAlpha = 0.52
        val hpAlpha = 0.88
        for (f in 0 until frameCount) {
            val pcm = ShortArray(OpusFormat.FRAME_SAMPLES)
            for (i in pcm.indices) {
                val white = rng.nextGaussian() * std * 1.8
                lp += lpAlpha * (white - lp)
                val hp = hpAlpha * (hpPrevY + lp - hpPrevX)
                hpPrevX = lp
                hpPrevY = hp
                pcm[i] = (hp * 32767.0).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            out.add(pcm)
        }
        return out
    }
}
