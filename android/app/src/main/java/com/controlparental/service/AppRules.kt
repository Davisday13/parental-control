package com.controlparental.service

import android.content.Context
import android.media.AudioManager
import android.view.KeyEvent
import com.controlparental.data.Prefs
import java.util.Calendar

/**
 * Reglas de tiempo: cuanto se puede usar cada app y si ahora mismo esta
 * bloqueada. Se usa desde el servicio de accesibilidad y desde la pantalla
 * de "se acabo el tiempo".
 */
object AppRules {

    private var totalCached = 0L
    private var totalCachedAt = 0L
    private var lastMediaPauseAt = 0L

    fun limitMinutes(pkg: String): Int = Prefs.limits()[pkg] ?: 0

    /**
     * Segundos usados hoy. Se toma el mayor entre el contador propio de la app
     * y las estadisticas de Android: las estadisticas llegan tarde y a veces
     * hace falta el permiso de uso, el contador no.
     */
    fun usageSeconds(context: Context, pkg: String): Long {
        val own = UsageClock.secondsFor(context, pkg)
        val stats = UsageTracker.usageFor(context, pkg)
        return maxOf(own, stats)
    }

    fun remainingSeconds(context: Context, pkg: String): Long {
        val limit = limitMinutes(pkg)
        if (limit <= 0) return Long.MAX_VALUE
        return (limit * 60L) - usageSeconds(context, pkg)
    }

    /* ---------- limite total del telefono ---------- */

    fun phoneLimitMinutes(): Int = Prefs.phoneLimitMinutes

    /**
     * Segundos de pantalla usados hoy en todo el telefono (suma de apps).
     * Se guarda unos segundos en memoria: consultar las estadisticas de Android
     * en cada cambio de ventana seria muy lento.
     */
    fun totalUsageSeconds(context: Context): Long {
        val now = System.currentTimeMillis()
        if (now - totalCachedAt < 10_000) return totalCached

        val usage = LinkedHashMap(UsageTracker.usageToday(context))
        for ((pkg, seconds) in UsageClock.all(context)) {
            if (seconds > (usage[pkg] ?: 0L)) usage[pkg] = seconds
        }
        // Solo juegos y apps de internet: fuera Google Play, servicios de
        // Google, componentes del sistema y apps preinstaladas que no son de ocio.
        var total = 0L
        for ((pkg, seconds) in usage) {
            if (UsageTracker.isGameOrInternet(context, pkg)) total += seconds
        }

        totalCached = total
        totalCachedAt = now
        return total
    }

    /** True cuando se agoto el tiempo total de pantalla del dia. */
    fun phoneLimitReached(context: Context): Boolean {
        if (Prefs.paused) return false
        val limit = phoneLimitMinutes()
        if (limit <= 0) return false
        return totalUsageSeconds(context) >= limit * 60L
    }

    fun phoneLimitMessage(): String {
        val limit = phoneLimitMinutes()
        val hours = limit / 60
        val minutes = limit % 60
        val text = when {
            hours > 0 && minutes > 0 -> "$hours h $minutes min"
            hours > 0 -> "$hours h"
            else -> "$minutes min"
        }
        return "Se acabó el tiempo de uso del teléfono por hoy ($text). " +
            "Mañana vuelve a estar disponible."
    }

    /** Motivo por el que la app no se puede usar ahora, o null si se puede. */
    fun blockReason(context: Context, pkg: String): String? {
        // "Pausar" en el panel = control suspendido: no limites ni horarios.
        if (Prefs.paused) return null

        if (isBedtimeNow()) return "Es hora de descansar"

        val limit = limitMinutes(pkg)
        if (limit <= 0) return null

        if (usageSeconds(context, pkg) >= limit * 60L) {
            return "Se acabó el tiempo de ${UsageTracker.labelFor(context, pkg)} por hoy"
        }
        return null
    }

    /**
     * Con la pantalla apagada o la app en segundo plano, la unica forma de
     * seguir "usando" el telefono es que quede audio sonando (YouTube,
     * Spotify, TikTok...). Si ya no queda tiempo, o el padre bloqueo el
     * telefono, o es hora de descansar, se pausa esa reproduccion.
     */
    fun enforceMediaLimit(context: Context) {
        if (Prefs.paused) return

        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return
        val playing = try {
            audio.isMusicActive
        } catch (_: Exception) {
            false
        }
        if (!playing) return

        val pkg = UsageClock.mediaPackage()
        val locked = Prefs.locked && !Prefs.inLockGrace
        val appReached = pkg.isNotBlank() && limitMinutes(pkg) > 0 &&
            usageSeconds(context, pkg) >= limitMinutes(pkg) * 60L
        val phoneReached = phoneLimitReached(context) && !Prefs.inPhoneGrace
        val bedtime = isBedtimeNow()

        if (!locked && !appReached && !phoneReached && !bedtime) return

        val now = System.currentTimeMillis()
        if (now - lastMediaPauseAt < 3000) return
        lastMediaPauseAt = now
        stopMediaPlayback(context)
    }

    /** Pausa la musica que este sonando ahora mismo, si hay alguna. */
    fun stopMediaPlayback(context: Context) {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return
        val playing = try {
            audio.isMusicActive
        } catch (_: Exception) {
            false
        }
        if (!playing) return
        try {
            audio.dispatchMediaKeyEvent(
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)
            )
            audio.dispatchMediaKeyEvent(
                KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)
            )
        } catch (_: Exception) {
        }
    }

    fun isBedtimeNow(): Boolean {
        val now = Calendar.getInstance()
        val dayOfWeek = now.get(Calendar.DAY_OF_WEEK) - 1 // 0 = domingo
        val minutesNow = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)

        for (bedtime in Prefs.bedtimes()) {
            if (!bedtime.enabled) continue
            if (dayOfWeek !in bedtime.days) continue

            val start = parseMinutes(bedtime.start) ?: continue
            val end = parseMinutes(bedtime.end) ?: continue
            if (start == end) continue

            if (start < end) {
                if (minutesNow in start until end) return true
            } else {
                // cruza la medianoche, ej. 21:00 -> 07:00
                if (minutesNow >= start || minutesNow < end) return true
            }
        }
        return false
    }

    private fun parseMinutes(hhmm: String): Int? {
        val parts = hhmm.split(":")
        if (parts.size < 2) return null
        val hours = parts[0].trim().toIntOrNull() ?: return null
        val minutes = parts[1].trim().toIntOrNull() ?: return null
        if (hours !in 0..23 || minutes !in 0..59) return null
        return hours * 60 + minutes
    }
}
