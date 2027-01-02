package cn.silverdragon.draarl.poc.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Snapshot of an objective voice RS signal report computed from 16 kHz mono PCM
 * and optional UDP packet-arrival continuity metrics.
 */
data class RsReport(
    val readability: Int, // 1..5
    val strength: Int,    // 1..9
    val snrDb: Int,       // Estimated effective SNR in dB
    val activeFrames: Int
) {
    val code: String
        get() = "$readability$strength"
}

/**
 * Pure-Kotlin, zero-dependency real-time + end-of-turn RS estimator tailored for
 * low-spec Android PoC devices (MT6737M / MT6761, minSdk 21, zero NDK).
 *
 * Works across mixed audio sources:
 * - Analog repeater/transceiver bridged audio (squelched FM hiss or open-squelch noise)
 * - Direct PoC client voice (quiet mic, clipping/over-modulation, ambient noise, packet drops)
 */
class VoiceRsEstimator(
    private val sampleRate: Int = OpusFormat.SAMPLE_RATE
) {
    private data class FrameMetrics(
        val rmsDb: Double,
        val voiceDb: Double,
        val clipRatio: Double,
        val hfRatio: Double,
        val oobRatio: Double,
        val sfmVoice: Double,
        val isVoiceLike: Boolean
    )

    private data class PacketEvent(
        val timestampMs: Long,
        val missedCount: Int
    )

    private val lock = Any()

    // Pre-allocated FFT buffers (zero per-frame array allocations for FFT math).
    private val fftRe = DoubleArray(FFT_SIZE)
    private val fftIm = DoubleArray(FFT_SIZE)
    private val avgPower = DoubleArray(HALF_FFT + 1)

    // Rolling real-time window (last ~3s of non-silent frames) and full-turn session buffer.
    private val recentFrames = ArrayDeque<FrameMetrics>(REALTIME_WINDOW_FRAMES + 2)
    private val sessionFrames = ArrayList<FrameMetrics>(256)

    // Packet-arrival continuity tracking (optional; pure-audio callers can omit onPacketArrived).
    private val recentPackets = ArrayDeque<PacketEvent>(REALTIME_PACKET_WINDOW + 2)
    private var lastPacketAtMs: Long = -1L
    private var sessionReceivedPackets: Int = 0
    private var sessionMissedPackets: Int = 0

    // Smoothed state for real-time hysteresis.
    private var framesSincePublish: Int = 0
    private var emaR: Double = Double.NaN
    private var emaS: Double = Double.NaN
    private var emaSnr: Double = Double.NaN
    private var displayedR: Int = 0
    private var displayedS: Int = 0
    private var lastRealtimeReport: RsReport? = null

    /**
     * Records a received UDP voice packet arrival timestamp (monotonic ms) to estimate
     * network continuity / drop penalty for readability (R).
     */
    fun onPacketArrived(timestampMs: Long) {
        synchronized(lock) {
            var missed = 0
            if (lastPacketAtMs >= 0L) {
                val delta = timestampMs - lastPacketAtMs
                if (delta in (PACKET_JITTER_TOLERANCE_MS + 1L) until SESSION_GAP_MS) {
                    missed = max(1, floor((delta - 60.0) / EXPECTED_PACKET_INTERVAL_MS).toInt() - 1)
                }
            }
            lastPacketAtMs = timestampMs
            sessionReceivedPackets++
            sessionMissedPackets += missed

            if (recentPackets.size >= REALTIME_PACKET_WINDOW) {
                recentPackets.removeFirst()
            }
            recentPackets.addLast(PacketEvent(timestampMs, missed))
        }
    }

    /**
     * Feeds one decoded mono 16-bit PCM frame (typically 960 samples = 60ms @ 16kHz).
     * Returns an updated real-time [RsReport] every few frames once enough audio is collected,
     * or null when no UI refresh is needed for this frame.
     */
    fun processFrame(pcm: ShortArray): RsReport? {
        if (pcm.isEmpty()) return null
        synchronized(lock) {
            val metrics = analyzeFrame(pcm) ?: return null
            if (recentFrames.size >= REALTIME_WINDOW_FRAMES) {
                recentFrames.removeFirst()
            }
            recentFrames.addLast(metrics)
            if (sessionFrames.size < MAX_SESSION_FRAMES) {
                sessionFrames.add(metrics)
            }
            framesSincePublish++

            val shouldPublish = when {
                lastRealtimeReport == null -> recentFrames.size >= MIN_REALTIME_FRAMES
                else -> framesSincePublish >= REALTIME_PUBLISH_STRIDE_FRAMES
            }
            if (!shouldPublish) return null

            framesSincePublish = 0
            val lossRatio = computeRealtimeLossRatio()
            val raw = evaluateWindow(recentFrames, lossRatio) ?: return null
            val smoothed = applyRealtimeSmoothing(raw, recentFrames.size)
            lastRealtimeReport = smoothed
            return smoothed
        }
    }

    fun currentRealtimeReport(): RsReport? = synchronized(lock) { lastRealtimeReport }

    /**
     * Finalizes the current RX turn across all collected non-silent frames and resets state
     * for the next speaker. Returns null if the turn was too brief (e.g. squelch click).
     */
    fun finalizeAndReset(): RsReport? {
        synchronized(lock) {
            val report = if (sessionFrames.size >= MIN_FINAL_FRAMES) {
                val lossRatio = computeSessionLossRatio()
                evaluateWindow(sessionFrames, lossRatio)?.let { raw ->
                    RsReport(
                        readability = raw.r.roundToInt().coerceIn(1, 5),
                        strength = raw.s.roundToInt().coerceIn(1, 9),
                        snrDb = raw.snrDb.roundToInt().coerceIn(0, 40),
                        activeFrames = sessionFrames.size
                    )
                }
            } else {
                null
            }
            resetLocked()
            return report
        }
    }

    fun reset() {
        synchronized(lock) {
            resetLocked()
        }
    }

    private fun resetLocked() {
        recentFrames.clear()
        sessionFrames.clear()
        recentPackets.clear()
        lastPacketAtMs = -1L
        sessionReceivedPackets = 0
        sessionMissedPackets = 0
        framesSincePublish = 0
        emaR = Double.NaN
        emaS = Double.NaN
        emaSnr = Double.NaN
        displayedR = 0
        displayedS = 0
        lastRealtimeReport = null
    }

    private fun analyzeFrame(pcm: ShortArray): FrameMetrics? {
        val n = pcm.size
        var sumSq = 0.0
        var clipCount = 0
        for (i in 0 until n) {
            val s = pcm[i].toInt()
            if (abs(s) >= CLIP_THRESHOLD) clipCount++
            val norm = s / 32768.0
            sumSq += norm * norm
        }
        val rms = sqrt(sumSq / n)
        val rmsDb = 20.0 * log10(rms + EPS_RMS)
        if (rmsDb < SILENCE_THRESHOLD_DB) {
            return null
        }

        // Compute averaged 256-point Hann-windowed power spectrum across the frame.
        avgPower.fill(0.0)
        val segments = if (n >= FFT_SIZE) {
            val count = min(3, max(1, (n - FFT_SIZE) / FFT_HOP + 1))
            val maxStart = n - FFT_SIZE
            for (seg in 0 until count) {
                val start = if (count == 1) 0 else (seg * maxStart) / (count - 1)
                accumulateSpectrum(pcm, start, FFT_SIZE)
            }
            count
        } else {
            accumulateSpectrum(pcm, 0, n)
            1
        }
        val invSeg = 1.0 / segments
        for (k in 0..HALF_FFT) {
            avgPower[k] *= invSeg
        }

        val binHz = sampleRate.toDouble() / FFT_SIZE
        // Keep sub-100Hz (50/60Hz hum & wind rumble) as LF noise, and include 125..3000Hz
        // so normal male fundamental frequencies (~120..220Hz) are never penalized as rumble.
        val lfStart = 1
        val lfEnd = max(1, (100.0 / binHz).roundToInt())
        val voiceStart = max(lfEnd + 1, (125.0 / binHz).roundToInt())
        val voiceEnd = min(HALF_FFT, (3000.0 / binHz).roundToInt())
        val hfStart = min(HALF_FFT, (3500.0 / binHz).roundToInt())
        val hfEnd = min(HALF_FFT, (7500.0 / binHz).roundToInt())

        var eLf = 0.0
        for (k in lfStart..lfEnd) eLf += avgPower[k]

        var eVoice = 0.0
        var logSumVoice = 0.0
        var voiceBins = 0
        for (k in voiceStart..voiceEnd) {
            val p = avgPower[k]
            eVoice += p
            logSumVoice += ln(p + EPS_PWR)
            voiceBins++
        }

        var eHf = 0.0
        for (k in hfStart..hfEnd) eHf += avgPower[k]

        val voiceMean = if (voiceBins > 0) eVoice / voiceBins else 0.0
        val geomMean = if (voiceBins > 0) exp(logSumVoice / voiceBins) else 0.0
        val sfmVoice = (geomMean / (voiceMean + EPS_PWR)).coerceIn(0.0, 1.0)

        val hfRatio = (eHf / (eVoice + eHf + EPS_PWR)).coerceIn(0.0, 1.0)
        val oobRatio = ((eLf + eHf) / (eLf + eVoice + eHf + EPS_PWR)).coerceIn(0.0, 1.0)
        val voiceDb = 10.0 * log10(eVoice + EPS_PWR)
        val clipRatio = clipCount.toDouble() / n
        val isVoiceLike = sfmVoice < VOICE_SFM_THRESHOLD && hfRatio < VOICE_HF_THRESHOLD

        return FrameMetrics(
            rmsDb = rmsDb,
            voiceDb = voiceDb,
            clipRatio = clipRatio,
            hfRatio = hfRatio,
            oobRatio = oobRatio,
            sfmVoice = sfmVoice,
            isVoiceLike = isVoiceLike
        )
    }

    private fun accumulateSpectrum(pcm: ShortArray, start: Int, copyLen: Int) {
        for (i in 0 until FFT_SIZE) {
            fftRe[i] = if (i < copyLen) (pcm[start + i] / 32768.0) * HANN_WINDOW[i] else 0.0
            fftIm[i] = 0.0
        }
        fft256InPlace(fftRe, fftIm)
        for (k in 0..HALF_FFT) {
            val re = fftRe[k]
            val im = fftIm[k]
            val scale = if (k == 0 || k == HALF_FFT) POWER_SCALE_DC else POWER_SCALE_AC
            avgPower[k] += (re * re + im * im) * scale
        }
    }

    private data class RawEvaluation(
        val r: Double,
        val s: Double,
        val snrDb: Double
    )

    private fun evaluateWindow(frames: Collection<FrameMetrics>, lossRatio: Double): RawEvaluation? {
        if (frames.isEmpty()) return null
        val list = if (frames is List<FrameMetrics>) frames else frames.toList()
        val count = list.size

        val rmsValues = DoubleArray(count)
        val voiceCandidateRms = ArrayList<Double>(count)
        val voiceCandidateSfm = ArrayList<Double>(count)
        val voiceCandidateHf = ArrayList<Double>(count)
        val voiceCandidateOob = ArrayList<Double>(count)
        var clipWeightedSum = 0.0
        var voiceLikeCount = 0

        for (i in 0 until count) {
            val f = list[i]
            rmsValues[i] = f.rmsDb
            if (f.isVoiceLike) {
                voiceLikeCount++
                voiceCandidateRms.add(f.rmsDb)
                voiceCandidateSfm.add(f.sfmVoice)
                voiceCandidateHf.add(f.hfRatio)
                voiceCandidateOob.add(f.oobRatio)
            }
            clipWeightedSum += f.clipRatio
        }

        val voiceRatio = voiceLikeCount.toDouble() / count
        val useVoiceSubset = voiceCandidateRms.size >= max(2, count / 5)

        val sigDb: Double
        val sfmMed: Double
        val hfMed: Double
        val oobMed: Double
        val clipRatio: Double

        if (useVoiceSubset) {
            sigDb = percentile(voiceCandidateRms, 0.75)
            sfmMed = percentile(voiceCandidateSfm, 0.50)
            hfMed = percentile(voiceCandidateHf, 0.50)
            oobMed = percentile(voiceCandidateOob, 0.50)
            // Compute clipping over top-energy voice frames so silences don't dilute burst clipping.
            val activeClips = list.asSequence().filter { it.isVoiceLike }.map { it.clipRatio }.toList()
            clipRatio = percentile(activeClips, 0.80)
        } else {
            sigDb = percentile(rmsValues, 0.75)
            sfmMed = percentile(list.map { it.sfmVoice }, 0.50)
            hfMed = percentile(list.map { it.hfRatio }, 0.50)
            oobMed = percentile(list.map { it.oobRatio }, 0.50)
            clipRatio = clipWeightedSum / count
        }

        // Spectral blind SNR estimate (works even on hard-squelched FM with zero pause frames).
        val snrSpec = (34.0 - 52.0 * max(sfmMed - 0.06, 0.0) - 45.0 * max(hfMed - 0.05, 0.0))
            .coerceIn(0.0, 34.0)

        // Temporal noise-floor SNR estimate (when pause/noise frames are observed in the window).
        val noiseFloorDb = percentile(rmsValues, 0.15)
        val dynamicRangeDb = sigDb - noiseFloorDb
        val lowEnergyCount = rmsValues.count { it <= noiseFloorDb + 2.5 }
        val hasObservedNoiseFloor = count >= 12 && dynamicRangeDb > 4.0 && lowEnergyCount >= 3

        val snrEff = if (hasObservedNoiseFloor) {
            val snrTime = (sigDb - noiseFloorDb).coerceIn(0.0, 40.0)
            min(0.65 * snrTime + 0.35 * snrSpec, snrSpec + 6.0).coerceIn(0.0, 40.0)
        } else {
            snrSpec
        }

        // Strength S (1..9): SNR-driven with quiet-level correction for very soft PoC mics.
        val sSnr = 1.0 + snrEff.coerceIn(0.0, 28.0) / 3.5
        val lowLevelPenalty = if (sigDb >= QUIET_LEVEL_THRESHOLD_DB) {
            0.0
        } else {
            min(4.0, (QUIET_LEVEL_THRESHOLD_DB - sigDb) / 4.0)
        }
        val sRaw = (sSnr - lowLevelPenalty).coerceIn(1.0, 9.0)

        // Readability R (1..5): SNR base minus objective distortion/noise/network penalties.
        val rBase = 1.0 + snrEff.coerceIn(0.0, 24.0) / 6.0
        val clipPenalty = if (clipRatio > 0.005) {
            min(2.0, (clipRatio - 0.005) * 30.0)
        } else {
            0.0
        }
        val oobPenalty = min(
            1.8,
            5.0 * max(hfMed - 0.15, 0.0) + 3.0 * max(oobMed - 0.30, 0.0)
        )
        val flatPenalty = if (sfmMed > 0.38) {
            min(2.5, (sfmMed - 0.38) * 10.0)
        } else {
            0.0
        }
        val noVoicePenalty = if (voiceRatio < 0.15 && count >= 4) {
            min(2.0, (0.15 - voiceRatio) * 14.0)
        } else {
            0.0
        }
        val netPenalty = if (lossRatio > 0.03) {
            min(2.0, (lossRatio - 0.03) * 8.0)
        } else {
            0.0
        }

        val rRaw = (rBase - clipPenalty - oobPenalty - flatPenalty - noVoicePenalty - netPenalty)
            .coerceIn(1.0, 5.0)

        return RawEvaluation(r = rRaw, s = sRaw, snrDb = snrEff)
    }

    private fun applyRealtimeSmoothing(raw: RawEvaluation, activeFrames: Int): RsReport {
        if (emaR.isNaN()) {
            emaR = raw.r
            emaS = raw.s
            emaSnr = raw.snrDb
            displayedR = raw.r.roundToInt().coerceIn(1, 5)
            displayedS = raw.s.roundToInt().coerceIn(1, 9)
        } else {
            emaR = EMA_ALPHA * raw.r + (1.0 - EMA_ALPHA) * emaR
            emaS = EMA_ALPHA * raw.s + (1.0 - EMA_ALPHA) * emaS
            emaSnr = EMA_ALPHA * raw.snrDb + (1.0 - EMA_ALPHA) * emaSnr
            displayedR = quantizeWithHysteresis(emaR, displayedR, 1, 5)
            displayedS = quantizeWithHysteresis(emaS, displayedS, 1, 9)
        }
        return RsReport(
            readability = displayedR,
            strength = displayedS,
            snrDb = emaSnr.roundToInt().coerceIn(0, 40),
            activeFrames = activeFrames
        )
    }

    private fun quantizeWithHysteresis(value: Double, current: Int, minVal: Int, maxVal: Int): Int {
        var next = current.coerceIn(minVal, maxVal)
        while (next < maxVal && value >= next + 0.5 + HYSTERESIS_BAND) {
            next++
        }
        while (next > minVal && value <= next - 0.5 - HYSTERESIS_BAND) {
            next--
        }
        return next
    }

    private fun computeRealtimeLossRatio(): Double {
        if (recentPackets.size < 2) return 0.0
        var missed = 0
        for (ev in recentPackets) missed += ev.missedCount
        val total = recentPackets.size + missed
        return if (total > 0) missed.toDouble() / total else 0.0
    }

    private fun computeSessionLossRatio(): Double {
        val total = sessionReceivedPackets + sessionMissedPackets
        return if (total >= 2) sessionMissedPackets.toDouble() / total else 0.0
    }

    companion object {
        private const val FFT_SIZE = 256
        private const val HALF_FFT = FFT_SIZE / 2
        private const val FFT_HOP = 320

        private const val EPS_RMS = 1e-6
        private const val EPS_PWR = 1e-12
        private const val SILENCE_THRESHOLD_DB = -55.0
        private const val CLIP_THRESHOLD = 32_000
        private const val QUIET_LEVEL_THRESHOLD_DB = -26.0
        private const val VOICE_SFM_THRESHOLD = 0.45
        private const val VOICE_HF_THRESHOLD = 0.42

        private const val REALTIME_WINDOW_FRAMES = 50 // ~3s @ 60ms/frame
        private const val MIN_REALTIME_FRAMES = 2
        private const val REALTIME_PUBLISH_STRIDE_FRAMES = 4 // ~240ms
        private const val MIN_FINAL_FRAMES = 3 // ~180ms minimum valid speech turn
        private const val MAX_SESSION_FRAMES = 2_000 // ~120s cap

        private const val EXPECTED_PACKET_INTERVAL_MS = 120.0
        private const val PACKET_JITTER_TOLERANCE_MS = 220L
        private const val SESSION_GAP_MS = 1_100L
        private const val REALTIME_PACKET_WINDOW = 25 // ~3s @ 120ms/packet

        private const val EMA_ALPHA = 0.35
        private const val HYSTERESIS_BAND = 0.32

        private val HANN_WINDOW = DoubleArray(FFT_SIZE) { i ->
            0.5 - 0.5 * cos(2.0 * PI * i / FFT_SIZE)
        }
        private val WINDOW_POWER_SUM = HANN_WINDOW.sumOf { it * it }
        private val POWER_SCALE_DC = 1.0 / (FFT_SIZE * WINDOW_POWER_SUM)
        private val POWER_SCALE_AC = 2.0 / (FFT_SIZE * WINDOW_POWER_SUM)

        private val BIT_REVERSAL = IntArray(FFT_SIZE) { idx ->
            var x = idx
            var rev = 0
            for (bit in 0 until 8) {
                rev = (rev shl 1) or (x and 1)
                x = x ushr 1
            }
            rev
        }

        private fun fft256InPlace(re: DoubleArray, im: DoubleArray) {
            for (i in 0 until FFT_SIZE) {
                val j = BIT_REVERSAL[i]
                if (j > i) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var size = 2
            while (size <= FFT_SIZE) {
                val half = size ushr 1
                val stepAngle = -2.0 * PI / size
                val wStepRe = cos(stepAngle)
                val wStepIm = sin(stepAngle)
                var base = 0
                while (base < FFT_SIZE) {
                    var wRe = 1.0
                    var wIm = 0.0
                    for (k in 0 until half) {
                        val even = base + k
                        val odd = even + half
                        val oRe = re[odd] * wRe - im[odd] * wIm
                        val oIm = re[odd] * wIm + im[odd] * wRe
                        re[odd] = re[even] - oRe
                        im[odd] = im[even] - oIm
                        re[even] += oRe
                        im[even] += oIm
                        val nextWRe = wRe * wStepRe - wIm * wStepIm
                        val nextWIm = wRe * wStepIm + wIm * wStepRe
                        wRe = nextWRe
                        wIm = nextWIm
                    }
                    base += size
                }
                size = size shl 1
            }
        }

        private fun percentile(values: DoubleArray, fraction: Double): Double {
            if (values.isEmpty()) return 0.0
            val sorted = values.copyOf()
            sorted.sort()
            val pos = (fraction.coerceIn(0.0, 1.0) * (sorted.size - 1))
            val lo = floor(pos).toInt()
            val hi = min(sorted.size - 1, lo + 1)
            val weight = pos - lo
            return sorted[lo] * (1.0 - weight) + sorted[hi] * weight
        }

        private fun percentile(values: List<Double>, fraction: Double): Double {
            if (values.isEmpty()) return 0.0
            val arr = DoubleArray(values.size) { values[it] }
            return percentile(arr, fraction)
        }
    }
}
