package cn.silverdragon.draarl.poc.audio

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpusCodecTest {
    @Test
    fun opus16kFrameEncodeDecodeRoundTripSucceeds() {
        val codec = OpusFrameCodec()
        val pcm = ShortArray(OpusFormat.FRAME_SAMPLES) { i ->
            (sin(2.0 * PI * 440.0 * i / OpusFormat.SAMPLE_RATE) * 12_000.0).toInt().toShort()
        }
        val encoded = codec.encode(pcm)
        assertNotNull(encoded)
        assertTrue(encoded!!.size in 10..OpusFormat.MAX_ENCODED_FRAME)

        val decoded = codec.decode(encoded)
        assertEquals(OpusFormat.FRAME_SAMPLES, decoded.size)
        assertTrue(computeNormalizedRms(decoded) > 0.1f)
    }
}
