package com.nicitaacom.androidgsm

import android.bluetooth.BluetoothAdapter

/**
 * outreach-tool Dialer plan-09 task 66 - the pairing confirm nobody taps. BluetoothDevice.setPairingConfirmation needs
 * BLUETOOTH_PRIVILEGED, which no normal build of AndroidGSM gets - but Android grants every permission to uid 0, so
 * BluetoothTrust runs this class as root:
 *   su -c "CLASSPATH=<base.apk> app_process /system/bin com.nicitaacom.androidgsm.RootBluetooth confirm <address>"
 * "confirm" answers the pairing request of <address> with yes, "bond" starts a pairing to <address> from the phone.
 */
object RootBluetooth {
    @JvmStatic
    fun main(args: Array<String>) {
        val action = args.getOrNull(0)
        val address = args.getOrNull(1)
        if (action == null || address == null) {
            println("usage: confirm|bond <address>")
            return
        }
        @Suppress("DEPRECATION")
        val device = BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(address)
        if (device == null) {
            println("no Bluetooth adapter")
            return
        }
        @Suppress("MissingPermission")
        val isDone = when (action) {
            "confirm" -> device.setPairingConfirmation(true)
            "bond" -> device.createBond()
            else -> false
        }
        println(if (isDone) "ok $action $address" else "failed $action $address")
    }
}
