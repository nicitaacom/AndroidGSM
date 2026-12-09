package com.nicitaacom.androidgsm

import android.telecom.CallAudioState
import java.util.concurrent.atomic.AtomicBoolean

/**
 * outreach-tool Dialer plan-09 task 81 - a call link (the Bluetooth sound link to the laptop) left open with no dial.
 * The laptop hangs a dial up while Telecom still opens the link: Telecom puts the link up after the call is gone and
 * keeps it, the laptop sends its mic into it ("sco-sink: mSBC/LC3 buffer overrun" in its journal), the next dial on it
 * is silent both ways (Telecom: "HFP audio already on. Skipping connecting."). CallController calls this class at 4
 * moments of a call, and a link that looks left over gets BluetoothTrust.reconnectCallLink (drop + open again):
 *
 *   onCallEnded      STUCK_LINK_CHECK_AFTER_MS later: the link's sound up, no call, no song on the link
 *   onDialStarting   the same check at the laptop's next dial - unless the last call ended under LINK_CLOSES_WITHIN_MS
 *                    ago, its link still closing
 *   onRouteChanged   a laptop dial rings on the earpiece while a Bluetooth headset is connected - once per dial. Every
 *                    dial with the headset connected rings on it from its 1st moment
 *   onRingAnswered   a ring answered from the laptop gets no earpiece check - its route comes with the answer
 */
class CallLinkRepair(
    private val log: GsmLogger,
    // CallController.isCallActive
    private val isCallActive: () -> Boolean,
    // MusicCallLink holds the link for a song - on purpose, never left over
    private val isSongOnLink: () -> Boolean,
    // BluetoothTrust.isCallLinkSoundOn
    private val isCallLinkSoundOn: () -> Boolean,
    // BluetoothTrust.reconnectCallLink(why) - blocks up to ~12 s
    private val reconnectCallLink: (String) -> Boolean,
) {
    // the earpiece check of this dial already ran (or this call is a ring answered from the laptop)
    private val isEarpieceCheckDone = AtomicBoolean(false)
    @Volatile private var lastCallEndedAtMs = 0L

    fun onCallEnded() {
        lastCallEndedAtMs = System.currentTimeMillis()
        Thread {
            runCatching { Thread.sleep(STUCK_LINK_CHECK_AFTER_MS) }
            if (!isCallActive() && isLinkLeftOver()) reconnectInBackground("its sound stayed up with no dial")
        }.start()
    }

    fun onDialStarting() {
        isEarpieceCheckDone.set(false)
        val isOldLinkClosing = System.currentTimeMillis() - lastCallEndedAtMs < LINK_CLOSES_WITHIN_MS
        if (!isOldLinkClosing && isLinkLeftOver()) reconnectInBackground("its sound was up before the dial")
    }

    fun onRingAnswered() {
        isEarpieceCheckDone.set(true)
    }

    // isDialRinging: a laptop dial nobody answered yet
    fun onRouteChanged(isDialRinging: Boolean) {
        if (!isDialRinging || !isOnEarpieceWithBluetooth()) return
        if (isEarpieceCheckDone.compareAndSet(false, true)) reconnectInBackground("the dial rang on the earpiece")
    }

    private fun isLinkLeftOver(): Boolean =
        GsmInCallService.currentCall == null && !isSongOnLink() && isCallLinkSoundOn()

    private fun isOnEarpieceWithBluetooth(): Boolean {
        val state = GsmInCallService.currentAudioState ?: return false
        return state.route == CallAudioState.ROUTE_EARPIECE && (state.supportedRouteMask and CallAudioState.ROUTE_BLUETOOTH) != 0
    }

    // its own thread - a dial on by then goes onto the fresh link before the answer, so the lead's first words reach the
    // laptop. With no dial on, a link whose sound comes up again by itself is logged: Telecom opened it again, the next
    // dial's checks reconnect it
    private fun reconnectInBackground(why: String) {
        Thread {
            if (!reconnectCallLink(why)) return@Thread
            runCatching { Thread.sleep(ROUTE_AFTER_RECONNECT_MS) }
            when {
                isCallActive() -> GsmInCallService.routeCallToBluetooth()
                isLinkLeftOver() -> log("⚠️ Bluetooth: the call link's sound is up again with no dial")
            }
        }.start()
    }

    private companion object {
        // a call link closes ~0.6 s after its call (Telecom "HFP connection lost")
        const val LINK_CLOSES_WITHIN_MS = 1_500L
        const val STUCK_LINK_CHECK_AFTER_MS = 3_000L
        // Telecom lists the link's route ~1 s after the link is up again
        const val ROUTE_AFTER_RECONNECT_MS = 1_000L
    }
}
