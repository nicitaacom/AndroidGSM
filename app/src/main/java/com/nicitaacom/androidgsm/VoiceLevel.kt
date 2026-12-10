package com.nicitaacom.androidgsm

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * The loudest 0.5 s of 16-bit mono PCM, in dBFS. CallRecorder feeds it the "your voice only" recording of a dial, so
 * the log says right after the hang-up whether the lead heard anything: a laptop mic that sent silence (EasyEffects
 * down, its easyeffects_source at 27%) stays under SILENT_DBFS the whole dial. DialQualityLog feeds it the downlink tap
 * from the answer on - the lead's side
 */
class VoiceLevel(sampleRate: Int) {
    private val windowSamples = sampleRate / 2
    private var windowSumOfSquares = 0.0
    private var windowSampleCount = 0
    private var loudestMeanSquare = 0.0

    // bytes = little-endian 16-bit samples, the first n of them count
    fun add(bytes: ByteArray, n: Int) {
        var i = 0
        while (i + 1 < n) {
            // the low byte unsigned, the high byte keeps its sign
            val sample = (bytes[i].toInt() and 0xFF) or (bytes[i + 1].toInt() shl 8)
            windowSumOfSquares += sample.toDouble() * sample
            i += 2
            if (++windowSampleCount < windowSamples) continue
            loudestMeanSquare = maxOf(loudestMeanSquare, windowSumOfSquares / windowSampleCount)
            windowSumOfSquares = 0.0
            windowSampleCount = 0
        }
    }

    val loudestDbfs: Double
        get() {
            val rms = sqrt(loudestMeanSquare)
            if (rms <= 0.0) return FLOOR_DBFS
            return maxOf(FLOOR_DBFS, 20 * log10(rms / FULL_SCALE))
        }

    val isSilent: Boolean
        get() = loudestDbfs < SILENT_DBFS

    private companion object {
        const val FULL_SCALE = 32768.0
        // pure digital silence (all samples 0) - 16-bit PCM holds nothing quieter
        const val FLOOR_DBFS = -96.0
        // a voice in a phone line peaks around -35..-10 dBFS in its loudest 0.5 s - under this nobody spoke into it
        const val SILENT_DBFS = -50.0
    }
}
