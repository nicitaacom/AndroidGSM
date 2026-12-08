package com.nicitaacom.androidgsm

import android.content.Context
import android.os.SystemClock
import java.io.File

/**
 * outreach-tool Dialer plan-09 task 66 - the laptop's pairing survives a reboot. Android 10's Bluetooth deletes a
 * pairing when a link key check fails, and right after a boot it fails when the laptop reconnects in the same second the
 * phone's Bluetooth turns on, before the phone has its keys (08.12.2026 12:55:24 + 13:18:58: the laptop "Permission
 * denied", the phone BOND_STATE_CHANGED 1 s later; the 13:15 boot with no laptop try in that second kept it).
 * - keep: after a pairing, its section of Android's list (the link key with it) goes into AndroidGSM's own file, as root
 * - restore: the device of the last call link no longer paired -> Bluetooth off, the section back, Bluetooth on
 *   (BluetoothTrust's look, RESTORE_EVERY_MS at the most - the laptop stops its own tries ~2 min after the phone left)
 * - drop: a pairing removed on purpose
 */
class BluetoothBondBackup(private val context: Context, private val log: GsmLogger) {
    @Volatile private var lastRestoreAtMs = 0L

    // Android's Bluetooth sets a new pairing down in its list ~3 s after the bond - the caller waits BOND_SETTLE_MS
    fun keep(address: String) {
        val section = RootUtils.selectBluetoothBondSection(address) ?: return
        sectionFile(address).writeText(section + "\n")
    }

    fun drop(address: String) {
        sectionFile(address).delete()
    }

    fun hasCopy(address: String): Boolean = sectionFile(address).exists()

    // true = the section is back, Bluetooth restarts (~5 s) - the next look opens the call link
    fun restore(address: String): Boolean {
        val file = sectionFile(address)
        if (!file.exists()) return false
        val nowMs = SystemClock.elapsedRealtime()
        if (lastRestoreAtMs != 0L && nowMs - lastRestoreAtMs < RESTORE_EVERY_MS) return false
        lastRestoreAtMs = nowMs
        val isRestored = RootUtils.insertBluetoothBondSection(address, file.absolutePath)
        log(
            if (isRestored) "🔵 Bluetooth: the pairing with $address was gone after a reboot - put back from the phone's own copy"
            else "⚠️ Bluetooth: the pairing with $address is gone and did not come back - no root answer",
        )
        return isRestored
    }

    private fun sectionFile(address: String) = File(context.filesDir, "bluetooth_bond_${address.replace(":", "")}.conf")

    companion object {
        const val BOND_SETTLE_MS = 5_000L
        private const val RESTORE_EVERY_MS = 2 * 60_000L
    }
}
