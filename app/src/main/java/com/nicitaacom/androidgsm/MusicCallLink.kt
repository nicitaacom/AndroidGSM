package com.nicitaacom.androidgsm

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/**
 * outreach-tool plan-03 task 20 - the song stays on the headset's phone link (Bluetooth SCO) between dials too. At a
 * dial the headset switched from its music link (A2DP) to its phone link: the link itself is up in ~60 ms (the
 * HeadsetStateMachine log, 20.11.2026 11:40:13), the headset's own switch kept the song quiet for 2-3 s. A dial that
 * finds the phone link open has nothing to switch. His pick "1" (19.11.2026) - cost: the song is mono at phone-line
 * quality between dials as well.
 *
 * AudioManager.startBluetoothSco opens the link as a "virtual call" by default, and Android's HeadsetService closes a
 * virtual call the moment a dial starts - the dial then opens its own link, the switch again. Global setting
 * bluetooth_sco_channel_<headset address> = 1 (raw, root) makes AudioService open it with connectAudio - the same call
 * Telecom makes at a dial, so the dial finds it open.
 *
 * Telecom closes the link at every hang-up (MODE_NORMAL + disconnectAudio) - the SCO broadcast and teardownCall's
 * afterCall open it again while the song plays. During a call Telecom owns the mode and the link: nothing here touches
 * them then.
 *
 * outreach-tool plan-09 task 71 - the website's [CALL] mic test wants the same link: a dial takes its uplink from the
 * headset's mic over it (the laptop's mic), so the test records from there too. No headset = no link, the test records
 * the phone's own mic - the same mic a dial would use. The test opens it as a virtual call (startScoVirtualCall): with
 * no call on, Android 10 turns the raw-mode link down.
 */
class MusicCallLink(
    private val context: Context,
    private val log: GsmLogger,
    // a call holds the audio right now - a browser-driven one, a manual one, or a ring
    private val isCallOn: () -> Boolean,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    // root `settings put` blocks up to 3 s - never on the main thread, never 2 at once
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    // the song plays / the [CALL] mic test runs - the link should be open whenever no call holds the audio
    @Volatile private var isSongPlaying = false
    @Volatile private var isMicTestOn = false
    private val isWanted: Boolean get() = isSongPlaying || isMicTestOn
    @Volatile private var isScoConnected = false
    // the headset gave no phone link within SCO_OPEN_TIMEOUT_MS - the song stays on its music link until the song
    // pauses or stops, nothing asks the headset again meanwhile
    @Volatile private var isLinkRefused = false
    // the last startBluetoothSco - the link takes a moment to come up, a 2nd start meanwhile would cancel the 1st
    @Volatile private var scoStartedAtMs = 0L
    private val rawModeAddresses = mutableSetOf<String>()
    // reopens after an outside close, a headset that keeps dropping the link stops the loop
    private val reopenTimesMs = ArrayDeque<Long>()

    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context, intent: Intent) {
            val state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR)
            isScoConnected = state == AudioManager.SCO_AUDIO_STATE_CONNECTED
            if (state != AudioManager.SCO_AUDIO_STATE_DISCONNECTED || !isWanted || isLinkRefused) return
            // Telecom's hang-up closed it, or the headset did - open it again once the call's own reset is over
            if (isReopenLoop()) return
            requestOpen(0)
        }
    }

    // the headset went away mid-song - the phone gets its own earpiece + loudspeaker back; it comes back = the link again
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.none { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }) return
            executor.execute { closeLink() }
        }

        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (isWanted && !isLinkRefused && addedDevices.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }) requestOpen(0)
        }
    }

    // CallController.teardownCall leaves the phone muted after its end cue while this holds the link - the song on
    // the link never reaches the phone's own earpiece / loudspeaker
    val isHoldingLink: Boolean
        get() = isWanted && !isLinkRefused

    // GsmService's [CALL] mic test: a headset that carries calls is connected / its phone link is open right now
    val hasCallHeadset: Boolean
        get() = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    val isLinkOpen: Boolean
        get() = isScoConnected

    init {
        context.registerReceiver(scoReceiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
    }

    // MusicPlayer: the song started (true) or paused / stopped (false). A new song while one plays changes nothing
    fun updIsSongPlaying(isPlaying: Boolean) {
        if (isSongPlaying == isPlaying) return
        isSongPlaying = isPlaying
        updLink()
    }

    // GsmService: the website's [CALL] mic test started (true) or stopped (false)
    fun updIsMicTestOn(isOn: Boolean) {
        if (isMicTestOn == isOn) return
        isMicTestOn = isOn
        updLink()
    }

    // the end of one reason while the other still wants the link opens it again - the test's own capture stop set
    // MODE_NORMAL under the song
    private fun updLink() {
        // a pause or a new play asks the headset again
        isLinkRefused = false
        mainHandler.removeCallbacks(checkLinkOpened)
        if (!isWanted) executor.execute { closeLink() }
        // the hang-up's MUSIC_PLAY comes while Telecom still holds the call for a moment - it waits for the call to go
        else if (isCallOn()) requestOpen(0)
        else executor.execute { openLink() }
    }

    // CallController.teardownCall, after it set MODE_NORMAL - the song goes back onto the phone link
    fun afterCall() {
        if (isWanted) requestOpen(0)
    }

    fun release() {
        isSongPlaying = false
        isMicTestOn = false
        executor.execute { closeLink() }
        runCatching { context.unregisterReceiver(scoReceiver) }
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
    }

    // a link that closes again and again (a headset that refuses it) ends the reopening - the song plays on its
    // music link then
    private fun isReopenLoop(): Boolean {
        val now = System.currentTimeMillis()
        reopenTimesMs.addLast(now)
        while (reopenTimesMs.isNotEmpty() && now - reopenTimesMs.first() > REOPEN_WINDOW_MS) reopenTimesMs.removeFirst()
        if (reopenTimesMs.size <= MAX_REOPENS) return false
        log("🎧 MusicCallLink: the phone link closed $MAX_REOPENS times in ${REOPEN_WINDOW_MS / 1000} s - the song stays on the music link")
        return true
    }

    // the call may still be on its way out (Telecom removes it a moment after the hang-up, the phone's main thread can
    // be busy for 2 s with the teardown) - a call still on = look again in REOPEN_DELAY_MS, up to OPEN_ATTEMPTS times
    private fun requestOpen(attempt: Int) {
        mainHandler.postDelayed({
            when {
                !isWanted || isLinkRefused -> Unit
                isCallOn() -> if (attempt < OPEN_ATTEMPTS) requestOpen(attempt + 1)
                else -> executor.execute { openLink() }
            }
        }, REOPEN_DELAY_MS)
    }

    private fun openLink() {
        if (!isWanted || isCallOn()) return
        // no Bluetooth headset connected right now - the song plays where it plays, nothing to hold
        if (audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }) return
        headsetAddresses().filter { it !in rawModeAddresses }.forEach { address ->
            if (RootUtils.setScoRawMode(address)) rawModeAddresses += address
            else log("🎧 MusicCallLink: raw mode not set for $address - a dial may switch the link again")
        }
        try {
            // the link takes ~60 ms to open - in that moment the song's route is the phone itself, muted it plays nowhere
            RootUtils.mutePhoneSpeaker()
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            val now = System.currentTimeMillis()
            if (!isScoConnected && now - scoStartedAtMs > SCO_START_WAIT_MS) {
                // a client count of 1 asks for no new link - stop first, so a link Telecom closed opens again
                audioManager.stopBluetoothSco()
                // the [CALL] test holds no call: Android 10's HeadsetService.isScoAcceptable turns the raw-mode
                // connectAudio down with no call on (phone log 08.12.2026 17:41:56 "rejected SCO, inCall=false ...
                // isVirtualCallStarted=false") and takes a virtual call. The song keeps raw mode - a dial closes a virtual call
                if (!isMicTestOn || !startScoVirtualCall()) audioManager.startBluetoothSco()
                scoStartedAtMs = now
            }
            audioManager.isBluetoothScoOn = true
            log("🎧 MusicCallLink: the headset's phone link is open for ${if (isMicTestOn) "the [CALL] mic test" else "the song"}")
            // the song's route is the phone link now - a headset that never opens it leaves the song playing nowhere
            mainHandler.removeCallbacks(checkLinkOpened)
            if (!isScoConnected) mainHandler.postDelayed(checkLinkOpened, SCO_OPEN_TIMEOUT_MS)
        } catch (error: Exception) {
            log("🎧 MusicCallLink: open failed - ${error.message}")
        }
    }

    // SCO_OPEN_TIMEOUT_MS after openLink: no SCO "connected" yet = the headset refused the phone link. Its music link
    // (A2DP) stops at the request and the phone is muted, so the song plays nowhere - it goes back onto the music link
    private val checkLinkOpened = Runnable {
        if (!isWanted || isScoConnected || isCallOn()) return@Runnable
        isLinkRefused = true
        log("🎧 MusicCallLink: the headset gave no phone link in ${SCO_OPEN_TIMEOUT_MS / 1000} s - the song stays on its music link")
        executor.execute { closeLink() }
    }

    // AudioManager.startBluetoothScoVirtualCall is hidden on Android 10 - RootUtils.trustGateway opens the hidden API to
    // AndroidGSM. false = not there, the caller falls back to startBluetoothSco
    private fun startScoVirtualCall(): Boolean = runCatching {
        AudioManager::class.java.getMethod("startBluetoothScoVirtualCall").invoke(audioManager)
        true
    }.getOrElse { error ->
        log("🎧 MusicCallLink: no virtual call link for the [CALL] test - ${error.message}")
        false
    }

    private fun closeLink() {
        if (isCallOn()) return
        try {
            audioManager.isBluetoothScoOn = false
            audioManager.stopBluetoothSco()
            if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) audioManager.mode = AudioManager.MODE_NORMAL
            RootUtils.unmutePhoneSpeaker()
            log("🎧 MusicCallLink: the headset is back on its music link")
        } catch (error: Exception) {
            log("🎧 MusicCallLink: close failed - ${error.message}")
        }
    }

    // every headset paired to the phone - the setting's key is the address. AudioDeviceInfo gives the phone link a
    // placeholder 00:00:00:00:00:00 on Android 10, so raw mode went under that key and the headset kept the virtual call.
    // All paired ones: the next headset he pairs is covered the same way
    @Suppress("DEPRECATION", "MissingPermission")
    private fun headsetAddresses(): Set<String> =
        try {
            BluetoothAdapter.getDefaultAdapter()?.bondedDevices.orEmpty()
                .map { it.address }
                .filter { MAC_ADDRESS_REGEX.matches(it) && it != PLACEHOLDER_ADDRESS }
                .toSet()
        } catch (error: SecurityException) {
            log("🎧 MusicCallLink: no Bluetooth permission for the paired headsets - ${error.message}")
            emptySet()
        }

    private companion object {
        val MAC_ADDRESS_REGEX = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
        const val PLACEHOLDER_ADDRESS = "00:00:00:00:00:00"
        // Telecom's own reset at a hang-up (MODE_NORMAL, disconnectAudio) runs a moment after the call ends
        const val REOPEN_DELAY_MS = 500L
        const val REOPEN_WINDOW_MS = 30_000L
        const val MAX_REOPENS = 5
        // requestOpen: 1 look per REOPEN_DELAY_MS while a call is still on - ~15 s, then the next hang-up asks again
        const val OPEN_ATTEMPTS = 30
        // the link comes up in ~60 ms on his headset - a start this recent is still on its way
        const val SCO_START_WAIT_MS = 2_000L
        // no SCO "connected" this long after the start = the headset refused the link
        const val SCO_OPEN_TIMEOUT_MS = 3_000L
    }
}
