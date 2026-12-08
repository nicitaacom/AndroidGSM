package com.nicitaacom.androidgsm

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter

/**
 * outreach-tool Dialer plan-09 task 66 - the phone keeps the laptop's call link up by itself, nobody at the phone:
 * - Bluetooth on: at the service start and at every look below
 * - every paired device connects its call link + music with no confirm (RootUtils.trustBluetoothDevice) - at the
 *   service start, and a new pairing at its bond
 * - every LOOK_EVERY_MS with no call link up: the phone opens it to each paired computer (the laptop) itself
 */
class BluetoothTrust(private val context: Context, private val log: GsmLogger) {
    @Volatile private var headsetProxy: BluetoothHeadset? = null
    @Volatile private var isRunning = false
    private var lookThread: Thread? = null

    private val bondReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(receiverContext: Context, intent: Intent) {
            val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
            if (bondState != BluetoothDevice.BOND_BONDED) return
            val device: BluetoothDevice = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE) ?: return
            // su blocks up to 3 s - its own thread
            Thread { trust(device) }.start()
        }
    }

    private val headsetListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            headsetProxy = proxy as? BluetoothHeadset
        }

        override fun onServiceDisconnected(profile: Int) {
            headsetProxy = null
        }
    }

    @Suppress("DEPRECATION")
    fun start() {
        if (isRunning) return
        isRunning = true
        context.registerReceiver(bondReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        lookThread = Thread {
            turnBluetoothOn()
            selectPairedDevices().forEach { trust(it) }
            BluetoothAdapter.getDefaultAdapter()?.getProfileProxy(context, headsetListener, BluetoothProfile.HEADSET)
            while (isRunning) {
                runCatching { Thread.sleep(LOOK_EVERY_MS) }
                if (!isRunning) break
                turnBluetoothOn()
                connectLaptopCallLink()
            }
        }.apply { isDaemon = true; start() }
    }

    @Suppress("DEPRECATION")
    fun stop() {
        isRunning = false
        lookThread?.interrupt()
        runCatching { context.unregisterReceiver(bondReceiver) }
        headsetProxy?.let { proxy -> BluetoothAdapter.getDefaultAdapter()?.closeProfileProxy(BluetoothProfile.HEADSET, proxy) }
        headsetProxy = null
    }

    // BluetoothAdapter.enable needs BLUETOOTH_ADMIN and asks nobody up to Android 12 - this phone runs Android 10
    @Suppress("DEPRECATION", "MissingPermission")
    private fun turnBluetoothOn() {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        if (adapter.isEnabled) return
        val isTurningOn = runCatching { adapter.enable() }.getOrDefault(false)
        log(if (isTurningOn) "🔵 Bluetooth was off - turned on" else "⚠️ Bluetooth is off and did not turn on")
    }

    // no call link up -> the phone opens it to every paired computer: BluetoothHeadset.connect is hidden on Android 10,
    // RootUtils.trustGateway opens the hidden API to AndroidGSM
    @Suppress("MissingPermission")
    private fun connectLaptopCallLink() {
        val proxy = headsetProxy ?: return
        if (runCatching { proxy.connectedDevices.isNotEmpty() }.getOrDefault(true)) return
        val computers = selectPairedDevices().filter { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.COMPUTER }
        for (computer in computers) {
            val isAsked = runCatching {
                BluetoothHeadset::class.java.getMethod("connect", BluetoothDevice::class.java).invoke(proxy, computer) as Boolean
            }.getOrDefault(false)
            val name = runCatching { computer.name }.getOrNull() ?: computer.address
            log(if (isAsked) "🔵 Bluetooth: call link to $name asked for" else "⚠️ Bluetooth: call link to $name not asked - hidden API closed")
        }
    }

    @Suppress("DEPRECATION", "MissingPermission")
    private fun selectPairedDevices(): Set<BluetoothDevice> =
        try {
            BluetoothAdapter.getDefaultAdapter()?.bondedDevices.orEmpty()
        } catch (error: SecurityException) {
            log("⚠️ Bluetooth trust: no Bluetooth permission for the paired devices - ${error.message}")
            emptySet()
        }

    @Suppress("MissingPermission")
    private fun trust(device: BluetoothDevice) {
        val name = runCatching { device.name }.getOrNull() ?: device.address
        val isTrusted = runCatching { RootUtils.trustBluetoothDevice(device.address) }.getOrDefault(false)
        log(if (isTrusted) "🔵 Bluetooth: $name connects calls + music with no confirm" else "⚠️ Bluetooth: $name not trusted - no root answer")
    }

    private companion object {
        // 1 look a minute: a dropped call link is back within a minute, the radio stays asleep in between
        const val LOOK_EVERY_MS = 60_000L
    }
}
