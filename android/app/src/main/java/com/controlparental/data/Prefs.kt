package com.controlparental.data

import android.content.Context
import android.content.SharedPreferences
import com.controlparental.R
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

object Prefs {
    private const val FILE = "control_parental"
    private lateinit var sp: SharedPreferences
    private val gson = Gson()

    fun init(context: Context) {
        if (::sp.isInitialized) return
        sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (supabaseUrl.isBlank()) supabaseUrl = context.getString(R.string.supabase_url)
        if (anonKey.isBlank()) anonKey = context.getString(R.string.supabase_anon_key)
    }

    var supabaseUrl: String
        get() = sp.getString("supabase_url", "") ?: ""
        set(value) = sp.edit().putString("supabase_url", value.trim().trimEnd('/')).apply()

    var anonKey: String
        get() = sp.getString("anon_key", "") ?: ""
        set(value) = sp.edit().putString("anon_key", value.trim()).apply()

    var deviceToken: String
        get() = sp.getString("device_token", "") ?: ""
        set(value) = sp.edit().putString("device_token", value).apply()

    var deviceUid: String
        get() = sp.getString("device_uid", "") ?: ""
        set(value) = sp.edit().putString("device_uid", value).apply()

    var deviceId: String
        get() = sp.getString("device_id", "") ?: ""
        set(value) = sp.edit().putString("device_id", value).apply()

    var deviceName: String
        get() = sp.getString("device_name", "") ?: ""
        set(value) = sp.edit().putString("device_name", value).apply()

    var lastSync: Long
        get() = sp.getLong("last_sync", 0L)
        set(value) = sp.edit().putLong("last_sync", value).apply()

    var paused: Boolean
        get() = sp.getBoolean("paused", false)
        set(value) = sp.edit().putBoolean("paused", value).apply()

    val isConfigured: Boolean
        get() = supabaseUrl.startsWith("http") &&
            !supabaseUrl.contains("TU-PROYECTO") &&
            anonKey.isNotBlank() &&
            !anonKey.contains("TU_ANON_KEY")

    val isPaired: Boolean
        get() = deviceToken.isNotBlank()

    fun limits(): Map<String, Int> {
        val raw = sp.getString("limits", "{}") ?: "{}"
        return try {
            val type = object : TypeToken<Map<String, Int>>() {}.type
            gson.fromJson<Map<String, Int>>(raw, type) ?: emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    fun setLimits(limits: Map<String, Int>) {
        val clean = limits.filterValues { it > 0 }
        sp.edit().putString("limits", gson.toJson(clean)).apply()
    }

    fun bedtimes(): List<Bedtime> {
        val raw = sp.getString("bedtimes", "[]") ?: "[]"
        return try {
            val type = object : TypeToken<List<Bedtime>>() {}.type
            gson.fromJson<List<Bedtime>>(raw, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun setBedtimes(list: List<Bedtime>) {
        sp.edit().putString("bedtimes", gson.toJson(list)).apply()
    }

    fun clearPairing() {
        sp.edit()
            .remove("device_token")
            .remove("device_id")
            .remove("device_name")
            .remove("last_sync")
            .remove("limits")
            .remove("bedtimes")
            .putBoolean("paused", false)
            .apply()
    }
}
