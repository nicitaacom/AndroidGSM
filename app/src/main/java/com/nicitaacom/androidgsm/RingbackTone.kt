package com.nicitaacom.androidgsm

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.sin

/**
 * The generated "tyyy" of a dial: 1 s of tone, GAP_MS of silence, again. AudioWebSocketHandler streams it to the
 * website when the laptop is the call's output; RingingWatch plays it in the headset when the network sends none.
 */
object RingbackTone {
    const val SAMPLE_RATE = 16000
    // European ringback (ITU-T 425 Hz) lowered ~3 semitones
    const val FREQ_HZ = 320.0
    const val TONE_MS = 1000
    const val GAP_MS = 4000
    private const val AMPLITUDE = 0.20
    private const val EDGE_MS = 5
    // the website's chunk - the tone is a whole number of them
    const val CHUNK_SAMPLES = 320

    fun build(): ShortArray {
        val toneSamples = (TONE_MS * SAMPLE_RATE / 1000 / CHUNK_SAMPLES) * CHUNK_SAMPLES
        val amplitude = Short.MAX_VALUE * AMPLITUDE
        val edge = (EDGE_MS * SAMPLE_RATE / 1000).coerceAtLeast(1)
        val step = 2.0 * PI * FREQ_HZ / SAMPLE_RATE
        return ShortArray(toneSamples) { i ->
            val envelope = when {
                i < edge -> i.toDouble() / edge
                i > toneSamples - edge -> (toneSamples - i).toDouble() / edge
                else -> 1.0
            }
            (sin(step * i) * envelope * amplitude).toInt().toShort()
        }
    }

    // 1 tone on the phone's own output - the call's route during a call, like MusicPlayer's song (the same usage: MEDIA is
    // muted for the whole call). Blocks for the tone's length; shouldStop ends it early
    fun playOnce(volume: Float, shouldStop: () -> Boolean) {
        val tone = build()
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(tone.size * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            track.write(tone, 0, tone.size)
            track.setVolume(volume)
            track.play()
            val endsAtMs = System.currentTimeMillis() + TONE_MS
            while (System.currentTimeMillis() < endsAtMs && !shouldStop()) Thread.sleep(50)
            track.stop()
        } finally {
            track.release()
        }
    }
}
