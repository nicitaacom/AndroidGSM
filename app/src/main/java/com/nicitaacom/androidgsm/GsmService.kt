package com.nicitaacom.androidgsm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import java.lang.ref.WeakReference

class GsmService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var cmdWsClient: CommandWebSocketClient? = null
    private var gsmDialer: GsmDialer? = null
    private var config: Config? = null
    private var isTestAudioActive = false
    private var isServiceAudioActive = false
    private var telephonyManager: TelephonyManager? = null
    private var phoneStateListener: PhoneStateListener? = null

    private val log: GsmLogger = { MainActivity.log(it) }
    private val audioWsHandlerRef = AudioWsHandlerRef()
    val callController: CallController by lazy {
        CallController(
            context = this,
            config = config!!,
            cmdWsClient = { cmdWsClient },
            audioWsHandlerRef = audioWsHandlerRef,
            onCallActiveChanged = { /* GsmService reads callController.isCallActive directly */ },
            onMicSourceReset = { MainActivity.notifyMicSource(true) },
            log = log,
            onCallAudioReset = { if (musicCallLinkLazy.isInitialized()) musicCallLink.afterCall() },
            isPhoneKeptMuted = { musicCallLinkLazy.isInitialized() && musicCallLink.isHoldingLink },
            isCallLinkSoundOn = { bluetoothTrust.isCallLinkSoundOn },
            reconnectCallLink = { why -> bluetoothTrust.reconnectCallLink(why) }
        )
    }
    // plan-03 task 20 - a playing song stays on the headset's phone link between dials, so a dial switches nothing.
    // Lazy: a service that never plays music holds the link of nobody
    private val musicCallLinkLazy = lazy {
        MusicCallLink(this, log, isCallOn = { callController.isCallActive || GsmInCallService.currentCall != null })
    }
    private val musicCallLink: MusicCallLink by musicCallLinkLazy
    // plan-09 task 66 - the laptop (any paired device) connects its call link with no confirm on the phone
    private val bluetoothTrust by lazy { BluetoothTrust(this, log) }
    // plan-09 task 67 - a SIM that waits for its PIN after a reboot gets the PIN scanned with the QR
    private val simPinEntry by lazy { SimPinEntry(this, log) }
    // plan-09 task 68 - SELF_UPDATE from the VPS after a push + the newest GitHub release every 24 h: waits for a free
    // line, installs through root
    private val selfUpdater by lazy { SelfUpdater(this, log) }
    // SEND_SMS (outreach-tool /dbr SMS blast) - lazy so a service that never sends an SMS registers no receiver
    private val smsControllerLazy = lazy { SmsController(context = this, cmdWsClient = { cmdWsClient }, log = log) }
    private val smsController: SmsController by smsControllerLazy
    // MUSIC_* (outreach-tool's music panel, plan-03) - lazy so a service that never plays music holds no player.
    // A stop the phone decided on its own goes back as MUSIC_STOPPED so the browser pauses its music site;
    // drops on the headphones go back as MUSIC_DROPS so the browser can offer a reboot.
    private val musicPlayerLazy = lazy {
        MusicPlayer(
            log,
            onStopped = { reason, why, downloadMbps, uploadMbps -> sendMusicStopped(reason, why, downloadMbps, uploadMbps) },
            onDrops = { cmdWsClient?.sendEvent("MUSIC_DROPS", emptyMap()) },
            radioState = { PhoneRadioState.describe(this) },
            measureSpeed = { songUrl, onDone ->
                val currentConfig = config
                if (currentConfig == null) onDone(null, null)
                else SpeedTest.measure(songUrl, currentConfig.BACKEND_URL, currentConfig.BACKEND_BEARER, log, onDone)
            },
            onIsPlayingChanged = { isPlaying -> musicCallLink.updIsSongPlaying(isPlaying) },
        )
    }
    private val musicPlayer: MusicPlayer by musicPlayerLazy

    // slow_internet holds the phone's own speed that decided the stop (MusicPlayer measures it before it stops) so
    // the website shows it next to the laptop's; a half that failed is left out of the event. why = the waits + the
    // radios, the toast's own line
    private fun sendMusicStopped(reason: String, why: String?, downloadMbps: Double?, uploadMbps: Double?) {
        val data = mutableMapOf<String, Any>("reason" to reason)
        downloadMbps?.let { data["downloadMbps"] = it }
        uploadMbps?.let { data["uploadMbps"] = it }
        why?.let { data["why"] = it }
        cmdWsClient?.sendEvent("MUSIC_STOPPED", data)
    }

    companion object {
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "gsm_gateway_channel"
        // TEST: the website's [CALL] mic test - the mic a dial would use -> server -> browser (startTestMode)
        const val ACTION_START_TEST = "com.nicitaacom.androidgsm.action.START_TEST"
        const val ACTION_STOP_TEST = "com.nicitaacom.androidgsm.action.STOP_TEST"
        // the [CALL] test waits this long for the headset's phone link (it opens in ~60 ms) before it records
        private const val TEST_LINK_WAIT_MS = 3_000L
        // GET_PHONE_LOGCAT with no "lines" - ~20 min of Android's log on this phone
        private const val PHONE_LOGCAT_DEFAULT_LINES = 5_000
        // PhoneLogForwarder's queue holds 2000 - the newest lines win
        private const val PHONE_LOGCAT_MAX_SENT_LINES = 1_500

        // SERVICE: GSM gateway mode. Waits for CALL_STARTED from backend, then:
        //   downlink — tinycap/VOC_REC_DL can stream codec-routed call audio to the browser;
        //              when Telecom routes the call over HFP, the laptop receives downlink over Bluetooth
        //              and the phone's codec capture may not contain that audio.
        //   uplink   — the live CS call uses the firmware-selected mic route (phone, wired, or Bluetooth HFP).
        //              Browser/WebSocket PCM injection is disabled for a live CS call; laptop-side DSP must
        //              run before the USB mic is sent over HFP.
        const val ACTION_START_SERVICE = "com.nicitaacom.androidgsm.action.START_SERVICE"
        const val ACTION_STOP_SERVICE = "com.nicitaacom.androidgsm.action.STOP_SERVICE"
        const val ACTION_SET_MIC_SOURCE = "com.nicitaacom.androidgsm.action.SET_MIC_SOURCE"
        const val EXTRA_MIC_SOURCE = "mic_source"
        const val ACTION_CALL_CONNECTED_BROADCAST = "com.nicitaacom.androidgsm.ACTION_CALL_CONNECTED"
        const val ACTION_CALL_DISCONNECTED_BROADCAST = "com.nicitaacom.androidgsm.ACTION_CALL_DISCONNECTED"

        // SmsReceiver (a manifest receiver, no handle to the service) reports a STOP reply through here - the phone's
        // own list already blocks the number, this only lets outreach-tool's user DB learn it (section 3.4)
        private var instance: WeakReference<GsmService>? = null

        // Live mode of the running service. The service outlives the screen (foreground, auto-started
        // on boot), so a MainActivity created or reopened later must pull these instead of starting
        // from false — that showed "Inactive" on the phone while outreach-tool already saw "Ready".
        val serviceActive: Boolean get() = instance?.get()?.isServiceAudioActive == true
        val testActive: Boolean get() = instance?.get()?.isTestAudioActive == true

        fun notifySmsOptOut(smsToNumber: String, replyText: String) {
            val service = instance?.get() ?: return
            service.cmdWsClient?.sendEvent("SMS_OPT_OUT", mapOf("smsToNumber" to smsToNumber, "replyText" to replyText))
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            AppContextHolder.ctx = applicationContext
            instance = WeakReference(this)
            PhoneLogForwarder.start(this) { lines ->
                cmdWsClient?.sendEvent("PHONE_LOG", mapOf("lines" to JSONArray(lines))) == true
            }
            log("GsmService: onCreate called")
            SelfUpdater.takeUpdatedFrom(this)?.let { from -> log("⬆️ Updated $from -> ${BuildConfig.VERSION_NAME}") }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = getSystemService(NotificationManager::class.java)
                val channel = NotificationChannel(CHANNEL_ID, "GSM Gateway Service", NotificationManager.IMPORTANCE_HIGH)
                channel.description = "GSM Gateway background service"
                manager?.createNotificationChannel(channel)
            }

            try {
                val powerManager = getSystemService(POWER_SERVICE) as PowerManager
                wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GsmService::WakeLock")
                wakeLock?.acquire()
                log("GsmService: Wake lock acquired")
            } catch (error: Exception) {
                log("WARNING: Could not acquire wake lock: ${error.message}")
            }

            // Unpack set_mixer_ctl native binary from assets - again whenever the build's copy differs: the app's files
            // stay across an `adb install -r`, and "Voice Rx Gain" needs the build that takes 3 values in 1 call.
            // Provides indexed mixer access and multi-value writes. If the binary is missing,
            // RootUtils falls back to named tinymix commands, which cannot select arbitrary indices.
            // To build: NDK=/home/kali/android-sdk/ndk/android-ndk-r27c ./native/set_mixer_ctl/build_arm64.sh
            try {
                val dest = java.io.File(filesDir, "set_mixer_ctl")
                val assetBytes = assets.open("set_mixer_ctl").use { it.readBytes() }
                if (!dest.exists() || !dest.readBytes().contentEquals(assetBytes)) {
                    dest.writeBytes(assetBytes)
                    dest.setExecutable(true, false)
                }
                RootUtils.nativeBinDir = filesDir.absolutePath
                log("✅ set_mixer_ctl ready (indexed mixer access)")
            } catch (_: Exception) {
                log("⚠️ set_mixer_ctl not in assets — using tinymix fallback (default element only)")
            }

            simPinEntry.start()
            selfUpdater.start()
            // a ring shows on the laptop's card, the phone next to it stays still and silent - su blocks up to 3 s, its own thread
            Thread {
                val isOff = runCatching { RootUtils.disablePhoneVibration() }.getOrDefault(false)
                log(if (isOff) "📳 Ring + notification vibration off" else "⚠️ Vibration not turned off - no root answer")
                val isMuted = runCatching { muteRingAndNotifications() }.getOrDefault(false)
                log(if (isMuted) "🔕 Ringtone + notification sound off" else "⚠️ Ringtone + notification sound not turned off")
            }.start()
            // a trusted gateway (plan-09 task 66): every permission it asks for, out of Doze's battery list, background runs
            // allowed - the phone works with its screen off, nobody taps "allow"
            Thread {
                val permissions = runCatching {
                    packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS).requestedPermissions?.toList()
                }.getOrNull().orEmpty()
                val isTrusted = runCatching { RootUtils.trustGateway(packageName, permissions) }.getOrDefault(false)
                log(if (isTrusted) "✅ Trusted gateway: permissions, battery list, background + boot" else "⚠️ Trusted gateway: a root step failed")
                val isUsbTrusted = runCatching { RootUtils.trustUsbCable() }.getOrDefault(false)
                log(if (isUsbTrusted) "✅ USB cable: File transfer + debugging, no window" else "⚠️ USB cable: a root step failed")
                val isKeptRunning = runCatching { RootUtils.keepGatewayRunning(this@GsmService) }.getOrDefault(false)
                log(
                    if (isKeptRunning) "✅ Keep running: a root script starts AndroidGSM again within 30 s of any stop + at boot"
                    else "⚠️ Keep running: the root script is not running",
                )
                bluetoothTrust.start()
            }.start()

            try {
                config = ConfigReader.readConfig(this)
                log("GsmService: Config loaded — ${config?.BACKEND_URL} device=${config?.DEVICE_TOKEN} bearer=${config?.BACKEND_BEARER?.take(8)}…")

                // PhoneStateListener: safety net for IDLE only (no audio-mode changes — those are
                // owned by the GsmDialer callbacks below to avoid fighting each other).
                setupPhoneStateListener()

                gsmDialer = GsmDialer(this, log)
                log("GsmService: GsmDialer initialized")

                // Wire call lifecycle callbacks into CallController (once, in onCreate).
                // config must be non-null here — callController lazy init reads config!!
                if (config != null) {
                    callController.wireDialerCallbacks(gsmDialer!!)
                } else {
                    log("❌ Cannot wire call callbacks — config is null")
                }

                ensureRealtimeClientsInitialized()
            } catch (error: Exception) {
                log("ERROR in GsmService.onCreate (config/dialer): ${error.message}")
                error.printStackTrace()
            }
        } catch (e: Exception) {
            log("FATAL: Uncaught exception in onCreate: ${e.message}")
            e.printStackTrace()
        }
    }

    // the phone's own ringtone + notification sound (an SMS) at 0 = Android's vibrate mode, whose vibration is off too
    // (RootUtils.disablePhoneVibration). A ring shows on the laptop's card, the laptop is where he listens - the phone's
    // own loudspeaker rang next to it (outreach-tool Dialer plan-09 task 78)
    private fun muteRingAndNotifications(): Boolean {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.setStreamVolume(AudioManager.STREAM_RING, 0, 0)
        audioManager.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 0, 0)
        return audioManager.getStreamVolume(AudioManager.STREAM_RING) == 0 &&
            audioManager.getStreamVolume(AudioManager.STREAM_NOTIFICATION) == 0
    }

    private fun buildForegroundServiceTypeMask(): Int {
        var serviceType = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        return serviceType
    }

    private fun startForegroundSafely(notification: Notification) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification)
            return
        }
        val serviceType = buildForegroundServiceTypeMask()
        if (serviceType == 0) { startForeground(NOTIFICATION_ID, notification); return }
        try {
            startForeground(NOTIFICATION_ID, notification, serviceType)
        } catch (error: SecurityException) {
            log("WARNING: Foreground type denied (${error.message}); retrying without explicit type")
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val notification = createNotification()
            startForegroundSafely(notification)

            when (intent?.action) {
                ACTION_START_TEST -> {
                    ensureRealtimeClientsInitialized()
                    startTestMode()
                }
                ACTION_STOP_TEST -> stopTestMode()
                ACTION_START_SERVICE -> {
                    ensureRealtimeClientsInitialized()
                    startServiceMode()
                }
                ACTION_STOP_SERVICE -> stopServiceMode()
                ACTION_SET_MIC_SOURCE -> {
                    val source = intent.getStringExtra(EXTRA_MIC_SOURCE) ?: "browser"
                    val useBrowser = source != "phone"
                    AudioWebSocketHandler.useBrowserMicUplink = useBrowser
                    // Legacy source selector only: browser PCM injection is disabled during carrier calls.
                    if (callController.isCallActive) {
                        Thread {
                            if (useBrowser) {
                                audioWsHandlerRef.handler?.startAudioPlayback() // restart PCM writer
                            } else {
                                audioWsHandlerRef.handler?.stopAudioPlayback() // stop PCM writer, phone mic takes over
                            }
                        }.start()
                    }
                    cmdWsClient?.sendEvent("MIC_SOURCE_CHANGED", mapOf("source" to source))
                }
            }
        } catch (error: Exception) {
            log("ERROR in onStartCommand: ${error.message}")
        }
        // plan-09 task 74 - a closed GsmService comes back: Android starts it again with no intent (onCreate opens the
        // socket, onConnected enters SERVICE). Every return is sticky - 1 not-sticky start (a [CALL] test) would turn
        // the restart off again. 08.12.2026 23:24:59 not-sticky: Android dropped its own 1 s restart after MIUI's night clean
        return START_STICKY
    }

    // the SIM list the laptop's SIM pickers show - sent on connect, and again once SimNumberReader got a number over USSD
    private fun sendSimList() {
        val sims = gsmDialer?.getSimAccounts() ?: emptyList()
        if (sims.isEmpty()) return
        cmdWsClient?.sendEvent("SIM_LIST", mapOf("sims" to sims.toString()))
        log("GsmService: SIM_LIST sent: ${sims.size} accounts")
    }

    private fun ensureRealtimeClientsInitialized() {
        Thread {
            try {
                val safeConfig = config ?: run {
                    log("WARNING: Config unavailable, skipping realtime init")
                    return@Thread
                }

                // onCreate and onStartCommand (the boot start) each run this on their own thread - without the lock both
                // read cmdWsClient == null and 2 cmd sockets opened, every event went out twice (07.11.2026 boot log)
                if (!safeConfig.BACKEND_BEARER.isNullOrBlank() && !safeConfig.BACKEND_URL.isNullOrBlank()) synchronized(this@GsmService) {
                    if (cmdWsClient == null) {
                        val wsUrl = safeConfig.BACKEND_URL
                            .replace("http://", "ws://")
                            .replace("https://", "wss://")
                            .removeSuffix("/") + "/ws/audio"
                        cmdWsClient = CommandWebSocketClient(wsUrl, safeConfig.BACKEND_BEARER, safeConfig.DEVICE_TOKEN,
                            onCommand = { type, data -> handleWsCommand(type, data) },
                            // + the phone's own call state: the VPS keeps it, the laptop's status poll reads it, so
                            // its card follows the phone even when one CALL_ENDED / CALL_CONNECTED event went missing
                            stateProvider = {
                                mapOf(
                                    "isServiceActive" to isServiceAudioActive,
                                    "isTestActive" to isTestAudioActive,
                                    "versionName" to BuildConfig.VERSION_NAME,
                                ) +
                                    callController.callStateMap()
                            },
                            onConnected = {
                                sendSimList()
                                // a USSD session during a call would cut into it - a reconnect mid-call waits for the next connect
                                if (!callController.isCallActive) {
                                    SimNumberReader.readMissing(this, log, gsmDialer?.getSimAccounts().orEmpty()) { sendSimList() }
                                }
                                if (isServiceAudioActive) {
                                    // Reconnect: server lost in-memory state — re-announce without touching audio
                                    log("GsmService: WS reconnected, re-sending SERVICE_STARTED")
                                    cmdWsClient?.sendEvent("SERVICE_STARTED", emptyMap())
                                } else {
                                    startServiceMode()
                                }
                            }
                        )
                        cmdWsClient?.connect()
                        log("GsmService: CommandWS connecting...")
                    }
                }

                // Do NOT pre-create the audio handler here — calls create a fresh one in CallController.
                // Pre-creating it caused the OFFHOOK path to reuse a stale unconnected handler,
                // so all tinycap chunks were silently dropped (isConnected=false → sendAudioChunk no-op).
                log("GsmService: realtime clients initialized")
            } catch (error: Exception) {
                log("WARNING: realtime init failed: ${error.message}")
            }
        }.start()
    }

    override fun onDestroy() {
        super.onDestroy()
        // before the cmd channel closes below, so the browser learns the music died with the service (best effort)
        if (musicPlayerLazy.isInitialized()) musicPlayer.stop("service_restart")
        if (musicCallLinkLazy.isInitialized()) musicCallLink.release()
        bluetoothTrust.stop()
        simPinEntry.stop()
        selfUpdater.stop()
        try {
            audioWsHandlerRef.handler?.stopAudioCapture()
            audioWsHandlerRef.handler?.stopAudioPlayback()
            audioWsHandlerRef.handler?.disconnect()
            audioWsHandlerRef.handler = null
        } catch (_: Exception) {}
        Thread {
            try { cmdWsClient?.sendEvent("DISCONNECTED", emptyMap()) } catch (_: Exception) {}
            try { cmdWsClient?.disconnect() } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }.join(1000)
        unregisterPhoneStateListener()
        if (smsControllerLazy.isInitialized()) smsController.release()
        instance = null
        wakeLock?.let { if (it.isHeld) it.release() }
        gsmDialer?.cleanup()
        gsmDialer = null
        isServiceAudioActive = false
        isTestAudioActive = false
        log("GsmService: Destroyed")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pendingIntent = PendingIntent.getActivity(this, 0, intent, flags)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("GSM Gateway Active")
            .setContentText("Waiting for calls...")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    // TEST = the website's [CALL] in the gear menu (outreach-tool plan-09 task 71): the mic a dial would use right now,
    // streamed to the website - the headset's phone link (the laptop's mic) when a headset that carries calls is
    // connected, else the phone's own mic, silence included. The phone plays nothing back. SERVICE mode stays on
    private fun startTestMode() {
        if (isTestAudioActive) { log("Test audio already running"); return }
        // the mic is the lead's right now - the website's [CALL] goes back to off
        if (callController.isCallActive || GsmInCallService.currentCall != null) {
            log("🎤 [CALL] test not started: a call holds the mic")
            Thread { try { cmdWsClient?.sendEvent("TEST_AUDIO_STOPPED", emptyMap()) } catch (_: Exception) {} }.start()
            return
        }
        isTestAudioActive = true
        MainActivity.notifyTestActive(true)

        val baseUrl = config?.BACKEND_URL
        val bearerToken = config?.BACKEND_BEARER
        val deviceToken = config?.DEVICE_TOKEN

        if (baseUrl.isNullOrBlank() || bearerToken.isNullOrBlank() || deviceToken.isNullOrBlank()) {
            log("⚠️ Test audio unavailable: missing backend configuration")
            stopTestMode()
            return
        }

        Thread {
            try {
                val deadline = System.currentTimeMillis() + 5000
                while (cmdWsClient == null && System.currentTimeMillis() < deadline) {
                    log("⏳ Waiting for cmd WS to connect...")
                    Thread.sleep(300)
                }
                if (cmdWsClient == null) {
                    log("❌ Cmd WS not available after 5s - TEST AUDIO aborted")
                    stopTestMode()
                    return@Thread
                }

                // the link before the capture - a capture started without it records the phone's own mic
                musicCallLink.updIsMicTestOn(true)
                if (musicCallLink.hasCallHeadset) {
                    val linkDeadline = System.currentTimeMillis() + TEST_LINK_WAIT_MS
                    while (!musicCallLink.isLinkOpen && System.currentTimeMillis() < linkDeadline) Thread.sleep(100)
                    if (!musicCallLink.isLinkOpen) log("🎤 [CALL] test: the headset gave no phone link - the phone's own mic")
                }
                // a STOP_TEST came during the wait
                if (!isTestAudioActive) return@Thread

                val safeConfig = config ?: run { stopTestMode(); return@Thread }
                audioWsHandlerRef.handler?.disconnect()
                audioWsHandlerRef.handler = AudioWebSocketHandler(this@GsmService, safeConfig, log = log) { _: ShortArray -> }
                val ws = audioWsHandlerRef.handler!!
                val wsUrl = baseUrl.replace("http://", "ws://").replace("https://", "wss://").removeSuffix("/") + "/ws/audio"
                ws.setCallActive(false)
                ws.connect(wsUrl, bearerToken, deviceToken)
                val wsDeadline = System.currentTimeMillis() + 5000
                while (!ws.isWsConnected && System.currentTimeMillis() < wsDeadline) Thread.sleep(100)
                if (!ws.isWsConnected) { log("❌ Audio WS failed to connect — TEST aborted"); stopTestMode(); return@Thread }
                if (!isTestAudioActive) return@Thread
                ws.isCaptureOnHeadsetLink = musicCallLink.isLinkOpen
                ws.startAudioCapture()
                cmdWsClient?.sendEvent("TEST_AUDIO_STARTED", emptyMap())
                log("✅ [CALL] test: the ${if (ws.isCaptureOnHeadsetLink) "headset's" else "phone's own"} mic -> the website")
            } catch (error: Exception) {
                log("ERROR starting test audio: ${error.message}")
                stopTestMode()
            }
        }.start()
    }

    private fun stopTestMode() {
        isTestAudioActive = false
        MainActivity.notifyTestActive(false)
        audioWsHandlerRef.handler?.stopAudioCapture()
        audioWsHandlerRef.handler?.stopAudioPlayback()
        audioWsHandlerRef.handler?.disconnect()
        audioWsHandlerRef.handler = null
        // after the capture's own MODE_NORMAL - a song that still plays gets its link back
        if (musicCallLinkLazy.isInitialized()) musicCallLink.updIsMicTestOn(false)
        Thread { try { cmdWsClient?.sendEvent("TEST_AUDIO_STOPPED", emptyMap()) } catch (_: Exception) {} }.start()
        log("🛑 TEST stopped")
    }

    private fun startServiceMode() {
        if (isServiceAudioActive) { log("SERVICE audio already running"); return }
        if (isTestAudioActive) {
            log("Stopping TEST audio before SERVICE start")
            stopTestMode()
        }

        val baseUrl = config?.BACKEND_URL
        val bearerToken = config?.BACKEND_BEARER
        val deviceToken = config?.DEVICE_TOKEN

        if (baseUrl.isNullOrBlank() || bearerToken.isNullOrBlank() || deviceToken.isNullOrBlank()) {
            log("⚠️ SERVICE audio unavailable: missing backend configuration")
            return
        }

        isServiceAudioActive = true
        // notify*, not a raw status text: it also sets the Activity's own flag, so its next
        // updateStatus() (resume, network change) keeps "Ready" instead of falling back to "Inactive".
        MainActivity.notifyServiceActive(true)
        Thread {
            val deadline = System.currentTimeMillis() + 10000
            while (System.currentTimeMillis() < deadline) {
                val client = cmdWsClient
                if (client != null && client.isConnected) {
                    client.sendEvent("SERVICE_STARTED", emptyMap())
                    break
                }
                Thread.sleep(300)
            }
        }.start()
        log("✅ SERVICE mode active: connected to backend, waiting for CALL_STARTED")
    }

    private fun stopServiceMode() {
        isServiceAudioActive = false
        MainActivity.notifyServiceActive(false)
        Thread { cmdWsClient?.sendEvent("SERVICE_STOPPED", emptyMap()) }.start()
        try {
            audioWsHandlerRef.handler?.stopAudioCapture()
            audioWsHandlerRef.handler?.stopAudioPlayback()
            audioWsHandlerRef.handler?.disconnect()
        } catch (error: Exception) {
            log("WARNING: error stopping SERVICE ws: ${error.message}")
        }
        audioWsHandlerRef.handler = null
        log("🛑 SERVICE stopped")
    }

    fun handleCommand(type: String, data: Map<String, Any>) {
        try {
            if (type != "AUDIO_CHUNK") log("Command received: $type")

            val normalizedType = when (type) {
                "MAKE_CALL", "CALL_START" -> "CALL_STARTED"
                else -> type
            }

            when (normalizedType) {
                // a dial or an answer takes the mic - a [CALL] test that runs ends first
                "CALL_STARTED" -> {
                    if (isTestAudioActive) stopTestMode()
                    callController.handleCallStarted(data, gsmDialer)
                }
                "CALL_ENDED" -> callController.handleCallEnded(gsmDialer)
                "ANSWER_CALL" -> {
                    if (isTestAudioActive) stopTestMode()
                    callController.handleAnswerCall(data)
                }
                "IGNORE_CALL" -> callController.handleIgnoreCall()
                "REJECT_CALL" -> callController.handleRejectCall()
                "SET_MIC_MUTED" -> callController.handleSetMicMuted(data)
                "GET_CALL_LOG" -> callController.handleGetCallLog(data)
                "UPLOAD_RECORDING" -> callController.handleUploadRecording(data)
                "SEND_DTMF" -> callController.handleSendDtmf(data)
                "SEND_SMS" -> smsController.handleSendSms(data)
                "MUSIC_PLAY", "MUSIC_RESUME" -> {
                    val songUrl = data["songUrl"] as? String
                    val positionSec = (data["positionSec"] as? Number)?.toDouble() ?: 0.0
                    val volumePercent = (data["volumePercent"] as? Number)?.toInt() ?: 100
                    val title = data["title"] as? String ?: ""
                    // a callLogId = a call recording (plan-09 task 37), the phone plays its own copy when it has one
                    val callLogId = data["callLogId"]?.toString()
                    val recordingFile = callLogId?.let { callController.selectPlayableRecording(it) }
                    if (songUrl.isNullOrBlank()) log("$normalizedType ignored: missing songUrl")
                    else if (normalizedType == "MUSIC_RESUME")
                        musicPlayer.resume(songUrl, positionSec, volumePercent, title, callLogId != null, recordingFile)
                    else musicPlayer.play(songUrl, positionSec, volumePercent, title, callLogId != null, recordingFile)
                }
                "MUSIC_PAUSE" -> musicPlayer.pause()
                "MUSIC_SEEK" -> musicPlayer.seek((data["positionSec"] as? Number)?.toDouble() ?: 0.0)
                "MUSIC_VOLUME" -> musicPlayer.setVolume((data["percent"] as? Number)?.toInt() ?: 100)
                "MUSIC_STOP" -> musicPlayer.stop(reason = null)
                "REBOOT_PHONE" -> rebootPhone()
                "AUDIO_CHUNK" -> { /* legacy path — audio flows over the audio channel, not the command channel */ }
                "SELF_UPDATE" -> {
                    // AndroidGSM's own 2 values for "a dial is on" - on 08.12.2026 one stayed true after the dial ended
                    log("⬆️ SELF_UPDATE ${data["version"]} - isCallActive=${callController.isCallActive}, currentCall=${GsmInCallService.currentCall != null}")
                    selfUpdater.handle(
                        version = data["version"] as? String ?: "",
                        backendUrl = config?.BACKEND_URL ?: "",
                        bearer = config?.BACKEND_BEARER ?: "",
                    )
                }
                // plan-09 task 72 - Android's own log (bluetoothd, telecom, MIUI) to the VPS log, no USB. Straight to
                // PhoneLogForwarder: thousands of lines would bury the phone screen's own log
                "GET_PHONE_LOGCAT" -> Thread {
                    val grep = data["grep"] as? String ?: ""
                    val count = (data["lines"] as? Number)?.toInt() ?: PHONE_LOGCAT_DEFAULT_LINES
                    val lines = runCatching { RootUtils.selectLogcatLines(count, grep) }.getOrDefault(emptyList())
                        .takeLast(PHONE_LOGCAT_MAX_SENT_LINES)
                    log("🪵 logcat: ${lines.size} line(s) of the newest $count${if (grep.isBlank()) "" else " holding \"$grep\""}")
                    lines.forEach { line -> PhoneLogForwarder.add("🪵 $line") }
                }.start()
                "SET_GAIN" -> {
                    val mic = (data["micGain"] as? Number)?.toFloat()
                    val playback = (data["playbackGain"] as? Number)?.toFloat()
                    val ringing = (data["ringingGain"] as? Number)?.toFloat()
                    if (mic != null) AudioWebSocketHandler.micGain = mic.coerceIn(0f, 4f)
                    if (playback != null) AudioWebSocketHandler.playbackGain = playback.coerceIn(0f, 4f)
                    if (ringing != null) AudioWebSocketHandler.ringingGain = ringing.coerceIn(0f, 1f)
                    log("🎚️ Gain: mic=${mic} playback=${playback} ringing=${ringing}")
                    // on a browser-driven call a headset paired to the phone takes its call volume from
                    // playbackGain (the website's "Output vol"), the dial's own sound while it rings from ringingGain
                    if (playback != null || ringing != null) callController.onPlaybackGainChanged()
                    // micGain - the website's "Mic vol": the mic the call uses right now
                    if (mic != null) callController.onMicGainChanged()
                }
                "SET_SIM_PINS" -> {
                    // outreach-tool Dialer plan-09 task 76 - a SIM PIN typed in /dialer's gear menu, sent by itself:
                    // no QR scan again. Kept like the QR's SIM_PINS, typed at once into a SIM that waits for it, then
                    // SIM_LIST again so the gear menu reads "kept on the phone". The PIN itself is never logged
                    val simPinsJson = data["simPins"] as? org.json.JSONObject
                    val simPins = simPinsJson?.keys()?.asSequence()?.associateWith { simPinsJson.optString(it).trim() }.orEmpty()
                    val keptCount = ConfigStore.insertSimPins(this, simPins)
                    log("🔐 SIM PIN kept for $keptCount SIM(s) from /dialer - the phone types it after a reboot")
                    simPinEntry.enterNow()
                    Thread { sendSimList() }.start()
                }
                "SET_RECORDING" -> {
                    // the website's "record every call" + "delete recordings older than N days" (plan-06 tasks 5 + 7) -
                    // sent when either changes and on connect
                    val isRecordEveryCall = data["isRecordEveryCall"] as? Boolean ?: false
                    val isRecordOnlyMyVoice = data["isRecordOnlyMyVoice"] as? Boolean ?: false
                    CallRecorder.insertRecordingSwitches(this, isRecordEveryCall, isRecordOnlyMyVoice)
                    log("🎙 Record: ${if (isRecordOnlyMyVoice) "your voice only" else if (isRecordEveryCall) "every call" else "off"}")
                    (data["recordingDeleteAfterDays"] as? Number)?.toInt()?.let { callController.deleteRecordingsOlderThan(it) }
                }
                "SET_MIC_SOURCE" -> {
                    val source = data["source"] as? String
                    val useBrowser = source != "phone"
                    AudioWebSocketHandler.useBrowserMicUplink = useBrowser
                    MainActivity.notifyMicSource(useBrowser)
                    log("🎤 Mic source: ${if (useBrowser) "browser" else "phone"}")
                    if (callController.isCallActive) {
                        Thread {
                            if (useBrowser) audioWsHandlerRef.handler?.startAudioPlayback()
                            else audioWsHandlerRef.handler?.stopAudioPlayback()
                        }.start()
                    }
                    cmdWsClient?.sendEvent("MIC_SOURCE_CHANGED", mapOf("source" to if (useBrowser) "browser" else "phone"))
                }
                "START_SERVICE" -> {
                    ensureRealtimeClientsInitialized()
                    startServiceMode()
                    MainActivity.notifyServiceActive(true)
                }
                "STOP_SERVICE" -> {
                    stopServiceMode()
                    MainActivity.notifyServiceActive(false)
                }
                "START_TEST" -> {
                    ensureRealtimeClientsInitialized()
                    startTestMode()
                }
                "STOP_TEST" -> stopTestMode()
                else -> log("Unhandled command: $type")
            }
        } catch (e: Exception) {
            log("FATAL: Uncaught exception in handleCommand: ${e.message}")
            e.printStackTrace()
        }
    }

    // for outreach-tool's "Experiencing interruptions? [reboot phone]" (parked, plan-03) - on 04.11.2026 a reboot cleared
    // the drops on the headphones. Never during a call. BootReceiver starts the gateway again only after a reboot asked
    // for here - MIUI drops that broadcast anyway, the way past it is a Magisk boot script (plan-04 "Start on boot")
    private fun rebootPhone() {
        if (callController.isCallActive) {
            log("REBOOT_PHONE ignored: a call is active")
            return
        }
        BootReceiver.markStartAfterReboot(this)
        if (musicPlayerLazy.isInitialized()) musicPlayer.stop(reason = null)
        log("🔁 REBOOT_PHONE: rebooting, the gateway starts again after boot")
        Thread { RootUtils.rebootPhone() }.start()
    }

    private fun handleWsCommand(type: String, data: org.json.JSONObject) {
        val dataMap = mutableMapOf<String, Any>()
        data.keys().forEach { key -> dataMap[key] = data.get(key) }
        handleCommand(type, dataMap)
    }

    private fun setupPhoneStateListener() {
        try {
            telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            phoneStateListener = object : PhoneStateListener() {
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    when (state) {
                        // OFFHOOK: do NOT touch audio mode here — CallController owns MODE_IN_CALL
                        // setup. It leaves speakerphone routing to Telecom/HAL so an external
                        // headset microphone route is not overridden.
                        TelephonyManager.CALL_STATE_IDLE -> {
                            log("PhoneStateListener: IDLE")
                            // Safety net: if GsmDialer callback didn't fire (edge case), clean up.
                            if (callController.isCallActive || audioWsHandlerRef.handler != null) {
                                log("PhoneStateListener: IDLE safety net — tearing down call")
                                callController.teardownCall()
                            }
                        }
                        TelephonyManager.CALL_STATE_RINGING -> log("PhoneStateListener: RINGING")
                    }
                }
            }
            telephonyManager?.listen(phoneStateListener, PhoneStateListener.LISTEN_CALL_STATE)
            log("PhoneStateListener registered")
        } catch (e: Exception) {
            log("Error setting up PhoneStateListener: ${e.message}")
        }
    }

    private fun unregisterPhoneStateListener() {
        try {
            if (phoneStateListener != null && telephonyManager != null) {
                telephonyManager?.listen(phoneStateListener, PhoneStateListener.LISTEN_NONE)
            }
        } catch (_: Exception) {}
    }

}
