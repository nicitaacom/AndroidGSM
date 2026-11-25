package com.nicitaacom.androidgsm

import android.content.Context
import androidx.core.content.edit
import kotlin.math.roundToInt

/**
 * A dial that rings in the headset paired to the phone: the headset plays the network's own "tyyy". Some dials bring none -
 * he heard nothing at all until the hang-up (outreach-tool 25.11.2026, +493060054517). This listens to the line through the
 * downlink tap (tinycap, the recorder's own) and plays a generated "tyyy" once the network stayed silent.
 *
 * The tap has to prove itself first: "no sound on the tap" counts as a silent network only after the tap heard a ringing
 * at this "ringing while music plays" share once (tapProvenKey) - a share that turns the tap quiet too would add a 2nd
 * "tyyy" to every dial. The share sets the tone's volume as well, 0% = no tone.
 * Every dial leaves 1 line in the website's Logs box: when the network's sound came, how often the own "tyyy" played.
 */
class RingingWatch(
    private val context: Context,
    private val audioWsHandlerRef: AudioWsHandlerRef,
    private val log: GsmLogger,
    private val sendLine: (line: String) -> Unit,
    // the dial is out and nobody answered yet
    private val isRingingOut: () -> Boolean,
    private val isHeadsetCarryingCall: () -> Boolean,
) {
    @Volatile private var watchThread: Thread? = null

    // the downlink tap runs - called once per dial, after startAudioCapture
    @Synchronized
    fun start() {
        if (watchThread?.isAlive == true || !isRingingOut()) return
        val handler = audioWsHandlerRef.handler ?: return
        watchThread = Thread {
            runCatching { watch(handler) }.onFailure { log("🔈 ringing watch error: ${it.message}") }
        }.also { it.start() }
    }

    private fun watch(handler: AudioWebSocketHandler) {
        val startedAtMs = System.currentTimeMillis()
        handler.resetDownlinkSound()
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var firstSoundAtMs = 0L
        var ownToneCount = 0
        var nextToneAtMs = 0L
        var isHeadset = isHeadsetCarryingCall()
        // a 2nd dial in the same moment takes a handler of its own - this watch ends with its own dial
        while (isRingingOut() && audioWsHandlerRef.handler === handler) {
            val now = System.currentTimeMillis()
            val volume = AudioWebSocketHandler.ringingGain
            isHeadset = isHeadsetCarryingCall()
            val lastSoundAtMs = handler.lastDownlinkSoundAtMs
            if (lastSoundAtMs > 0L && firstSoundAtMs == 0L) {
                firstSoundAtMs = lastSoundAtMs
                prefs.edit { putBoolean(tapProvenKey(volume), true) }
            }
            val silentSinceMs = if (firstSoundAtMs == 0L) startedAtMs + SETUP_MS else lastSoundAtMs
            val isSilent = now - silentSinceMs >= SILENCE_MS
            // a tap that brings no chunks proves nothing about the line
            val isTapAlive = now - handler.lastDownlinkChunkAtMs < TAP_ALIVE_MS
            val canPlay = isHeadset && isTapAlive && volume > 0f && prefs.getBoolean(tapProvenKey(volume), false)
            if (isSilent && canPlay && now >= nextToneAtMs) {
                ownToneCount++
                nextToneAtMs = now + RingbackTone.TONE_MS + RingbackTone.GAP_MS
                RingbackTone.playOnce(volume) { !isRingingOut() || handler.lastDownlinkSoundAtMs > now }
            } else Thread.sleep(POLL_MS)
        }
        val rangSec = (System.currentTimeMillis() - startedAtMs) / 1000
        val networkSound = if (firstSoundAtMs == 0L) "none" else "from ${(firstSoundAtMs - startedAtMs) / 1000} s on"
        val line = "🔈 DIAL rang $rangSec s · network sound $networkSound, loudest ${handler.maxDownlinkPeak}/32767" +
            " · own \"tyyy\" played $ownToneCount times" +
            " · ringing share ${(AudioWebSocketHandler.ringingGain * 100).roundToInt()}%" +
            " · ${if (isHeadset) "headset" else "website"}"
        log(line)
        sendLine(line)
    }

    private fun tapProvenKey(volume: Float) = "isTapProven_${(volume * 100).roundToInt()}"

    private companion object {
        const val PREFS_NAME = "androidgsm_ringing"
        // the network connects the dial first (2G: a few seconds) - silence there is no missing ringing
        const val SETUP_MS = 4_000L
        // a German ringing is 1 s on, 4 s off - 6 s with no sound is no gap of it
        const val SILENCE_MS = 6_000L
        const val TAP_ALIVE_MS = 1_000L
        const val POLL_MS = 200L
    }
}
