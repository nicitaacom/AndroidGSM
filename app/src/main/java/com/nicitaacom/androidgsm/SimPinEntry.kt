package com.nicitaacom.androidgsm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.telephony.TelephonyManager

/**
 * outreach-tool Dialer plan-09 task 67 - the phone types its own SIM PIN after a reboot, nobody at the phone. The PIN
 * comes with the QR from /dialer's gear menu (ConfigStore SIM_PINS, by the SIM's id: its ICCID on Android 10, its
 * subscription id on 11+). At the service start + every SIM that locks: 1 try as root (RootSim), only with
 * MIN_TRIES_LEFT or more tries left - the last try stays for a person. A PIN the SIM refused is never sent again, a new
 * QR with another PIN is.
 */
class SimPinEntry(private val context: Context, private val log: GsmLogger) {
    // any SIM change only wakes the check up - each slot's own state decides. Android keeps 1 sticky copy of this
    // broadcast for all slots: after a boot it held slot 2's "ABSENT", slot 1's "LOCKED" never reached the receiver
    private val simStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context, intent: Intent) {
            // su + the java runner take ~1-2 s per call - its own thread
            Thread { enterWaitingPins() }.start()
        }
    }

    // the check at the service start covers a SIM locked since the boot, the receiver every SIM that locks later
    fun start() {
        context.registerReceiver(simStateReceiver, IntentFilter(ACTION_SIM_STATE_CHANGED))
        Thread { enterWaitingPins() }.start()
    }

    fun stop() {
        runCatching { context.unregisterReceiver(simStateReceiver) }
    }

    // a PIN that just came from /dialer (SET_SIM_PINS, plan-09 task 76) - a SIM that waits for it now gets it now, not
    // at the next reboot
    fun enterNow() {
        Thread { enterWaitingPins() }.start()
    }

    @Synchronized
    private fun enterWaitingPins() {
        val telephonyManager = context.getSystemService(TelephonyManager::class.java) ?: return
        @Suppress("DEPRECATION")
        val lockedSlots = (0 until telephonyManager.phoneCount)
            .filter { slotIndex -> telephonyManager.getSimState(slotIndex) == TelephonyManager.SIM_STATE_PIN_REQUIRED }
        // no su for a SIM change with no locked SIM - the common case
        if (lockedSlots.isEmpty()) return
        val pins = ConfigStore.selectSimPins(context)
        val apkPath = context.applicationInfo.sourceDir
        for (sim in RootUtils.selectInsertedSims().filter { it.slotIndex in lockedSlots }) {
            val simName = "SIM ${sim.slotIndex + 1}"
            val pin = pins[sim.iccid] ?: pins[sim.subscriptionId.toString()]
            if (pin == null) {
                log("🔐 $simName waits for its PIN - none kept: ⚙ -> SIM PIN -> scan the QR")
                continue
            }
            if (ConfigStore.isWrongSimPin(context, sim.iccid, pin)) {
                log("🔐 $simName: its kept PIN was wrong - not sent again, a QR with the right PIN is")
                continue
            }
            val triesLeft = RootUtils.runRootSim(apkPath, "attempts", sim.subscriptionId)?.second
            if (triesLeft == null || triesLeft < MIN_TRIES_LEFT) {
                log("⚠️ $simName: ${triesLeft ?: "?"} PIN tries left - not tried, the last try stays for a person")
                continue
            }
            RootUtils.runRootSim(apkPath, "unlock", sim.subscriptionId, pin)
            if (isStillLocked(telephonyManager, sim.slotIndex)) {
                ConfigStore.insertWrongSimPin(context, sim.iccid, pin)
                log("⚠️ $simName: the kept PIN is wrong - ${triesLeft - 1} tries left, not sent again")
            } else {
                log("🔓 $simName: PIN entered by the phone itself")
            }
        }
    }

    // the SIM's own state is the answer - RootSim's answer code is 0 for an empty PIN too
    private fun isStillLocked(telephonyManager: TelephonyManager, slotIndex: Int): Boolean {
        repeat(UNLOCK_LOOKS) {
            Thread.sleep(UNLOCK_LOOK_EVERY_MS)
            if (telephonyManager.getSimState(slotIndex) != TelephonyManager.SIM_STATE_PIN_REQUIRED) return false
        }
        return true
    }

    private companion object {
        // TelephonyIntents.ACTION_SIM_STATE_CHANGED - hidden, the same string Android 10 sends
        const val ACTION_SIM_STATE_CHANGED = "android.intent.action.SIM_STATE_CHANGED"
        const val MIN_TRIES_LEFT = 2
        // 08.12.2026 13:04 the SIM read "LOADED" ~4 s after the PIN - 10 s at the most
        const val UNLOCK_LOOKS = 10
        const val UNLOCK_LOOK_EVERY_MS = 1_000L
    }
}
