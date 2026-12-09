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
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * outreach-tool Dialer plan-09 task 66 - the phone keeps the laptop's call link up by itself, nobody at the phone:
 * - Bluetooth on: at the service start and at every look below
 * - every paired device connects its call link + music with no confirm (RootUtils.trustBluetoothDevice) - at the
 *   service start, and a new pairing at its bond
 * - a new pairing gets its yes from the phone itself, as root (RootBluetooth "confirm") - no pair dialog, no code
 * - FIRST_LOOK_AFTER_MS after the start, then every LOOK_EVERY_MS with no call link up: the phone opens it to the
 *   device of its last call link - none yet = to each paired computer (the laptop)
 * - that device's pairing gone after a reboot -> put back from the phone's own copy (BluetoothBondBackup)
 * - a call link left open with no dial, or a dial that rings on the earpiece with the laptop connected -> CallLinkRepair
 *   asks reconnectCallLink: the link drops + opens again (plan-09 task 81)
 */
class BluetoothTrust(private val context: Context, private val log: GsmLogger) {
    @Volatile private var headsetProxy: BluetoothHeadset? = null
    @Volatile private var isRunning = false
    // reconnectCallLink runs once at a time - a 2nd ask meanwhile (teardownCall runs twice for 1 call) changes nothing
    private val isReconnecting = AtomicBoolean(false)
    private var lookThread: Thread? = null
    private val bondBackup = BluetoothBondBackup(context, log)
    // the last pairing request per device - a device that pairs fresh holds a new key, its old copy never goes back
    private val pairingRequestAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // the pair dialog's yes, given as root - the dialog (Settings' receiver, priority 0) never opens. A root answer
    // that failed lets the broadcast go on, so the dialog opens for a person next to the phone
    private val pairingReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(receiverContext: Context, intent: Intent) {
            val device: BluetoothDevice = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE) ?: return
            pairingRequestAtMs[device.address] = SystemClock.elapsedRealtime()
            val variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, BluetoothDevice.ERROR)
            val pendingResult = goAsync()
            // su + app_process take ~1-2 s - its own thread, the broadcast waits for pendingResult.finish
            Thread {
                val failedWhy = RootUtils.runRootBluetooth(context.applicationInfo.sourceDir, "confirm", device.address)
                if (failedWhy.isEmpty()) pendingResult.abortBroadcast()
                pendingResult.finish()
                val name = nameOf(device)
                log(
                    if (failedWhy.isEmpty()) "🔵 Bluetooth: pairing with $name confirmed by the phone itself, no code"
                    else "⚠️ Bluetooth: pairing with $name not confirmed (variant $variant) - $failedWhy",
                )
            }.start()
        }
    }

    // the device of every call link that comes up - the one the phone opens its call link to after a reboot
    private val callLinkReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(receiverContext: Context, intent: Intent) {
            if (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED) != BluetoothProfile.STATE_CONNECTED) return
            val device: BluetoothDevice = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE) ?: return
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_LAST_CALL_LINK_ADDRESS, device.address).apply()
        }
    }

    private val bondReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(receiverContext: Context, intent: Intent) {
            val device: BluetoothDevice = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE) ?: return
            when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                // su blocks up to 3 s - its own thread
                BluetoothDevice.BOND_BONDED -> Thread {
                    trust(device)
                    runCatching { Thread.sleep(BluetoothBondBackup.BOND_SETTLE_MS) }
                    bondBackup.keep(device.address)
                }.start()
                // a pairing removed on purpose (BondStateMachine: removeBond -> reason 9) drops its copy. A pairing the
                // stack deleted after a failed key check sends reason 0 - its copy stays for the restore
                BluetoothDevice.BOND_NONE ->
                    if (intent.getIntExtra(EXTRA_UNBOND_REASON, -1) == UNBOND_REASON_REMOVED) bondBackup.drop(device.address)
            }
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
        context.registerReceiver(pairingReceiver, IntentFilter(BluetoothDevice.ACTION_PAIRING_REQUEST).apply { priority = IntentFilter.SYSTEM_HIGH_PRIORITY - 1 })
        context.registerReceiver(callLinkReceiver, IntentFilter(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED))
        lookThread = Thread {
            turnBluetoothOn()
            val pairedDevices = selectPairedDevices()
            pairedDevices.forEach { trust(it) }
            // the copy follows the current key - a pairing made before AndroidGSM kept copies gets its 1st one here
            selectLastCallLinkAddress()?.let { address -> if (pairedDevices.any { it.address == address }) bondBackup.keep(address) }
            BluetoothAdapter.getDefaultAdapter()?.getProfileProxy(context, headsetListener, BluetoothProfile.HEADSET)
            var waitMs = FIRST_LOOK_AFTER_MS
            while (isRunning) {
                runCatching { Thread.sleep(waitMs) }
                waitMs = LOOK_EVERY_MS
                if (!isRunning) break
                turnBluetoothOn()
                restoreLastPairing()
                connectLaptopCallLink()
            }
        }.apply { isDaemon = true; start() }
    }

    @Suppress("DEPRECATION")
    fun stop() {
        isRunning = false
        lookThread?.interrupt()
        runCatching { context.unregisterReceiver(bondReceiver) }
        runCatching { context.unregisterReceiver(pairingReceiver) }
        runCatching { context.unregisterReceiver(callLinkReceiver) }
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

    private fun selectLastCallLinkAddress(): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_LAST_CALL_LINK_ADDRESS, null)

    // the device of the last call link no longer paired (deleted by Android's Bluetooth after a reboot) -> its copy back
    @Suppress("MissingPermission")
    private fun restoreLastPairing() {
        val lastAddress = selectLastCallLinkAddress() ?: return
        if (selectPairedDevices().any { it.address == lastAddress }) return
        // the restore turns Bluetooth off for ~5 s - never under a call (a headset may carry it)
        if (GsmInCallService.currentCall != null) return
        // the laptop pairs again right now: its new key wins, the copy holds the key that just failed. 08.12.2026
        // 17:41:26 BOND_BONDING -> 17:41:28 the copy went back + Bluetooth off, 1 s before the new pairing was done
        val isPairingAgain = runCatching { BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(lastAddress)?.bondState }
            .getOrNull() == BluetoothDevice.BOND_BONDING
        val pairedAgainAtMs = pairingRequestAtMs[lastAddress]
        if (isPairingAgain || (pairedAgainAtMs != null && SystemClock.elapsedRealtime() - pairedAgainAtMs < FRESH_PAIRING_MS)) {
            log("🔵 Bluetooth: $lastAddress pairs again - its new key stays, the old copy stays out")
            return
        }
        bondBackup.restore(lastAddress)
    }

    // no call link up -> the phone opens it to the device of its last call link, still paired - none = to every paired
    // computer. A reconnect on its way opens the link itself
    @Suppress("MissingPermission")
    private fun connectLaptopCallLink() {
        val proxy = headsetProxy ?: return
        if (isReconnecting.get()) return
        if (runCatching { proxy.connectedDevices.isNotEmpty() }.getOrDefault(true)) return
        val pairedDevices = selectPairedDevices()
        val lastAddress = selectLastCallLinkAddress()
        val lastDevice = pairedDevices.firstOrNull { it.address == lastAddress }
        val callLinkDevices = lastDevice?.let { listOf(it) }
            ?: pairedDevices.filter { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.COMPUTER }
        for (device in callLinkDevices) {
            val isAsked = invokeHeadset(proxy, HEADSET_CONNECT, device)
            val name = nameOf(device)
            log(if (isAsked) "🔵 Bluetooth: call link to $name asked for" else "⚠️ Bluetooth: call link to $name not asked - hidden API closed")
        }
    }

    // The call link's sound (SCO) is up to a connected device - a dial carries it, or nothing should
    val isCallLinkSoundOn: Boolean
        @Suppress("MissingPermission")
        get() {
            val proxy = headsetProxy ?: return false
            return runCatching { proxy.connectedDevices.any { proxy.isAudioConnected(it) } }.getOrDefault(false)
        }

    // The phone drops its call link to every connected device and opens it again: Telecom's route and the laptop's
    // PipeWire then hold nothing of a link that stayed open with no dial - a dial on it is silent both ways.
    // Blocks up to ~12 s per device - a background thread only. true = every device's call link is up again
    @Suppress("MissingPermission")
    fun reconnectCallLink(why: String): Boolean {
        val proxy = headsetProxy ?: return false
        if (!isReconnecting.compareAndSet(false, true)) return false
        try {
            val devices = runCatching { proxy.connectedDevices }.getOrDefault(emptyList())
            val isUpByDevice = devices.map { device -> reopenCallLink(proxy, device, why) }
            return isUpByDevice.isNotEmpty() && isUpByDevice.all { it }
        } finally {
            isReconnecting.set(false)
        }
    }

    // One device's call link: dropped, then opened again - CONNECT_ATTEMPTS asks, the laptop may knock on its own in the
    // same second and both asks fail. true = up again
    private fun reopenCallLink(proxy: BluetoothHeadset, device: BluetoothDevice, why: String): Boolean {
        val isDropped = invokeHeadset(proxy, HEADSET_DISCONNECT, device) &&
            waitForLinkState(proxy, device, BluetoothProfile.STATE_DISCONNECTED)
        // a link never dropped is still the old one - connect on it changes nothing and "opened again" would be wrong
        if (!isDropped) {
            log("⚠️ Bluetooth: call link to ${nameOf(device)} not dropped ($why)")
            return false
        }
        val isUp = (1..CONNECT_ATTEMPTS).any {
            invokeHeadset(proxy, HEADSET_CONNECT, device) && waitForLinkState(proxy, device, BluetoothProfile.STATE_CONNECTED)
        }
        log(
            if (isUp) "🔵 Bluetooth: call link to ${nameOf(device)} opened again - $why"
            else "⚠️ Bluetooth: call link to ${nameOf(device)} dropped, not up again yet - the 60 s look opens it ($why)",
        )
        return isUp
    }

    // BluetoothHeadset.connect / disconnect are hidden on Android 10 - RootUtils.trustGateway opens the hidden API to
    // AndroidGSM. true = Android took the ask
    private fun invokeHeadset(proxy: BluetoothHeadset, methodName: String, device: BluetoothDevice): Boolean =
        runCatching {
            BluetoothHeadset::class.java.getMethod(methodName, BluetoothDevice::class.java).invoke(proxy, device) as Boolean
        }.getOrDefault(false)

    @Suppress("MissingPermission")
    private fun nameOf(device: BluetoothDevice): String = runCatching { device.name }.getOrNull() ?: device.address

    // true = the device's call link reached the state within LINK_STATE_WAIT_MS
    @Suppress("MissingPermission")
    private fun waitForLinkState(proxy: BluetoothHeadset, device: BluetoothDevice, state: Int): Boolean {
        val untilMs = SystemClock.elapsedRealtime() + LINK_STATE_WAIT_MS
        while (SystemClock.elapsedRealtime() < untilMs) {
            if (runCatching { proxy.getConnectionState(device) }.getOrNull() == state) return true
            runCatching { Thread.sleep(LINK_STATE_POLL_MS) }
        }
        return false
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
        val name = nameOf(device)
        val isTrusted = runCatching { RootUtils.trustBluetoothDevice(device.address) }.getOrDefault(false)
        log(if (isTrusted) "🔵 Bluetooth: $name connects calls + music with no confirm" else "⚠️ Bluetooth: $name not trusted - no root answer")
    }

    private companion object {
        // 1 look a minute: a dropped call link is back within a minute, the radio stays asleep in between
        const val LOOK_EVERY_MS = 60_000L
        // after a reboot the call link is back in ~10 s - the headset proxy is bound by then
        const val FIRST_LOOK_AFTER_MS = 10_000L
        // a pairing request this recent = the device pairs fresh - 2 looks, the pairing is done in ~3 s
        const val FRESH_PAIRING_MS = 2 * 60_000L
        // reconnectCallLink: a call link drops / comes up in ~1-2 s, checked every 100 ms
        const val LINK_STATE_WAIT_MS = 4_000L
        const val LINK_STATE_POLL_MS = 100L
        const val CONNECT_ATTEMPTS = 2
        // invokeHeadset: BluetoothHeadset's hidden methods
        const val HEADSET_CONNECT = "connect"
        const val HEADSET_DISCONNECT = "disconnect"
        const val PREFS_NAME = "bluetoothTrust"
        const val KEY_LAST_CALL_LINK_ADDRESS = "lastCallLinkAddress"
        // BluetoothDevice.EXTRA_REASON + UNBOND_REASON_REMOVED - hidden on Android 10, the same values it sends
        const val EXTRA_UNBOND_REASON = "android.bluetooth.device.extra.REASON"
        const val UNBOND_REASON_REMOVED = 9
    }
}
