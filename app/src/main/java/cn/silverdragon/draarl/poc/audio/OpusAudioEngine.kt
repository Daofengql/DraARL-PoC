package cn.silverdragon.draarl.poc.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.speech.tts.TextToSpeech
import cn.silverdragon.draarl.poc.protocol.DraarlProtocol
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

object OpusFormat {
    const val SAMPLE_RATE = 16_000
    const val CHANNELS = 1
    const val FRAME_SAMPLES = 960 // 60ms @ 16kHz
    const val MAX_DECODE_SAMPLES = 5_760
    const val FRAMES_PER_PACKET = 2 // 120ms per UDP datagram
    const val BIT_RATE = 16_000
    const val COMPLEXITY = 4 // Friendly for MT6737M quad-core 1.1GHz
    const val MAX_ENCODED_FRAME = 400
}

/**
 * Pure Java Opus encoder/decoder wrapper testable directly on JVM.
 */
class OpusFrameCodec {
    private val encoder = OpusEncoder(
        OpusFormat.SAMPLE_RATE,
        OpusFormat.CHANNELS,
        OpusApplication.OPUS_APPLICATION_VOIP
    ).apply {
        bitrate = OpusFormat.BIT_RATE
        complexity = OpusFormat.COMPLEXITY
    }

    private val decoder = OpusDecoder(OpusFormat.SAMPLE_RATE, OpusFormat.CHANNELS)

    fun encode(pcm: ShortArray): ByteArray? {
        require(pcm.size == OpusFormat.FRAME_SAMPLES) { "Expected ${OpusFormat.FRAME_SAMPLES} samples, got ${pcm.size}" }
        val buf = ByteArray(OpusFormat.MAX_ENCODED_FRAME)
        val len = encoder.encode(pcm, 0, OpusFormat.FRAME_SAMPLES, buf, 0, buf.size)
        return if (len > 0) buf.copyOf(len) else null
    }

    fun decode(frame: ByteArray): ShortArray {
        val pcm = ShortArray(OpusFormat.MAX_DECODE_SAMPLES)
        val samples = decoder.decode(frame, 0, frame.size, pcm, 0, OpusFormat.MAX_DECODE_SAMPLES, false)
        return if (samples > 0) pcm.copyOf(samples) else ShortArray(0)
    }

    fun resetDecoder() {
        decoder.resetState()
    }
}

fun computeNormalizedRms(pcm: ShortArray): Float {
    if (pcm.isEmpty()) return 0f
    var sum = 0.0
    for (s in pcm) {
        val v = s.toDouble() / 32768.0
        sum += v * v
    }
    val rms = sqrt(sum / pcm.size).toFloat()
    return (rms * 4.0f).coerceIn(0f, 1f)
}

class OpusAudioEngine(
    context: Context,
    private val onLevel: (Float) -> Unit,
    private val onRxRs: (RsReport) -> Unit = {}
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val released = AtomicBoolean(false)
    private val capturing = AtomicBoolean(false)
    private val captureGen = AtomicInteger(0)
    private val rxQueue = ArrayBlockingQueue<ByteArray>(16)
    private val playbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "draarl-poc-playback").apply { isDaemon = true }
    }
    private val codec = OpusFrameCodec()
    private val rsEstimator = VoiceRsEstimator()
    private val startupSilence = ShortArray(OpusFormat.SAMPLE_RATE * 60 / 1_000)

    @Volatile private var muted = false
    @Volatile private var volumeGain = 0.8f
    @Volatile private var speakerphoneOn = true
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var captureThread: Thread? = null
    @Volatile private var lastWriteNanos = 0L

    init {
        playbackExecutor.execute(::playbackLoop)
    }

    fun setMuted(value: Boolean) {
        muted = value
        if (value) onLevel(0f)
        runCatching { audioTrack?.setVolume(if (value) 0f else volumeGain) }
    }

    fun setVolumePercent(percent: Int) {
        volumeGain = percent.coerceIn(0, 100) / 100f
        runCatching { audioTrack?.setVolume(if (muted) 0f else volumeGain) }
    }

    fun setSpeakerphoneOn(enabled: Boolean) {
        speakerphoneOn = enabled
        runCatching {
            audioManager.mode = if (enabled) AudioManager.MODE_NORMAL else AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = enabled
        }
    }

    fun recordRxPacketArrival(timestampMs: Long) {
        if (released.get() || muted || capturing.get()) return
        rsEstimator.onPacketArrived(timestampMs)
    }

    fun finalizeRxRs(): RsReport? = rsEstimator.finalizeAndReset()

    fun resetRxRs() {
        rsEstimator.reset()
    }

    fun enqueuePlayback(mergedOpus: ByteArray) {
        if (released.get() || muted || capturing.get() || mergedOpus.isEmpty()) return
        if (!rxQueue.offer(mergedOpus)) {
            rxQueue.poll() // Drop oldest stale packet to keep latency low.
            rxQueue.offer(mergedOpus)
        }
    }

    fun clearPlayback() {
        rxQueue.clear()
        runCatching { audioTrack?.flush() }
    }

    @SuppressLint("MissingPermission")
    fun startCapture(onPacket: (ByteArray) -> Unit, onError: (String) -> Unit): Boolean {
        if (released.get()) return false
        if (!capturing.compareAndSet(false, true)) return true
        rxQueue.clear()
        val gen = captureGen.incrementAndGet()
        val recorder = createRecorder() ?: run {
            capturing.set(false)
            onError("麦克风初始化失败")
            return false
        }
        audioRecord = recorder
        captureThread = Thread({
            captureLoop(recorder, gen, onPacket, onError)
        }, "draarl-poc-capture").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun stopCapture() {
        captureGen.incrementAndGet()
        capturing.set(false)
        runCatching { audioRecord?.stop() }
        captureThread?.interrupt()
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        stopCapture()
        rxQueue.clear()
        playbackExecutor.shutdownNow()
        runCatching { audioTrack?.stop() }
        runCatching { audioTrack?.release() }
        audioTrack = null
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            OpusFormat.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = maxOf(minBuf, OpusFormat.FRAME_SAMPLES * 4)
        for (source in intArrayOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC)) {
            val rec = runCatching {
                AudioRecord(
                    source,
                    OpusFormat.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
            }.getOrNull() ?: continue
            if (rec.state == AudioRecord.STATE_INITIALIZED) return rec
            runCatching { rec.release() }
        }
        return null
    }

    private fun captureLoop(
        recorder: AudioRecord,
        gen: Int,
        onPacket: (ByteArray) -> Unit,
        onError: (String) -> Unit
    ) {
        val encoder = OpusFrameCodec()
        val frameBuf = ShortArray(OpusFormat.FRAME_SAMPLES)
        val batch = ArrayList<ByteArray>(OpusFormat.FRAMES_PER_PACKET)
        try {
            recorder.startRecording()
            while (!released.get() && capturing.get() && captureGen.get() == gen && !Thread.currentThread().isInterrupted) {
                var offset = 0
                while (offset < frameBuf.size && capturing.get() && captureGen.get() == gen) {
                    val read = recorder.read(frameBuf, offset, frameBuf.size - offset)
                    if (read <= 0) {
                        offset = -1
                        break
                    }
                    offset += read
                }
                if (offset != frameBuf.size) break
                onLevel(computeNormalizedRms(frameBuf))
                encoder.encode(frameBuf)?.let { batch.add(it) }
                if (batch.size >= OpusFormat.FRAMES_PER_PACKET) {
                    onPacket(DraarlProtocol.mergeOpusFrames(batch))
                    batch.clear()
                }
            }
        } catch (e: Exception) {
            if (!released.get() && capturing.get()) {
                onError(e.message ?: "录音失败")
            }
        } finally {
            onLevel(0f)
            if (captureGen.get() == gen) capturing.set(false)
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            if (audioRecord === recorder) audioRecord = null
            if (captureThread === Thread.currentThread()) captureThread = null
        }
    }

    private fun playbackLoop() {
        while (!released.get() && !Thread.currentThread().isInterrupted) {
            val packet = try {
                rxQueue.poll(300, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue
            if (muted || capturing.get()) continue
            val frames = DraarlProtocol.splitOpusFrames(packet)
            if (frames.isEmpty()) continue
            try {
                val track = obtainTrack()
                val now = System.nanoTime()
                if (lastWriteNanos == 0L || now - lastWriteNanos > 450_000_000L) {
                    codec.resetDecoder()
                    track.write(startupSilence, 0, startupSilence.size)
                }
                for (frame in frames) {
                    if (released.get() || muted || capturing.get()) break
                    val pcm = codec.decode(frame)
                    if (pcm.isNotEmpty()) {
                        onLevel(computeNormalizedRms(pcm))
                        rsEstimator.processFrame(pcm)?.let(onRxRs)
                        track.write(pcm, 0, pcm.size)
                        lastWriteNanos = System.nanoTime()
                    }
                }
            } catch (_: Exception) {
                // Keep playback thread alive on transient ROM audio glitches.
            }
        }
    }

    private fun obtainTrack(): AudioTrack {
        audioTrack?.let { existing ->
            if (existing.playState != AudioTrack.PLAYSTATE_PLAYING) existing.play()
            return existing
        }
        val minBuf = AudioTrack.getMinBufferSize(
            OpusFormat.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val track = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
            AudioFormat.Builder()
                .setSampleRate(OpusFormat.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build(),
            maxOf(minBuf, OpusFormat.FRAME_SAMPLES * 8),
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE
        )
        track.setVolume(if (muted) 0f else volumeGain)
        track.play()
        audioTrack = track
        return track
    }
}

class ToneHelper {
    private var generator: ToneGenerator? = runCatching {
        ToneGenerator(AudioManager.STREAM_MUSIC, 70)
    }.getOrNull()

    fun playPttDown() {
        runCatching { generator?.startTone(ToneGenerator.TONE_PROP_BEEP, 70) }
    }

    fun playPttUp() {
        runCatching { generator?.startTone(ToneGenerator.TONE_PROP_ACK, 80) }
    }

    fun playAlert() {
        runCatching { generator?.startTone(ToneGenerator.TONE_PROP_BEEP2, 120) }
    }

    fun release() {
        runCatching { generator?.release() }
        generator = null
    }
}

class VoiceAnnouncer(context: Context) {
    @Volatile private var ready = false
    private var tts: TextToSpeech? = null

    init {
        runCatching {
            tts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val engine = tts
                    if (engine != null) {
                        val zhResult = engine.setLanguage(Locale.SIMPLIFIED_CHINESE)
                        ready = zhResult >= TextToSpeech.LANG_AVAILABLE ||
                            engine.setLanguage(Locale.getDefault()) >= TextToSpeech.LANG_AVAILABLE
                    }
                }
            }
        }
    }

    fun speak(text: String) {
        if (!ready || text.isBlank()) return
        runCatching {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "draarl-poc")
        }
    }

    fun release() {
        ready = false
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
    }
}
