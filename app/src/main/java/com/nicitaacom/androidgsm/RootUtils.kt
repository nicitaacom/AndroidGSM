package com.nicitaacom.androidgsm

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File

object RootUtils {
    private const val TAG = "RootUtils"

    // Path to the unpacked set_mixer_ctl binary. Set by GsmService.onCreate() after unpacking asset.
    @Volatile var nativeBinDir: String = ""

    private val suPaths = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/vendor/bin/su",
        "/system/sd/xbin/su",
        "/data/local/xbin/su",
        "/data/local/bin/su",
        "/data/local/su",
        "/su/bin/su",
        "/apex/com.android.runtime/bin/su"
    )

    // Resolves the `su` binary path for exec — falls back to just "su" (PATH lookup).
    private val suBin: String by lazy {
        suPaths.firstOrNull { File(it).exists() } ?: "su"
    }

    private fun runSuCommand(command: String, timeoutSec: Long = 3): Pair<Int, String> {
        val process = Runtime.getRuntime().exec(arrayOf(suBin, "-c", command))
        // Drain streams on separate threads to avoid blocking waitFor()
        var out = ""
        var err = ""
        val outThread = Thread { try { out = process.inputStream.bufferedReader().readText() } catch (_: Exception) {} }.also { it.start() }
        val errThread = Thread { try { err = process.errorStream.bufferedReader().readText() } catch (_: Exception) {} }.also { it.start() }
        val finished = process.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            outThread.interrupt()
            errThread.interrupt()
            return -1 to "timeout"
        }
        outThread.join(500)
        errThread.join(500)
        return process.exitValue() to (out + "\n" + err).trim()
    }

    // set_mixer_ctl is in assets (GsmService unpacks it); the tinymix fallback below can only write
    // the control's default value, not an arbitrary element index. Keep it for builds without the binary.
    // To rebuild it into assets: NDK=/home/kali/android-sdk/ndk/android-ndk-r27c ./native/set_mixer_ctl/build_arm64.sh
    private fun setMixerElem(control: String, elementIndex: Int, value: Int): Boolean {
        return if (nativeBinDir.isNotEmpty()) {
            val bin = "$nativeBinDir/set_mixer_ctl"
            val (exit, output) = runSuCommand("$bin 0 --set $elementIndex $value -- $control")
            (exit == 0).also { ok ->
                if (ok) Log.d(TAG, "✅ set_mixer_ctl '$control'[$elementIndex]=$value")
                else Log.e(TAG, "❌ set_mixer_ctl '$control'[$elementIndex]=$value failed (exit=$exit): $output")
            }
        } else {
            // Fallback: tinymix's named-control form cannot select this element index.
            // Build the bundled helper with: NDK=/path/to/ndk ./native/set_mixer_ctl/build_arm64.sh
            if (elementIndex > 0) {
                Log.w(TAG, "⚠️ set_mixer_ctl not available — cannot select element $elementIndex for '$control'")
                return true // don't fail the whole operation
            }
            val (exit, output) = runSuCommand("tinymix '$control' $value")
            (exit == 0).also { ok ->
                if (ok) Log.d(TAG, "✅ tinymix '$control'=$value (default element)")
                else Log.e(TAG, "❌ tinymix '$control'=$value failed (exit=$exit): $output")
            }
        }
    }

    private fun logRootState(rooted: Boolean, reason: String): Boolean {
        Log.d(TAG, if (rooted) "✅ Root detected: $reason" else "❌ Root not detected: $reason")
        return rooted
    }

    // Cached — only runs the su subprocess once per process lifetime.
    // isRooted() was being called on every onCreate, triggering a Magisk grant dialog each time.
    val isRooted: Boolean by lazy { detectRooted() }

    private fun detectRooted(): Boolean {
        // 1) su execution test (most reliable for this app use-case)
        runCatching {
            val (exit, output) = runSuCommand("id")
            if (exit == 0 && output.contains("uid=0")) {
                return logRootState(true, "su -c id returned uid=0")
            }
        }

        // 2) Known su binary paths
        if (suPaths.any { File(it).exists() }) {
            return logRootState(true, "su binary exists in known path")
        }

        // 3) Build tags fallback (often test-keys on rooted/custom images)
        if (Build.TAGS?.contains("test-keys") == true) {
            return logRootState(true, "Build.TAGS contains test-keys")
        }

        return logRootState(false, "no su execution/path/build-tags evidence")
    }

    fun grantPermission(packageName: String, permission: String): Boolean = try {
        val (exitCode, output) = runSuCommand("pm grant $packageName $permission")
        (exitCode == 0).also { granted ->
            if (granted) Log.d(TAG, "✅ Granted $permission")
            else Log.e(TAG, "❌ Failed to grant $permission (exit=$exitCode, output=$output)")
        }
    } catch (exception: Exception) {
        Log.e(TAG, "❌ Grant permission error: ${exception.message}")
        false
    }

    // ICCID -> subscription id from the phone's own SIM table: MIUI hands this app an empty
    // SubscriptionManager.activeSubscriptionInfoList, and Telecom's account id is the ICCID on Android 10
    fun selectSubscriptionIdByIccid(): Map<String, Int> = try {
        val (exitCode, output) = runSuCommand("content query --uri content://telephony/siminfo --projection _id:icc_id")
        if (exitCode != 0) {
            Log.e(TAG, "❌ SIM table query failed (exit=$exitCode, output=$output)")
            emptyMap()
        } else {
            // a row: "Row: 0 _id=1, icc_id=89490240001956622364" - \b keeps "icc_id=" from matching as "_id="
            output.lines().mapNotNull { row ->
                val subscriptionId = Regex("""\b_id=(\d+)""").find(row)?.groupValues?.get(1)?.toIntOrNull()
                val iccid = Regex("""icc_id=(\w+)""").find(row)?.groupValues?.get(1)
                if (subscriptionId == null || iccid == null) null else iccid to subscriptionId
            }.toMap()
        }
    } catch (exception: Exception) {
        Log.e(TAG, "❌ SIM table query error: ${exception.message}")
        emptyMap()
    }

    fun grantAudioOutputCapture(context: Context): Boolean =
        grantPermission(context.packageName, "android.permission.CAPTURE_AUDIO_OUTPUT")

    // svc power reboot - the system's own shutdown path, same as holding the power key
    fun rebootPhone() {
        try {
            val (exitCode, output) = runSuCommand("svc power reboot")
            if (exitCode != 0) Log.e(TAG, "❌ Reboot failed (exit=$exitCode, output=$output)")
        } catch (exception: Exception) {
            Log.e(TAG, "❌ Reboot error: ${exception.message}")
        }
    }

    // Legacy phone-codec downlink tap. The HFP route sends call audio to the laptop instead;
    // this capture path is not the source of received HFP audio. Keep the indexed mixer writes
    // here for the phone-codec route, without relying on the old slot-1 diagnosis.
    fun enableIncallMusicCapture(): Boolean {
        val s0 = setMixerElem("MultiMedia1 Mixer VOC_REC_DL", 0, 1)
        val s1 = setMixerElem("MultiMedia1 Mixer VOC_REC_DL", 1, 1)
        return (s0 && s1).also { ok ->
            if (ok) Log.d(TAG, "✅ VOC_REC_DL elements 0+1 enabled (GSM downlink capture open)")
            else Log.e(TAG, "❌ VOC_REC_DL enable partial: element0=$s0 element1=$s1")
        }
    }

    fun disableIncallMusicCapture(): Boolean {
        val s0 = setMixerElem("MultiMedia1 Mixer VOC_REC_DL", 0, 0)
        val s1 = setMixerElem("MultiMedia1 Mixer VOC_REC_DL", 1, 0)
        return (s0 && s1).also { ok ->
            if (ok) Log.d(TAG, "✅ VOC_REC_DL elements 0+1 disabled")
            else Log.e(TAG, "❌ VOC_REC_DL disable partial: element0=$s0 element1=$s1")
        }
    }

    // The uplink half of the same tap (plan-06 task 1 test only): with VOC_REC_UL on, the MultiMedia1 capture
    // stream holds both sides of the call - the operator's own voice included.
    fun enableIncallUplinkCapture(): Boolean {
        val s0 = setMixerElem("MultiMedia1 Mixer VOC_REC_UL", 0, 1)
        val s1 = setMixerElem("MultiMedia1 Mixer VOC_REC_UL", 1, 1)
        isIncallUplinkCaptureOn = s0 || s1
        return (s0 && s1).also { ok ->
            if (ok) Log.d(TAG, "✅ VOC_REC_UL elements 0+1 enabled (GSM uplink capture open)")
            else Log.e(TAG, "❌ VOC_REC_UL enable partial: element0=$s0 element1=$s1")
        }
    }

    // DialQualityLog: the MultiMedia1 tap holds his voice too - its level is no lead's side then
    @Volatile var isIncallUplinkCaptureOn = false
        private set

    fun disableIncallUplinkCapture() {
        isIncallUplinkCaptureOn = false
        setMixerElem("MultiMedia1 Mixer VOC_REC_UL", 0, 0)
        setMixerElem("MultiMedia1 Mixer VOC_REC_UL", 1, 0)
        Log.d(TAG, "✅ VOC_REC_UL elements 0+1 disabled")
    }

    // His voice alone (plan-06 task 18): MultiMedia9 has a capture of its own (device 27 in /proc/asound/pcm) and its mixer
    // its own VOC_REC_UL - MultiMedia1 goes on giving the website her voice.
    const val OWN_VOICE_DEVICE = 27

    fun enableOwnVoiceCapture(): Boolean {
        val s0 = setMixerElem("MultiMedia9 Mixer VOC_REC_UL", 0, 1)
        val s1 = setMixerElem("MultiMedia9 Mixer VOC_REC_UL", 1, 1)
        return (s0 && s1).also { ok -> Log.d(TAG, if (ok) "✅ MultiMedia9 VOC_REC_UL on" else "❌ MultiMedia9 VOC_REC_UL: element0=$s0 element1=$s1") }
    }

    fun disableOwnVoiceCapture() {
        setMixerElem("MultiMedia9 Mixer VOC_REC_UL", 0, 0)
        setMixerElem("MultiMedia9 Mixer VOC_REC_UL", 1, 0)
        Log.d(TAG, "✅ MultiMedia9 VOC_REC_UL off")
    }

    fun dumpMixerControls(): String {
        val (_, output) = runSuCommand("tinymix")
        return output
    }

    // Legacy attempt to route MultiMedia1 AudioTrack playback into the GSM voice uplink.
    // The live CS-call path does not use this helper; direct PCM injection is ADSP-blocked.
    fun enableIncallMusicInjection(): Boolean {
        var ok = true
        for (ctl in listOf(
            "Incall_Music Audio Mixer MultiMedia1",
            "Incall_Music Audio Mixer MultiMedia5"
        )) {
            if (!setMixerElem(ctl, 0, 1)) ok = false
            if (!setMixerElem(ctl, 1, 1)) ok = false
        }
        // Mute hardware mic TX so phone mic doesn't bleed into the uplink
        setMixerElem("VoiceMMode1_Tx Mute", 0, 1)
        setMixerElem("VoiceMMode2_Tx Mute", 0, 1)
        return ok.also { Log.d(TAG, if (it) "✅ Incall injection enabled" else "❌ Incall injection partial") }
    }

    fun disableIncallMusicInjection() {
        for (ctl in listOf(
            "Incall_Music Audio Mixer MultiMedia1",
            "Incall_Music Audio Mixer MultiMedia5"
        )) {
            setMixerElem(ctl, 0, 0)
            setMixerElem(ctl, 1, 0)
        }
        // Restore hardware mic TX
        setMixerElem("VoiceMMode1_Tx Mute", 0, 0)
        setMixerElem("VoiceMMode2_Tx Mute", 0, 0)
        Log.d(TAG, "✅ Incall injection disabled")
    }

    // The codec's 5 mic volume controls (1 dB a step, 84 = 0 dB, 0..124): the phone's own mics and a wired headset's
    // mic run through them on their way into the call. A Bluetooth headset's mic never does. Read and write through
    // set_mixer_ctl: tinymix cannot reliably run/read these named controls in the rooted MIUI shell on this phone.
    private val MIC_VOLUME_CONTROLS = (1..5).map { "DEC$it Volume" }
    private const val MIC_VOLUME_MAX_STEP = 124
    // each control's step before the website's "Mic vol" changed it - restoreMicVolume sets it back
    private val micVolumeStepsBefore = mutableMapOf<String, Int>()

    // "VALUE: 84 (numid=..., count=1)" -> 84; null = this phone has no such control
    private fun selectMixerStep(control: String): Int? {
        if (nativeBinDir.isNotEmpty()) {
            val (exit, output) = runSuCommand("$nativeBinDir/set_mixer_ctl 0 '$control' --get")
            if (exit == 0) {
                return Regex("""VALUE:\s*(-?\d+)""").find(output)?.groupValues?.get(1)?.toIntOrNull()
            }
            Log.w(TAG, "⚠️ could not read '$control' through set_mixer_ctl: $output")
        }
        val (_, output) = runSuCommand("tinymix '$control'")
        return Regex(""":\s*(-?\d+)""").find(output)?.groupValues?.get(1)?.toIntOrNull()
    }

    // The website's "Mic vol" (SET_GAIN micGain) on the codec's mic volume: 1.0 = the step the phone itself set,
    // 2.0 = +6 dB, 0.5 = -6 dB, 0 = the lowest step. true = at least 1 control took it.
    @Synchronized
    fun updateMicVolume(micGain: Float): Boolean {
        val gainDb = if (micGain <= 0f) -MIC_VOLUME_MAX_STEP else Math.round(20 * Math.log10(micGain.toDouble())).toInt()
        var isApplied = false
        for (control in MIC_VOLUME_CONTROLS) {
            val stepBefore = micVolumeStepsBefore[control] ?: selectMixerStep(control) ?: continue
            micVolumeStepsBefore[control] = stepBefore
            val step = (stepBefore + gainDb).coerceIn(0, MIC_VOLUME_MAX_STEP)
            if (setMixerElem(control, 0, step)) isApplied = true
        }
        return isApplied
    }

    // the call ended - every mic volume control goes back to the step the phone itself set
    @Synchronized
    fun restoreMicVolume() {
        for ((control, step) in micVolumeStepsBefore) setMixerElem(control, 0, step)
        micVolumeStepsBefore.clear()
    }

    // The voice path's own volume for the dial's sound - the network's "tyyy" and her voice, never the song: the song
    // joins the headset's link after this step. 0 = full (what the phone's audio driver sets for a Bluetooth call),
    // VOICE_RX_MAX_STEP = the quietest. "Voice Rx Gain" takes { step, session id, ramp ms } in 1 write and has no read,
    // so tinymix (it checks a range this control reports as 0..-1) never takes it - only set_mixer_ctl does.
    fun updateVoiceRxStep(step: Int): Boolean {
        if (nativeBinDir.isEmpty()) {
            Log.w(TAG, "⚠️ Voice Rx Gain needs set_mixer_ctl - not unpacked")
            return false
        }
        val safeStep = step.coerceIn(0, VOICE_RX_MAX_STEP)
        val (exit, output) = runSuCommand(
            "$nativeBinDir/set_mixer_ctl 0 --set 0 $safeStep $ALL_VOICE_SESSIONS $VOICE_RX_RAMP_MS -- Voice Rx Gain"
        )
        return (exit == 0).also { ok ->
            if (ok) Log.d(TAG, "✅ Voice Rx Gain step $safeStep")
            else Log.e(TAG, "❌ Voice Rx Gain step $safeStep failed (exit=$exit): $output")
        }
    }

    // the audio driver's own numbers (audio.primary.sdm660.so platform_set_voice_volume): 6 steps, every voice session
    // (0xFFFFFFFF), a 20 ms ramp
    const val VOICE_RX_MAX_STEP = 5
    private const val ALL_VOICE_SESSIONS = -1
    private const val VOICE_RX_RAMP_MS = 20

    // Mute earpiece + speaker output so call audio is inaudible on the phone.
    fun mutePhoneSpeaker(): Boolean {
        var ok = true
        for (ctl in listOf("EAR_S", "SPK")) {
            val (exit, output) = runSuCommand("tinymix '$ctl' ZERO")
            if (exit == 0) Log.d(TAG, "✅ muted $ctl")
            else { Log.w(TAG, "⚠️ could not mute $ctl (exit=$exit): $output"); ok = false }
        }
        return ok
    }

    fun unmutePhoneSpeaker() {
        for (ctl in listOf("EAR_S", "SPK")) {
            val (exit, output) = runSuCommand("tinymix '$ctl' Switch")
            if (exit == 0) Log.d(TAG, "✅ unmuted $ctl")
            else Log.w(TAG, "⚠️ could not unmute $ctl (exit=$exit): $output")
        }
    }

    // the phone's own vibration on an incoming call and on a notification (an SMS): 0 = off. The touch vibration stays as
    // it is (VibratorService reads the 3 apart, Android 10)
    fun disablePhoneVibration(): Boolean {
        val (exit, output) = runSuCommand(
            "settings put system ring_vibration_intensity 0 && settings put system notification_vibration_intensity 0"
        )
        if (exit == 0) Log.d(TAG, "✅ ring_vibration_intensity + notification_vibration_intensity = 0")
        else Log.w(TAG, "⚠️ vibration intensity not set (exit=$exit): $output")
        return exit == 0
    }

    // A device paired to the phone connects its call link + music with no confirm on the phone: HeadsetService and
    // A2dpService read these keys at every connect - 1000 = connect on its own, 0 = refused (the laptop's bluetoothd
    // then logs "Hands-Free unit failed connect: Permission denied" and only music connects)
    fun trustBluetoothDevice(address: String): Boolean {
        if (!Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$").matches(address)) return false
        val upperAddress = address.uppercase(java.util.Locale.ROOT)
        return BLUETOOTH_PRIORITY_PREFIXES.all { prefix ->
            val (exit, output) = runSuCommand("settings put global $prefix$upperAddress $BLUETOOTH_AUTO_CONNECT")
            if (exit != 0) Log.w(TAG, "⚠️ $prefix$upperAddress not set (exit=$exit): $output")
            exit == 0
        }
    }

    // AndroidGSM as a trusted gateway: every runtime permission it asks for granted, out of Doze's battery list (its
    // sockets stay up with the screen off), background runs + start on boot allowed (MIUI's own autostart op 10008), MIUI's
    // battery saver on "No restrictions" (powerkeeper's userTable, the row Settings -> Battery saver writes - a phone with
    // no powerkeeper skips it), and the hidden BluetoothHeadset.connect reachable for BluetoothTrust. true = every step took it
    fun trustGateway(packageName: String, permissions: List<String>): Boolean {
        val commands = permissions.map { "pm grant $packageName $it" } + listOf(
            "dumpsys deviceidle whitelist +$packageName",
            "cmd appops set $packageName RUN_IN_BACKGROUND allow",
            "cmd appops set $packageName RUN_ANY_IN_BACKGROUND allow",
            "cmd appops set $packageName WRITE_SETTINGS allow",
            "cmd appops set $packageName SYSTEM_ALERT_WINDOW allow",
            "cmd appops set $packageName 10008 allow",
            "if pm path com.miui.powerkeeper > /dev/null 2>&1; then content insert --uri $MIUI_BATTERY_SAVER_URI " +
                "--bind userId:i:0 --bind pkgName:s:$packageName --bind bgControl:s:$MIUI_NO_RESTRICTIONS; fi",
            "settings put global hidden_api_policy 1",
        )
        // a permission the system grants by itself (INTERNET, ...) answers "not a changeable permission type" - fine
        return commands.map { command -> runSuCommand(command) }
            .filterIndexed { index, (exit, output) -> index >= permissions.size && exit != 0 && output.isNotBlank() }
            .onEach { (exit, output) -> Log.w(TAG, "⚠️ trustGateway step failed (exit=$exit): $output") }
            .isEmpty()
    }

    // plan-09 task 73 - a USB cable to the phone opens no window: File transfer + USB debugging from the plug on, adb
    // dials + taps allowed, and from the next boot no "Allow USB debugging?" for any computer - a new laptop key after an
    // OS reinstall included (ADB_NO_CONFIRM_SCRIPT runs before adbd starts). Any rooted Android 10+: a step for a part
    // this phone lacks is skipped, never failed - MIUI's "Use USB for" window (MIUI_USB_WINDOW_PARTS), MIUI's "USB
    // debugging (Security settings)" prop, resetprop (Magisk / KernelSU). true = every step that applies took it
    fun trustUsbCable(): Boolean {
        val commands = listOf(
            "setprop persist.sys.usb.config mtp,adb",
            "settings put global adb_enabled 1",
            "setprop persist.security.adbinput 1",
        ) + MIUI_USB_WINDOW_PARTS.map { part ->
            "if dumpsys package com.android.settings | grep -q $part; then pm disable com.android.settings/$part; fi"
        } + listOf(
            "if command -v resetprop > /dev/null; then mkdir -p $ROOT_POST_FS_DATA_DIR && " +
                "printf '#!/system/bin/sh\\nresetprop ro.adb.secure 0\\n' > $ADB_NO_CONFIRM_SCRIPT && " +
                "chmod 755 $ADB_NO_CONFIRM_SCRIPT; fi",
        )
        return commands.map { command -> runSuCommand(command) }
            .filter { (exit, _) -> exit != 0 }
            .onEach { (exit, output) -> Log.w(TAG, "⚠️ trustUsbCable step failed (exit=$exit): $output") }
            .isEmpty()
    }

    // plan-09 task 74 - AndroidGSM back within 30 s of any stop (MIUI's night clean, a crash, low memory) and at every boot
    // with no wait for MIUI's held BOOT_COMPLETED: assets/androidgsm-keep-running.sh goes into Magisk's service.d and
    // starts right now. A build that changed the script stops the old copy first - only a process that IS that script.
    // true = the script runs
    fun keepGatewayRunning(context: Context): Boolean {
        val scriptFile = File(context.filesDir, KEEP_RUNNING_SCRIPT_NAME)
        context.assets.open(KEEP_RUNNING_SCRIPT_NAME).use { input -> scriptFile.outputStream().use { input.copyTo(it) } }
        val isScriptRunning = "grep -q $KEEP_RUNNING_SCRIPT_NAME /proc/\$(cat $KEEP_RUNNING_PID_FILE 2>/dev/null)/cmdline 2>/dev/null"
        val (exit, output) = runSuCommand(
            "mkdir -p $ROOT_SERVICE_DIR && " +
                "if ! cmp -s '${scriptFile.absolutePath}' $KEEP_RUNNING_SCRIPT; then " +
                "cp '${scriptFile.absolutePath}' $KEEP_RUNNING_SCRIPT && chmod 755 $KEEP_RUNNING_SCRIPT && " +
                "{ if $isScriptRunning; then kill \$(cat $KEEP_RUNNING_PID_FILE); sleep 1; fi; }; fi; " +
                "setsid sh $KEEP_RUNNING_SCRIPT > /dev/null 2>&1 < /dev/null & sleep 1; $isScriptRunning",
            KEEP_RUNNING_START_TIMEOUT_SEC,
        )
        if (exit != 0) Log.w(TAG, "⚠️ keepGatewayRunning: the script is not running (exit=$exit): $output")
        return exit == 0
    }

    // MIUI's "Use USB for" window at each plug: MiUsbService opens Settings$UsbDetailsActivity (seen 08.12.2026 17:08:44
    // with UsbModeChooserReceiver already off), UsbModeChooserReceiver opens it on USB_STATE
    private val MIUI_USB_WINDOW_PARTS = listOf(
        ".connecteddevice.usb.MiUsbService",
        ".connecteddevice.usb.UsbModeChooserReceiver",
    )
    // Magisk and KernelSU both run this folder's scripts at every boot, before adbd
    private const val ROOT_POST_FS_DATA_DIR = "/data/adb/post-fs-data.d"
    private const val ADB_NO_CONFIRM_SCRIPT = "$ROOT_POST_FS_DATA_DIR/androidgsm-adb-no-confirm.sh"
    // Magisk and KernelSU run this folder's scripts once the phone's services are up, each in the background
    private const val ROOT_SERVICE_DIR = "/data/adb/service.d"
    private const val KEEP_RUNNING_SCRIPT_NAME = "androidgsm-keep-running.sh"
    private const val KEEP_RUNNING_SCRIPT = "$ROOT_SERVICE_DIR/$KEEP_RUNNING_SCRIPT_NAME"
    // the script writes its own pid here - the same path as PID_FILE in assets/androidgsm-keep-running.sh
    private const val KEEP_RUNNING_PID_FILE = "/data/adb/androidgsm-keep-running.pid"
    private const val KEEP_RUNNING_START_TIMEOUT_SEC = 10L
    // MIUI's battery saver per package: powerkeeper's userTable, bgControl "miuiAuto" by default
    private const val MIUI_BATTERY_SAVER_URI = "content://com.miui.powerkeeper.configure/userTable"
    private const val MIUI_NO_RESTRICTIONS = "noRestrict"

    // SELF_UPDATE (plan-09 task 68): a newer build of AndroidGSM over the one running - "-r" keeps its data (the QR scanned
    // once), "-d" takes an older versionCode too. Android stops this process during the install, so the answer comes
    // back only when the install fails. /data/local/tmp: pm reads it, the mobile build's own folder it does not
    fun installUpdate(apkPath: String): String {
        // the new build starts by itself, screen off too: MIUI holds MY_PACKAGE_REPLACED (BootReceiver) until the screen
        // turns on (08.12.2026 17:48:07 install -> 17:51:14 start, the moment he touched the phone). A root shell outside
        // this process (setsid) starts GsmService UPDATE_RESTART_AFTER_SEC later - an install that failed leaves this
        // service running, a 2nd start of it changes nothing
        val restartLater = "setsid sh -c 'sleep $UPDATE_RESTART_AFTER_SEC; am start-foreground-service --user 0 " +
            "-a ${GsmService.ACTION_START_SERVICE} -n com.nicitaacom.androidgsm/.GsmService' > /dev/null 2>&1 < /dev/null &"
        val (exit, output) = runSuCommand(
            "cp '$apkPath' $UPDATE_APK_PATH && chmod 644 $UPDATE_APK_PATH && { $restartLater } && pm install -r -d $UPDATE_APK_PATH",
            UPDATE_INSTALL_TIMEOUT_SEC,
        )
        return if (exit == 0) "" else "exit=$exit $output".take(300)
    }

    private const val UPDATE_APK_PATH = "/data/local/tmp/androidgsm-update.apk"
    private const val UPDATE_INSTALL_TIMEOUT_SEC = 120L
    // the install takes ~3 s on this phone - the start waits well past it
    private const val UPDATE_RESTART_AFTER_SEC = 20

    // GET_PHONE_LOGCAT (plan-09 task 72): the newest `count` lines of Android's whole log - other processes too
    // (bluetoothd, telecom), which only root reads - then only the ones holding `grep` (any case)
    fun selectLogcatLines(count: Int, grep: String): List<String> {
        val (_, output) = runSuCommand("logcat -d -v time -t ${count.coerceIn(1, LOGCAT_MAX_LINES)}", LOGCAT_TIMEOUT_SEC)
        return output.lines().filter { line -> line.isNotBlank() && (grep.isBlank() || line.contains(grep, ignoreCase = true)) }
    }

    private const val LOGCAT_MAX_LINES = 20_000
    private const val LOGCAT_TIMEOUT_SEC = 15L

    // a class inside this very APK run as uid 0 through Android's own java runner - for the calls a normal build of
    // AndroidGSM has no permission for (RootBluetooth, RootSim). apkPath = context.applicationInfo.sourceDir
    private fun runApkClassAsRoot(apkPath: String, className: String, args: String, timeoutSec: Long): Pair<Int, String> =
        runSuCommand("CLASSPATH='$apkPath' app_process /system/bin com.nicitaacom.androidgsm.$className $args", timeoutSec)

    // RootBluetooth - the pairing confirm. "" = done, else why not
    fun runRootBluetooth(apkPath: String, action: String, address: String): String {
        if (!Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$").matches(address)) return "bad address $address"
        val (exit, output) = runApkClassAsRoot(apkPath, "RootBluetooth", "$action $address", ROOT_BLUETOOTH_TIMEOUT_SEC)
        return if (exit == 0 && output.contains("ok $action")) "" else "exit=$exit $output".take(300)
    }

    // BluetoothTrust holds the pairing broadcast open while this runs - Android gives a foreground broadcast 10 s
    private const val ROOT_BLUETOOTH_TIMEOUT_SEC = 8L

    // RootSim - "attempts" = the SIM PIN tries left, no try used; "unlock" = 1 try with pin. (answer code, tries left),
    // null = no answer. The answer code is 0 for an empty PIN too - SimPinEntry reads the SIM's own state after it
    fun runRootSim(apkPath: String, action: String, subscriptionId: Int, pin: String = ""): Pair<Int, Int>? {
        if (action == "unlock" && !Regex("^[0-9]{4,8}$").matches(pin)) return null
        val (exit, output) = runApkClassAsRoot(apkPath, "RootSim", "$action $subscriptionId $pin".trim(), ROOT_SIM_TIMEOUT_SEC)
        val answer = Regex("""result=(-?\d+) attempts=(-?\d+)""").find(output)
        if (exit != 0 || answer == null) {
            Log.w(TAG, "⚠️ RootSim $action: exit=$exit ${output.take(200)}")
            return null
        }
        return answer.groupValues[1].toInt() to answer.groupValues[2].toInt()
    }

    private const val ROOT_SIM_TIMEOUT_SEC = 15L

    // a SIM in a slot right now, a locked one too - the SIM table holds its ICCID before the PIN
    data class InsertedSim(val subscriptionId: Int, val slotIndex: Int, val iccid: String)

    fun selectInsertedSims(): List<InsertedSim> = try {
        val (exitCode, output) = runSuCommand("content query --uri content://telephony/siminfo --projection _id:icc_id:sim_id")
        if (exitCode != 0) emptyList()
        else output.lines().mapNotNull { row ->
            // "Row: 1 _id=2, icc_id=8949..., sim_id=0" - sim_id = the slot, -1 = not in the phone
            val subscriptionId = Regex("""\b_id=(\d+)""").find(row)?.groupValues?.get(1)?.toIntOrNull()
            val iccid = Regex("""icc_id=(\w+)""").find(row)?.groupValues?.get(1)
            val slotIndex = Regex("""sim_id=(-?\d+)""").find(row)?.groupValues?.get(1)?.toIntOrNull()
            if (subscriptionId == null || iccid == null || slotIndex == null || slotIndex < 0) null
            else InsertedSim(subscriptionId, slotIndex, iccid)
        }
    } catch (exception: Exception) {
        Log.e(TAG, "❌ SIM table query error: ${exception.message}")
        emptyList()
    }

    // outreach-tool Dialer plan-09 task 76 - slot -> the SIM asks its PIN at a boot (true) or not (false). Android 10
    // has no call for it - the phone process's own dump holds it per slot: "mPhoneId=0" ... "mIccLockEnabled=true".
    // A slot missing from the map = no answer (no root, no SIM) - the website asks the PIN then. ~0.2 s
    fun selectPinLockBySlot(): Map<Int, Boolean> = try {
        val (exitCode, output) =
            runSuCommand("dumpsys activity service com.android.phone | grep -E 'mPhoneId=|mIccLockEnabled='")
        var slotIndex: Int? = null
        val pinLockBySlot = mutableMapOf<Int, Boolean>()
        if (exitCode == 0) output.lines().forEach { line ->
            Regex("""mPhoneId=(\d+)""").find(line)?.let { slotIndex = it.groupValues[1].toInt() }
            val isPinLockOn = Regex("""mIccLockEnabled=(true|false)""").find(line)?.groupValues?.get(1)?.toBoolean()
            slotIndex?.let { slot -> if (isPinLockOn != null) pinLockBySlot[slot] = isPinLockOn }
        }
        pinLockBySlot
    } catch (exception: Exception) {
        Log.e(TAG, "❌ SIM PIN lock query error: ${exception.message}")
        emptyMap()
    }

    // Android's own list of paired devices: 1 "[<address>]" section per device, its link key in it
    private const val BLUETOOTH_CONFIG_DIR = "/data/misc/bluedroid"
    private val BLUETOOTH_ADDRESS_FORMAT = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")

    // the paired device's section, link key included - null = not paired, or no key in it yet
    fun selectBluetoothBondSection(address: String): String? {
        if (!BLUETOOTH_ADDRESS_FORMAT.matches(address)) return null
        val lowerAddress = address.lowercase(java.util.Locale.ROOT)
        val (exit, output) = runSuCommand("sed -n '/^\\[$lowerAddress\\]/,/^\\[/p' $BLUETOOTH_CONFIG_DIR/bt_config.conf")
        if (exit != 0) return null
        // the range ends on the next device's header - not part of this section
        val lines = output.lines().filterIndexed { index, line -> index == 0 || !line.startsWith("[") }
        return lines.joinToString("\n").takeIf { section -> section.lines().any { it.startsWith("LinkKey =") } }
    }

    // the kept section back into the list: Bluetooth off (Android's Bluetooth sets its list down at off, never over
    // this edit), the address's section out, the kept one in - only a list that still holds [Adapter] replaces the
    // old one - Bluetooth on. sectionPath = a file of AndroidGSM's own. true = the list holds the section again
    fun insertBluetoothBondSection(address: String, sectionPath: String): Boolean {
        if (!BLUETOOTH_ADDRESS_FORMAT.matches(address)) return false
        val lowerAddress = address.lowercase(java.util.Locale.ROOT)
        val dir = BLUETOOTH_CONFIG_DIR
        val (_, output) = runSuCommand(
            listOf(
                "svc bluetooth disable",
                "for i in 1 2 3 4 5 6 7 8 9 10; do [ \"\$(settings get global bluetooth_on)\" = 0 ] && break; sleep 1; done",
                "sleep 2",
                "awk -v s='[$lowerAddress]' '/^\\[/{skip=(\$0==s)} !skip' $dir/bt_config.conf > $dir/bt_config.new" +
                    " && cat '$sectionPath' >> $dir/bt_config.new" +
                    " && grep -q '^\\[Adapter\\]' $dir/bt_config.new" +
                    " && cat $dir/bt_config.new > $dir/bt_config.conf && echo inserted",
                "rm -f $dir/bt_config.new",
                "svc bluetooth enable",
            ).joinToString("\n"),
            BLUETOOTH_BOND_INSERT_TIMEOUT_SEC,
        )
        return output.contains("inserted")
    }

    private const val BLUETOOTH_BOND_INSERT_TIMEOUT_SEC = 30L

    // the call link (HFP) and music (A2DP) - Settings.Global's own key prefixes, the address in upper case
    private val BLUETOOTH_PRIORITY_PREFIXES = listOf("bluetooth_headset_priority_", "bluetooth_a2dp_sink_priority_")
    private const val BLUETOOTH_AUTO_CONNECT = 1000

    // MusicCallLink: AudioService reads bluetooth_sco_channel_<address> at every startBluetoothSco - 1 = raw
    // (BluetoothHeadset.connectAudio, the same call Telecom makes at a dial) instead of 0 = a virtual call, which
    // HeadsetService closes the moment a dial starts. The address comes from AudioDeviceInfo - a MAC, nothing else
    fun setScoRawMode(address: String): Boolean {
        if (!Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$").matches(address)) return false
        val (exit, output) = runSuCommand("settings put global bluetooth_sco_channel_$address 1")
        if (exit == 0) Log.d(TAG, "✅ bluetooth_sco_channel_$address = 1 (raw)")
        else Log.w(TAG, "⚠️ bluetooth_sco_channel_$address not set (exit=$exit): $output")
        return exit == 0
    }
}
