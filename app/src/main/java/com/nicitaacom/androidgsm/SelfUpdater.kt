package com.nicitaacom.androidgsm

import android.content.Context
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.core.content.edit
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * outreach-tool Dialer plan-09 task 68 - a push updates the phone, nobody at the phone: GitHub Actions builds the APK ->
 * PUT <VPS>/api/apk -> SELF_UPDATE { version } over the command websocket -> here: wait for a free line -> GET
 * <BACKEND_URL>/api/apk with the bearer -> RootUtils.installUpdate ("pm install -r" keeps the QR scanned once) -> Android
 * stops this process -> MY_PACKAGE_REPLACED -> BootReceiver -> GsmService -> the same userId connects again.
 * The 2nd road needs no VPS: at every GsmService start and every 24 h the phone reads the newest GitHub release itself.
 * The diagram: readme "Auto-update".
 */
class SelfUpdater(private val context: Context, private val log: GsmLogger) {
    private val isUpdating = AtomicBoolean(false)
    private var releaseCheckThread: Thread? = null

    // GsmService's wake lock keeps the 24 h sleep running with the screen off
    fun start() {
        if (releaseCheckThread?.isAlive == true) return
        releaseCheckThread = Thread {
            try {
                Thread.sleep(FIRST_RELEASE_CHECK_WAIT_MS)
                while (true) {
                    val isChecked = checkNewestRelease()
                    Thread.sleep(if (isChecked) RELEASE_CHECK_EVERY_MS else RELEASE_CHECK_RETRY_MS)
                }
            } catch (_: InterruptedException) {
                // GsmService stopped
            }
        }.apply { isDaemon = true; start() }
    }

    fun stop() {
        releaseCheckThread?.interrupt()
        releaseCheckThread = null
    }

    // SELF_UPDATE from the VPS
    fun handle(version: String, backendUrl: String, bearer: String) {
        if (version.isBlank() || version == BuildConfig.VERSION_NAME) return
        // the VPS may hold an older build than the GitHub release this phone took while the VPS was down - installing it
        // would swap the 2 builds forever
        if (!isNewerBuild(version, BuildConfig.VERSION_NAME, isSameCountNewer = false)) {
            log("⬆️ Update $version from the VPS skipped: this phone runs ${BuildConfig.VERSION_NAME}")
            return
        }
        if (backendUrl.isBlank() || bearer.isBlank()) {
            log("⚠️ Update $version skipped: no backend config")
            return
        }
        install(version, "${backendUrl.removeSuffix("/")}/api/apk", bearer)
    }

    // false = no usable response from GitHub, the next try is in 1 h
    private fun checkNewestRelease(): Boolean {
        try {
            val release = getNewestRelease()
            val version = getReleaseVersion(release)
            if (!isNewerBuild(version, BuildConfig.VERSION_NAME, isSameCountNewer = true)) {
                log("⬆️ GitHub check: ${BuildConfig.VERSION_NAME} is up to date, newest release $version")
                return true
            }

            val assets = release.getJSONArray("assets")
            val apkUrl = (0 until assets.length()).map { index -> assets.getJSONObject(index) }
                .firstOrNull { asset -> asset.getString("name").endsWith(".apk") }
                ?.getString("browser_download_url")
                ?: error("release $version has no .apk")

            log("⬆️ GitHub check: $version is newer than ${BuildConfig.VERSION_NAME}")
            install(version, apkUrl, bearer = null)
            return true
        } catch (error: Exception) {
            log("⚠️ GitHub check failed: ${error.message} - next try in 1 h")
            return false
        }
    }

    // bearer = null: a GitHub download - the bearer (his userId) goes to the VPS only
    private fun install(version: String, apkUrl: String, bearer: String?) {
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
                download(apkUrl, bearer, apk)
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

    private fun download(url: String, bearer: String?, target: File) {
        val connection = openConnection(url, bearer)
        try {
            val code = connection.responseCode
            if (code !in 200..299) error("GET $url answered HTTP $code")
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
        // a public repo - no token on the phone. apk.yml publishes 1 release per push
        private const val NEWEST_RELEASE_URL = "https://api.github.com/repos/nicitaacom/AndroidGSM/releases/latest"
        // Wi-Fi needs a moment after a boot
        private const val FIRST_RELEASE_CHECK_WAIT_MS = 60_000L
        private const val RELEASE_CHECK_EVERY_MS = 24 * 60 * 60_000L
        private const val RELEASE_CHECK_RETRY_MS = 60 * 60_000L
        private val VERSION_NAME_REGEX = Regex("""^(\d{2})-(\d{2})-(\d{2})-(\d+)\.\w+$""")

        private fun openConnection(url: String, bearer: String?) = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = DOWNLOAD_TIMEOUT_MS
            readTimeout = DOWNLOAD_TIMEOUT_MS
            if (bearer != null) setRequestProperty("Authorization", "Bearer $bearer")
        }

        // the public GitHub repo's newest release - throws when GitHub sends none
        private fun getNewestRelease(): JSONObject {
            val connection = openConnection(NEWEST_RELEASE_URL, bearer = null)
            try {
                val code = connection.responseCode
                if (code !in 200..299) error("GitHub answered HTTP $code")
                return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            } finally {
                connection.disconnect()
            }
        }

        private fun getReleaseVersion(release: JSONObject): String = release.getString("tag_name").removePrefix("v")

        // MainActivity's "OUTDATED": the newest release when it is newer than this build, null = up to date
        fun getNewerReleaseVersion(): String? =
            getReleaseVersion(getNewestRelease()).takeIf { isNewerBuild(it, BuildConfig.VERSION_NAME, isSameCountNewer = true) }

        // "26-12-29-2.1c3" -> 26122902, the same sum as versionCode in app/build.gradle.kts. null = another name shape
        private fun toVersionCode(versionName: String): Int? {
            val (year, month, day, count) = VERSION_NAME_REGEX.find(versionName)?.destructured ?: return null
            return "$year$month$day".toInt() * 100 + count.toInt()
        }

        // isSameCountNewer: the same day + commit count, another commit - only GitHub's build wins that tie, both roads
        // winning it would swap the 2 builds forever
        fun isNewerBuild(version: String, installed: String, isSameCountNewer: Boolean): Boolean {
            if (version == installed) return false
            val versionCode = toVersionCode(version) ?: return false
            val installedCode = toVersionCode(installed) ?: return true
            return if (isSameCountNewer) versionCode >= installedCode else versionCode > installedCode
        }

        // the build an update replaced, once - GsmService.onCreate logs "⬆️ Updated <from> -> <now>"
        fun takeUpdatedFrom(context: Context): String? {
            val from = prefs(context).getString(KEY_UPDATED_FROM, null) ?: return null
            prefs(context).edit(commit = true) { remove(KEY_UPDATED_FROM) }
            return from
        }

        private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
