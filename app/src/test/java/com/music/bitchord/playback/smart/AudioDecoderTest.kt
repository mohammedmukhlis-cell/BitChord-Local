package com.music.bitchord.playback.smart

import android.media.AudioFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class AudioDecoderTest {

    @Test
    fun `decodes signed 16-bit PCM`() {
        val pcm = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(Short.MIN_VALUE)
            .putShort(Short.MAX_VALUE)
            .putShort(16_384)
            .putShort((-16_384).toShort())
            .array()

        assertDecoded(
            AudioFormat.ENCODING_PCM_16BIT,
            pcm,
            mono = floatArrayOf((-1f + Short.MAX_VALUE / 32768f) / 2f, 0f),
            left = floatArrayOf(-1f, 0.5f),
            right = floatArrayOf(Short.MAX_VALUE / 32768f, -0.5f),
        )
    }

    @Test
    fun `decodes signed packed 24-bit PCM`() {
        val pcm = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putPacked24(-8_388_608)
            .putPacked24(8_388_607)
            .putPacked24(-1)
            .putPacked24(0)
            .array()

        assertDecoded(
            AudioFormat.ENCODING_PCM_24BIT_PACKED,
            pcm,
            mono = floatArrayOf(
                (-1f + 8_388_607f / 8_388_608f) / 2f,
                -1f / 16_777_216f,
            ),
            left = floatArrayOf(-1f, -1f / 8_388_608f),
            right = floatArrayOf(8_388_607f / 8_388_608f, 0f),
            delta = 1e-7f,
        )
    }

    @Test
    fun `decodes signed 32-bit PCM`() {
        val pcm = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(Int.MIN_VALUE)
            .putInt(Int.MAX_VALUE)
            .putInt(-1_073_741_824)
            .putInt(1_073_741_824)
            .array()

        assertDecoded(
            AudioFormat.ENCODING_PCM_32BIT,
            pcm,
            mono = floatArrayOf(
                (-1f + Int.MAX_VALUE / 2_147_483_648f) / 2f,
                0f,
            ),
            left = floatArrayOf(-1f, -0.5f),
            right = floatArrayOf(Int.MAX_VALUE / 2_147_483_648f, 0.5f),
        )
    }

    @Test
    fun `decodes float PCM`() {
        val pcm = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(-0.75f)
            .putFloat(0.5f)
            .putFloat(0.25f)
            .putFloat(-1.5f)
            .array()

        assertDecoded(
            AudioFormat.ENCODING_PCM_FLOAT,
            pcm,
            mono = floatArrayOf(-0.125f, -0.625f),
            left = floatArrayOf(-0.75f, 0.25f),
            right = floatArrayOf(0.5f, -1.5f),
        )
    }

    private fun assertDecoded(
        encoding: Int,
        pcm: ByteArray,
        mono: FloatArray,
        left: FloatArray,
        right: FloatArray,
        delta: Float = 1e-6f,
    ) {
        val buffer = ByteBuffer.allocate(pcm.size + 4).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x12345678)
            .put(pcm)
        val offset = Int.SIZE_BYTES
        val (stereoLeft, stereoRight) = AudioDecoder.decodeStereoPcm(
            buffer, offset, pcm.size, channels = 2, encoding = encoding,
        )

        assertArrayEquals(mono, AudioDecoder.decodeMonoPcm(buffer, offset, pcm.size, 2, encoding), delta)
        assertArrayEquals(left, stereoLeft, delta)
        assertArrayEquals(right, stereoRight, delta)
    }

    private fun ByteBuffer.putPacked24(sample: Int): ByteBuffer =
        put((sample and 0xff).toByte())
            .put((sample shr 8 and 0xff).toByte())
            .put((sample shr 16 and 0xff).toByte())
}
