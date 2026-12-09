package com.nicitaacom.androidgsm

import android.content.Context
import androidx.core.content.edit
import org.json.JSONObject

// the config the phone scanned from /dialer's gear menu (plan-05 task 4): BACKEND_URL + BACKEND_BEARER (the userId)
// in SharedPreferences - ConfigReader reads these first, androidgsm.config.json only when nothing was scanned.
// simPins (plan-09 task 67): the SIM PIN typed next to each SIM in the gear menu, by the SIM's id (SIM_LIST "id")
data class ScannedConfig(val backendUrl: String, val bearer: String, val simPins: Map<String, String> = emptyMap())

object ConfigStore {
    private const val PREFS_NAME = "androidgsm_config"
    private const val KEY_BACKEND_URL = "BACKEND_URL"
    private const val KEY_BACKEND_BEARER = "BACKEND_BEARER"
    private const val KEY_SIM_PINS = "SIM_PINS"
    // SIM id -> PIN. Its own file: a QR with no SIM_PINS keeps the PINs scanned before
    private const val SIM_PINS_PREFS_NAME = "androidgsm_sim_pins"
    // SIM id -> the PIN the SIM refused - SimPinEntry never sends that PIN again
    private const val WRONG_SIM_PINS_PREFS_NAME = "androidgsm_sim_pins_wrong"
    private val SIM_PIN_FORMAT = Regex("^[0-9]{4,8}$")

    fun select(context: Context): ScannedConfig? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val backendUrl = prefs.getString(KEY_BACKEND_URL, null)?.trim()?.trimEnd('/') ?: return null
        val bearer = prefs.getString(KEY_BACKEND_BEARER, null)?.trim() ?: return null
        if (backendUrl.isBlank() || bearer.isBlank()) return null
        return ScannedConfig(backendUrl, bearer)
    }

    // the QR's text is the json the gear menu generated:
    // {"BACKEND_URL":"https://...","BACKEND_BEARER":"<userId>","SIM_PINS":{"<SIM id>":"<PIN>"}} - SIM_PINS only when a
    // PIN was typed; null = the text is not that json (a QR of something else)
    fun parse(qrText: String): ScannedConfig? {
        val json = runCatching { JSONObject(qrText) }.getOrNull() ?: return null
        val backendUrl = json.optString(KEY_BACKEND_URL).trim().trimEnd('/')
        val bearer = json.optString(KEY_BACKEND_BEARER).trim()
        if (!backendUrl.startsWith("http") || bearer.isBlank()) return null
        val simPinsJson = json.optJSONObject(KEY_SIM_PINS)
        val simPins = simPinsJson?.keys()?.asSequence()
            ?.mapNotNull { simId -> simPinsJson.optString(simId).trim().takeIf { SIM_PIN_FORMAT.matches(it) }?.let { simId to it } }
            ?.toMap()
            .orEmpty()
        return ScannedConfig(backendUrl, bearer, simPins)
    }

    fun insert(context: Context, config: ScannedConfig) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putString(KEY_BACKEND_URL, config.backendUrl)
            putString(KEY_BACKEND_BEARER, config.bearer)
        }
        insertSimPins(context, config.simPins)
    }

    // the QR's SIM_PINS, or SET_SIM_PINS from /dialer's gear menu (plan-09 task 76 - no scan again). A PIN not in
    // SIM_PIN_FORMAT is skipped. The count kept
    fun insertSimPins(context: Context, simPins: Map<String, String>): Int {
        val validSimPins = simPins.filterValues { SIM_PIN_FORMAT.matches(it) }
        context.getSharedPreferences(SIM_PINS_PREFS_NAME, Context.MODE_PRIVATE).edit(commit = true) {
            validSimPins.forEach { (simId, pin) -> putString(simId, pin) }
        }
        return validSimPins.size
    }

    fun selectSimPins(context: Context): Map<String, String> =
        context.getSharedPreferences(SIM_PINS_PREFS_NAME, Context.MODE_PRIVATE).all
            .mapNotNull { (simId, pin) -> (pin as? String)?.let { simId to it } }
            .toMap()

    fun isWrongSimPin(context: Context, simId: String, pin: String): Boolean =
        context.getSharedPreferences(WRONG_SIM_PINS_PREFS_NAME, Context.MODE_PRIVATE).getString(simId, null) == pin

    fun insertWrongSimPin(context: Context, simId: String, pin: String) {
        context.getSharedPreferences(WRONG_SIM_PINS_PREFS_NAME, Context.MODE_PRIVATE).edit(commit = true) { putString(simId, pin) }
    }
}
