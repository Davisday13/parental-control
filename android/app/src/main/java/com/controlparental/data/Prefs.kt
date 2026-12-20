package com.controlparental.data

import android.content.Context
import android.content.SharedPreferences
import com.controlparental.R
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.security.MessageDigest

object Prefs {
    private const val FILE = "control_parental"
    private lateinit var sp: SharedPreferences
    private val gson = Gson()

    fun init(context: Context) {
        if (::sp.isInitialized) return
        sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (supabaseUrl.isBlank()) supabaseUrl = context.getString(R.string.supabase_url)
        if (anonKey.isBlank()) anonKey = context.getString(R.string.supabase_anon_key)
        if (updateUrl.isBlank()) updateUrl = context.getString(R.string.update_manifest_url)
    }

    var updateUrl: String
        get() = sp.getString("update_url", "") ?: ""
        set(value) = sp.edit().putString("update_url", value.trim()).apply()

    var lastUpdateCheck: Long
        get() = sp.getLong("last_update_check", 0L)
        set(value) = sp.edit().putLong("last_update_check", value).apply()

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

    /** Ultima vez que el servicio en primer plano dio senal de vida. */
    var serviceAliveAt: Long
        get() = sp.getLong("service_alive_at", 0L)
        set(value) = sp.edit().putLong("service_alive_at", value).apply()

    /** Paquetes cuyo icono ya se envio al panel (para no reenviarlos cada sync). */
    var iconSent: Set<String>
        get() = sp.getStringSet("icon_sent", emptySet())?.toSet() ?: emptySet()
        set(value) = sp.edit().putStringSet("icon_sent", value).apply()

    var paused: Boolean
        get() = sp.getBoolean("paused", false)
        set(value) = sp.edit().putBoolean("paused", value).apply()

    /** El padre bloqueo el telefono desde el panel. */
    var locked: Boolean
        get() = sp.getBoolean("locked", false)
        set(value) = sp.edit().putBoolean("locked", value).apply()

    /** Marca del ultimo "Bloquear" del panel (para anular el tiempo extra). */
    var remoteLockAt: Long
        get() = sp.getLong("remote_lock_at", 0L)
        set(value) = sp.edit().putLong("remote_lock_at", value).apply()

    /**
     * Aplica el bloqueo que llega del panel. Si es un bloqueo NUEVO (lock_at
     * mayor), quita el tiempo extra del PIN para que el telefono se bloquee
     * ya, sin esperar a que terminen los 15 minutos.
     */
    fun applyConfigLock(locked: Boolean, lockAt: Long) {
        val newLock = locked && (lockAt > remoteLockAt || !this.locked)
        if (lockAt > remoteLockAt) remoteLockAt = lockAt
        this.locked = locked
        if (newLock) {
            lockGraceUntil = 0
            phoneGraceUntil = 0
        }
    }

    var lockMessage: String
        get() = sp.getString("lock_message", "") ?: ""
        set(value) = sp.edit().putString("lock_message", value).apply()

    /** Minuto hasta el que el padre desbloqueo temporalmente con su PIN. */
    var lockGraceUntil: Long
        get() = sp.getLong("lock_grace_until", 0L)
        set(value) = sp.edit().putLong("lock_grace_until", value).apply()

    val inLockGrace: Boolean
        get() = System.currentTimeMillis() < lockGraceUntil

    fun grantLockGrace(minutes: Int) {
        lockGraceUntil = System.currentTimeMillis() + minutes * 60_000L
    }

    /** Minutos de pantalla al dia para todo el telefono. 0 = sin limite. */
    var phoneLimitMinutes: Int
        get() = sp.getInt("phone_limit_minutes", 0)
        set(value) = sp.edit().putInt("phone_limit_minutes", value).apply()

    /** Minuto hasta el que el padre dejo usar el telefono aunque se acabo el tiempo total. */
    var phoneGraceUntil: Long
        get() = sp.getLong("phone_grace_until", 0L)
        set(value) = sp.edit().putLong("phone_grace_until", value).apply()

    val inPhoneGrace: Boolean
        get() = System.currentTimeMillis() < phoneGraceUntil

    fun grantPhoneGrace(minutes: Int) {
        phoneGraceUntil = System.currentTimeMillis() + minutes * 60_000L
    }

    /** Intentos fallidos de PIN en la pantalla de bloqueo. */
    var lockAttempts: Int
        get() = sp.getInt("lock_attempts", 0)
        set(value) = sp.edit().putInt("lock_attempts", value).apply()

    var lockBlockedUntil: Long
        get() = sp.getLong("lock_blocked_until", 0L)
        set(value) = sp.edit().putLong("lock_blocked_until", value).apply()

    /** Hash SHA-256 del PIN del padre. Vacio = todavia no hay PIN. */
    var pinHash: String
        get() = sp.getString("pin_hash", "") ?: ""
        set(value) = sp.edit().putString("pin_hash", value).apply()

    val hasPin: Boolean
        get() = pinHash.isNotBlank()

    /** Minuto hasta el que el padre puede tocar Ajustes sin que el bloqueo lo frene. */
    var graceUntil: Long
        get() = sp.getLong("grace_until", 0L)
        set(value) = sp.edit().putLong("grace_until", value).apply()

    val inGrace: Boolean
        get() = System.currentTimeMillis() < graceUntil

    /** True cuando el servicio de accesibilidad se activo al menos una vez. */
    var accessibilitySeen: Boolean
        get() = sp.getBoolean("accessibility_seen", false)
        set(value) = sp.edit().putBoolean("accessibility_seen", value).apply()

    fun setPin(pin: String) {
        pinHash = sha256(pin.trim())
    }

    fun checkPin(pin: String): Boolean = hasPin && pinHash == sha256(pin.trim())

    fun grantGrace(minutes: Int) {
        graceUntil = System.currentTimeMillis() + minutes * 60_000L
    }

    /**
     * Paso corto por Ajustes para que el padre pueda conceder un permiso
     * (uso de apps, accesibilidad, bateria, instalar apps). No permite
     * desinstalar ni ver Info de la app.
     */
    var settingsPassUntil: Long
        get() = sp.getLong("settings_pass_until", 0L)
        set(value) = sp.edit().putLong("settings_pass_until", value).apply()

    val inSettingsPass: Boolean
        get() = System.currentTimeMillis() < settingsPassUntil

    fun grantSettingsPass(seconds: Int) {
        settingsPassUntil = System.currentTimeMillis() + seconds * 1000L
    }

    private fun sha256(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** Acceso al archivo de preferencias (lo usa el contador propio de uso). */
    internal fun store(): SharedPreferences = sp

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
            .remove("phone_limit_minutes")
            .putBoolean("paused", false)
            .apply()
    }
}
