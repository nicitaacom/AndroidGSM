package com.nicitaacom.androidgsm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class VoiceLevelTest {
    private val sampleRate = 16000

    // amplitude 0..1 of full scale, little-endian 16-bit like tinycap's PCM
    private fun sinePcm(amplitude: Double, seconds: Double): ByteArray {
        val samples = (sampleRate * seconds).toInt()
        val bytes = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val sample = (amplitude * 32767 * sin(2 * PI * 440 * i / sampleRate)).roundToInt()
            bytes[2 * i] = (sample and 0xFF).toByte()
            bytes[2 * i + 1] = (sample shr 8).toByte()
        }
        return bytes
    }

    @Test
    fun `digital silence is the floor and silent`() {
        val level = VoiceLevel(sampleRate)
        level.add(ByteArray(sampleRate * 2), sampleRate * 2)
        assertEquals(-96.0, level.loudestDbfs, 0.01)
        assertTrue(level.isSilent)
    }

    @Test
    fun `a full scale sine is -3 dBFS`() {
        val level = VoiceLevel(sampleRate)
        val pcm = sinePcm(1.0, 1.0)
        level.add(pcm, pcm.size)
        assertEquals(-3.0, level.loudestDbfs, 0.1)
        assertFalse(level.isSilent)
    }

    @Test
    fun `a voice 34 dB down is silent`() {
        // a -20 dBFS voice through easyeffects_source at 27% (-33.69 dB) reaches the phone at about -57 dBFS
        val level = VoiceLevel(sampleRate)
        val pcm = sinePcm(0.0014, 1.0)
        level.add(pcm, pcm.size)
        assertTrue(level.isSilent)
    }

    @Test
    fun `the loudest half second wins over a quiet rest`() {
        val level = VoiceLevel(sampleRate)
        val quiet = sinePcm(0.001, 2.0)
        val loud = sinePcm(0.1, 0.5)
        level.add(quiet, quiet.size)
        level.add(loud, loud.size)
        assertEquals(-23.0, level.loudestDbfs, 0.2)
    }

    @Test
    fun `negative samples keep their sign`() {
        // 2 bytes of -1 (0xFFFF) = 1 step under 0, never 65535
        val level = VoiceLevel(sampleRate)
        val bytes = ByteArray(sampleRate) { 0xFF.toByte() }
        level.add(bytes, bytes.size)
        assertTrue(level.loudestDbfs < -90.0)
    }
}
