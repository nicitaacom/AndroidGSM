package com.nicitaacom.androidgsm

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Surface

/**
 * outreach-tool Dialer plan-09 task 69 - the phone's screen stays upright through every call, whatever auto-rotate is
 * set to: GsmInCallService's 1st call turns auto-rotate off + upright, its last call's end puts back what was set before.
 * Auto-rotate turned on in the middle of a call is kept for after the call and turned off again at once. Every screen
 * counts (MIUI's own call screen too), not only AndroidGSM's. Settings.System, open to AndroidGSM through WRITE_SETTINGS
 * (RootUtils.trustGateway)
 */
object CallScreenUpright {
    private const val PREFS_NAME = "callScreenUpright"
    // what was set before the call - on disk: AndroidGSM closed in the middle of a call puts it back at the next call's end
    private const val KEY_AUTO_ROTATE_BEFORE = "autoRotateBefore"
    private const val KEY_ROTATION_BEFORE = "rotationBefore"
    private const val NOT_LOCKED = -1

    @Volatile private var appContext: Context? = null

    private val autoRotateObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            val context = appContext ?: return
            val autoRotate = Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0)
            if (autoRotate == 0) return
            prefs(context).edit().putInt(KEY_AUTO_ROTATE_BEFORE, autoRotate).commit()
            putUpright(context)
            MainActivity.log("📱 Auto-rotate turned on in a call - off until the call ends")
        }
    }

    fun lock(context: Context) {
        val app = context.applicationContext
        val prefs = prefs(app)
        if (prefs.getInt(KEY_AUTO_ROTATE_BEFORE, NOT_LOCKED) == NOT_LOCKED) {
            val resolver = app.contentResolver
            prefs.edit()
                .putInt(KEY_AUTO_ROTATE_BEFORE, Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0))
                .putInt(KEY_ROTATION_BEFORE, Settings.System.getInt(resolver, Settings.System.USER_ROTATION, Surface.ROTATION_0))
                .commit()
        }
        if (!putUpright(app)) return
        if (appContext == null) {
            appContext = app
            app.contentResolver.registerContentObserver(Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION), false, autoRotateObserver)
        }
    }

    fun unlock(context: Context) {
        val app = context.applicationContext
        appContext?.let { it.contentResolver.unregisterContentObserver(autoRotateObserver) }
        appContext = null
        val prefs = prefs(app)
        val autoRotateBefore = prefs.getInt(KEY_AUTO_ROTATE_BEFORE, NOT_LOCKED)
        if (autoRotateBefore == NOT_LOCKED) return
        val rotationBefore = prefs.getInt(KEY_ROTATION_BEFORE, Surface.ROTATION_0)
        runCatching {
            Settings.System.putInt(app.contentResolver, Settings.System.USER_ROTATION, rotationBefore)
            Settings.System.putInt(app.contentResolver, Settings.System.ACCELEROMETER_ROTATION, autoRotateBefore)
        }.onFailure { error -> MainActivity.log("⚠️ Auto-rotate not put back after the call - $error") }
        prefs.edit().remove(KEY_AUTO_ROTATE_BEFORE).remove(KEY_ROTATION_BEFORE).commit()
    }

    // false = WRITE_SETTINGS refused - the screen turns with the phone in this call
    private fun putUpright(context: Context): Boolean = try {
        Settings.System.putInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0)
        Settings.System.putInt(context.contentResolver, Settings.System.USER_ROTATION, Surface.ROTATION_0)
        true
    } catch (error: SecurityException) {
        MainActivity.log("⚠️ Screen not locked upright for the call - no WRITE_SETTINGS: ${error.message}")
        false
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
