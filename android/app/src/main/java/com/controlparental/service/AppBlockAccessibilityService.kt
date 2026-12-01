package com.controlparental.service

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.controlparental.data.Prefs
import java.util.Calendar
import java.util.Locale

/**
 * Servicio de accesibilidad que SOLO mira el paquete de la app en primer plano
 * para aplicar limites de tiempo y horario de descanso.
 *
 * No lee texto, ni mensajes, ni contenido de la pantalla
 * (canRetrieveWindowContent = false en accessibility_service_config.xml).
 */
class AppBlockAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var foregroundPackage = ""
    private var lastBlockedPackage = ""
    private var lastBlockedAt = 0L
    private var lastGuardAt = 0L
    private val usageCache = mutableMapOf<String, Pair<Long, Long>>()

    /** Revisa cada 15 s aunque el nino no cambie de ventana. */
    private val ticker = object : Runnable {
        override fun run() {
            evaluate(foregroundPackage)
            handler.postDelayed(this, 15_000)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Prefs.accessibilitySeen = true
        SyncWorker.enqueuePeriodic(this)
        SyncWorker.enqueueNow(this)
        toast("Bloqueo parental activo")
        handler.postDelayed(ticker, 15_000)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isBlank()) return

        val cls = event.className?.toString().orEmpty()
        val text = event.text?.joinToString(" ")?.lowercase(Locale.ROOT).orEmpty()
        guardSettings(pkg, cls, text)

        foregroundPackage = pkg
        evaluate(pkg)
    }

    /**
     * Impide que el nino llegue a las pantallas donde se desactiva el control
     * o desinstala la app. El padre puede pasar durante unos minutos despues
     * de escribir su PIN en la app (Prefs.inGrace).
     */
    private fun guardSettings(pkg: String, className: String, windowText: String) {
        if (!Prefs.isPaired || Prefs.inGrace) return

        val name = className.lowercase(Locale.ROOT)
        val pkgLower = pkg.lowercase(Locale.ROOT)
        val text = windowText.lowercase(Locale.ROOT)

        val guarded = when {
            // Pantallas sensibles dentro de Ajustes (AOSP + fabricantes).
            // SubSettings/SpaActivity son contenedores genericos en Android moderno;
            // los bloqueamos porque ahi viven App info, Accesibilidad, Device Admin, etc.
            isSettings(pkgLower) -> name.contains("accessibility") ||
                name.contains("usageaccess") ||
                name.contains("deviceadmin") ||
                name.contains("device_admin") ||
                name.contains("appinfo") ||
                name.contains("applicationdetail") ||
                name.contains("installedapp") ||
                name.contains("manageapplication") ||
                name.contains("specialappaccess") ||
                name.contains("uninstall") ||
                name.contains("force.stop") ||
                name.contains("forcestop") ||
                name.contains("subsettings") ||
                name.contains("spaactivity") ||
                name.endsWith(".settings\$appinfo") ||
                text.contains("control parental") ||
                text.contains("desinstalar") ||
                text.contains("uninstall") ||
                text.contains("forzar detención") ||
                text.contains("force stop") ||
                text.contains("administrador de dispositivo") ||
                text.contains("device admin")

            // Bloquear desinstalacion; permitir instalacion (p.ej. auto-actualizacion).
            pkgLower.contains("packageinstaller") ||
                pkgLower.contains("package.installer") -> {
                name.contains("uninstall") || name.contains("delete") || name.contains("remove") ||
                    text.contains("desinstalar") || text.contains("uninstall")
            }

            pkgLower == "com.google.android.packageinstaller.uninstaller" -> true

            else -> false
        }

        if (!guarded) return

        val now = System.currentTimeMillis()
        if (now - lastGuardAt < 3000) return
        lastGuardAt = now

        performGlobalAction(GLOBAL_ACTION_HOME)
        toast("Ajustes protegidos. Pídele el PIN a tu padre o madre.")
    }

    private fun isSettings(pkgLower: String): Boolean {
        return pkgLower == "com.android.settings" ||
            pkgLower == "com.android.settings.intelligence" ||
            pkgLower == "com.miui.securitycenter" ||
            pkgLower == "com.samsung.android.lool" ||
            pkgLower.endsWith(".settings")
    }

    private fun evaluate(pkg: String) {
        if (pkg.isBlank()) return
        if (pkg == packageName) return          // deja usar esta app
        if (pkg == "com.android.systemui") return

        val reason = blockReason(pkg) ?: return

        val now = System.currentTimeMillis()
        if (pkg == lastBlockedPackage && now - lastBlockedAt < 4000) return
        lastBlockedPackage = pkg
        lastBlockedAt = now

        performGlobalAction(GLOBAL_ACTION_HOME)
        toast(reason)
    }

    private fun blockReason(pkg: String): String? {
        if (Prefs.paused) return "El teléfono está en pausa"

        if (isBedtimeNow()) return "Es hora de descansar"

        val limit = Prefs.limits()[pkg] ?: return null
        if (limit <= 0) return null

        if (usageSeconds(pkg) >= limit * 60L) {
            val label = UsageTracker.labelFor(this, pkg)
            return "Se acabó el tiempo de $label por hoy"
        }
        return null
    }

    private fun usageSeconds(pkg: String): Long {
        val now = System.currentTimeMillis()
        val cached = usageCache[pkg]
        if (cached != null && now - cached.first < 10_000) return cached.second
        val value = UsageTracker.usageFor(this, pkg)
        usageCache[pkg] = now to value
        return value
    }

    private fun isBedtimeNow(): Boolean {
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

    private fun toast(message: String) {
        handler.post { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        super.onDestroy()
    }
}
