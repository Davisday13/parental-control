package com.controlparental.service

import android.content.Context
import com.controlparental.data.Prefs
import java.util.Calendar

/**
 * Reglas de tiempo: cuanto se puede usar cada app y si ahora mismo esta
 * bloqueada. Se usa desde el servicio de accesibilidad y desde la pantalla
 * de "se acabo el tiempo".
 */
object AppRules {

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
