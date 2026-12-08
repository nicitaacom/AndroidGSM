package com.nicitaacom.androidgsm

import android.content.Context
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.core.content.edit
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * outreach-tool Dialer plan-09 task 68 - a push updates the phone, nobody at the phone: GitHub Actions builds the APK ->
 * PUT <VPS>/api/apk -> SELF_UPDATE { version } over the command websocket -> here: wait for a free line -> GET
 * <BACKEND_URL>/api/apk with the bearer -> RootUtils.installUpdate ("pm install -r" keeps the QR scanned once) -> Android
 * stops this process -> MY_PACKAGE_REPLACED -> BootReceiver -> GsmService -> the same userId connects again.
 * The diagram: readme "Update over the internet".
 */
class SelfUpdater(private val context: Context, private val log: GsmLogger) {
    private val isUpdating = AtomicBoolean(false)

    fun handle(version: String, backendUrl: String, bearer: String) {
        if (version.isBlank() || version == BuildConfig.VERSION_NAME) return
        if (backendUrl.isBlank() || bearer.isBlank()) {
            log("⚠️ Update $version skipped: no backend config")
            return
        }
        if (!isUpdating.compareAndSet(false, true)) {
            log("⬆️ Update $version: an update already runs - it downloads the newest build itself")
            return
        }
        Thread {
            try {
                // never mid-dial: the install stops this process, and the dial's audio with it
                if (isAndroidInCall()) log("⏳ Update $version waits for the dial to end")
                while (isAndroidInCall()) Thread.sleep(FREE_LINE_POLL_MS)
                val apk = File(context.filesDir, UPDATE_FILE_NAME)
                download("${backendUrl.removeSuffix("/")}/api/apk", bearer, apk)
                log("⬆️ Update $version downloaded (${apk.length() / 1024} KB) - installing, AndroidGSM restarts")
                prefs(context).edit(commit = true) { putString(KEY_UPDATED_FROM, BuildConfig.VERSION_NAME) }
                val error = RootUtils.installUpdate(apk.absolutePath)
                // this process still runs = the new build did not replace it
                prefs(context).edit(commit = true) { remove(KEY_UPDATED_FROM) }
                log("⚠️ Update $version not installed: $error")
            } catch (error: Exception) {
                log("⚠️ Update $version failed: ${error.message}")
            } finally {
                isUpdating.set(false)
            }
        }.start()
    }

    // Android's own call list, never AndroidGSM's callController.isCallActive: on 08.12.2026 that flag stayed true with 0
    // calls in Android (dumpsys telecom mCalls empty), the update waited from 16:31 on and every later offer was dropped
    private fun isAndroidInCall(): Boolean = runCatching {
        (context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager).isInCall
    }.getOrElse {
        (context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager).callState != TelephonyManager.CALL_STATE_IDLE
    }

    private fun download(url: String, bearer: String, target: File) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = DOWNLOAD_TIMEOUT_MS
            readTimeout = DOWNLOAD_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $bearer")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) error("GET /api/apk answered HTTP $code")
            connection.inputStream.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val PREFS_NAME = "androidgsm_update"
        private const val KEY_UPDATED_FROM = "updatedFrom"
        private const val UPDATE_FILE_NAME = "update.apk"
        private const val FREE_LINE_POLL_MS = 10_000L
        private const val DOWNLOAD_TIMEOUT_MS = 60_000

        // the build an update replaced, once - GsmService.onCreate logs "⬆️ Updated <from> -> <now>"
        fun takeUpdatedFrom(context: Context): String? {
            val from = prefs(context).getString(KEY_UPDATED_FROM, null) ?: return null
            prefs(context).edit(commit = true) { remove(KEY_UPDATED_FROM) }
            return from
        }

        private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
