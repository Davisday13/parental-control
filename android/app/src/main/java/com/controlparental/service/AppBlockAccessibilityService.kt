package com.controlparental.service

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.controlparental.data.Prefs
import com.controlparental.ui.LockScreen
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
    private var lastLockShownAt = 0L
    private val usageCache = mutableMapOf<String, Pair<Long, Long>>()

    /** Revisa cada 15 s aunque el nino no cambie de ventana. */
    private val ticker = object : Runnable {
        override fun run() {
            evaluate(foregroundPackage)
            handler.postDelayed(this, 15_000)
        }
    }

    /** El panel cambio algo: aplicarlo ya, sin esperar a la proxima ventana. */
    private val configReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            evaluate(foregroundPackage)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Prefs.accessibilitySeen = true
        try {
            ContextCompat.registerReceiver(
                this,
                configReceiver,
                IntentFilter(SyncWorker.ACTION_CONFIG_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: Exception) {
        }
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
        if (!Prefs.isPaired) return

        val name = className.lowercase(Locale.ROOT)
        val pkgLower = pkg.lowercase(Locale.ROOT)
        val text = windowText.lowercase(Locale.ROOT)

        // Pantallas que el padre necesita tocar justo despues de poner su PIN.
        val parentScreen = name.contains("accessibility") ||
            name.contains("usageaccess") ||
            name.contains("deviceadmin") ||
            name.contains("device_admin") ||
            name.contains("development") ||
            name.contains("applicationsettings") ||
            name.contains("reset") ||
            name.contains("factory")

        // Pantallas de nuestra propia app: nunca se permiten, ni con PIN.
        val ourAppScreen = name.contains("appinfo") ||
            name.contains("applicationdetail") ||
            name.contains("installedapp") ||
            name.contains("uninstall") ||
            name.contains("forcestop") ||
            name.contains("force.stop")

        // El padre ya escribio su PIN en la app (o pulso un boton de permisos).
        // Durante unos minutos puede moverse por Ajustes para conceder acceso
        // al uso, accesibilidad, bateria, administrador o instalar apps.
        // Info de nuestra app y desinstalar siguen cerrados.
        if ((Prefs.inGrace || Prefs.inSettingsPass) && !ourAppScreen &&
            !windowHasOurAppAndDanger()
        ) {
            return
        }

        val dangerTitle = text.contains("desinstalar") ||
            text.contains("uninstall") ||
            text.contains("forzar detención") ||
            text.contains("forzar detencion") ||
            text.contains("force stop") ||
            text.contains("información de la app") ||
            text.contains("informacion de la app") ||
            text.contains("app info") ||
            text.contains("administrador de dispositivo") ||
            text.contains("device admin") ||
            text.contains("restablecer") ||
            text.contains("factory reset") ||
            text.contains("borrar todos los datos") ||
            text.contains("erase all data") ||
            text.contains("depuración usb") ||
            text.contains("depuracion usb") ||
            text.contains("usb debugging") ||
            text.contains("opciones de desarrollador") ||
            text.contains("developer options")

        // SubSettings/SpaActivity son contenedores genericos en Android moderno:
        // ahi viven Info de la app, Accesibilidad, Administradores, etc.
        val genericSettings = name.contains("subsettings") || name.contains("spaactivity")

        val guardedInSettings = parentScreen ||
            genericSettings ||
            dangerTitle ||
            name.contains("appinfo") ||
            name.contains("applicationdetail") ||
            name.contains("installedapp") ||
            name.contains("manageapplication") ||
            name.contains("specialappaccess") ||
            name.contains("uninstall") ||
            name.contains("force.stop") ||
            name.contains("forcestop")

        val guarded = when {
            isSettings(pkgLower) -> guardedInSettings || windowHasOurAppAndDanger()

            // Instalador/desinstalador: permitir instalar, bloquear desinstalar.
            pkgLower.contains("packageinstaller") ||
                pkgLower.contains("package.installer") ->
                name.contains("uninstall") || name.contains("delete") ||
                    dangerTitle

            // Dialogos de desinstalacion del lanzador o de tiendas.
            pkgLower.contains("launcher") ||
                pkgLower.contains("play.store") ||
                pkgLower.contains("vending") -> windowHasOurAppAndDanger()

            else -> false
        }

        if (!guarded) return

        val now = System.currentTimeMillis()
        if (now - lastGuardAt < 3000) return
        lastGuardAt = now

        performGlobalAction(GLOBAL_ACTION_HOME)
        toast("Ajustes protegidos. Pídele el PIN a tu padre o madre.")
    }

    /**
     * Busca en la ventana activa nuestro nombre y una palabra de desinstalacion.
     * Solo se usa para dialogos del lanzador/tienda; no se guarda nada.
     */
    private fun windowHasOurAppAndDanger(): Boolean {
        val root = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        } ?: return false

        var sawName = false
        var sawDanger = false

        fun visit(node: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 30 || (sawName && sawDanger)) return
            val t = node.text?.toString()?.lowercase(Locale.ROOT).orEmpty()
            val d = node.contentDescription?.toString()?.lowercase(Locale.ROOT).orEmpty()
            for (value in listOf(t, d)) {
                if (value.contains("control parental")) sawName = true
                if (value.contains("desinstalar") || value.contains("uninstall")) sawDanger = true
            }
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }

        return try {
            visit(root, 0)
            sawName && sawDanger
        } finally {
            try {
                root.recycle()
            } catch (_: Exception) {
            }
        }
    }

    private fun isSettings(pkgLower: String): Boolean {
        return pkgLower == "com.android.settings" ||
            pkgLower == "com.android.settings.intelligence" ||
            pkgLower == "com.miui.securitycenter" ||
            pkgLower == "com.samsung.android.lool" ||
            pkgLower == "com.samsung.android.sm" ||
            pkgLower == "com.huawei.systemmanager" ||
            pkgLower == "com.coloros.safecenter" ||
            pkgLower == "com.oplus.safecenter" ||
            pkgLower == "com.oplus.battery" ||
            pkgLower == "com.vivo.permissionmanager" ||
            pkgLower == "com.iqoo.secure" ||
            pkgLower == "com.motorola.security" ||
            pkgLower == "com.motorola.motocare" ||
            pkgLower == "com.google.android.apps.security.securitycenter" ||
            pkgLower == "com.transsion.phonemaster" ||
            pkgLower == "com.asus.mobilemanager" ||
            pkgLower == "com.lenovo.security" ||
            pkgLower == "com.zte.security" ||
            pkgLower.endsWith(".settings") ||
            pkgLower.endsWith(".securitycenter") ||
            pkgLower.endsWith(".safecenter")
    }

    private fun evaluate(pkg: String) {
        if (pkg.isBlank()) return

        // Si el panel ya desbloqueo, cerramos la pantalla de bloqueo aunque
        // el evento venga de nuestra propia app o del sistema.
        if (!Prefs.locked) LockScreen.hide()

        if (pkg == packageName) return          // deja usar esta app
        if (pkg == "com.android.systemui") return

        // Bloqueo total pedido por el padre desde el panel.
        if (Prefs.locked) {
            if (Prefs.inLockGrace) {
                LockScreen.hide()
            } else if (LockScreen.isAllowedWhileLocked(pkg)) {
                LockScreen.hide()
                return
            } else {
                val now = System.currentTimeMillis()
                if (now - lastLockShownAt > 1000) {
                    lastLockShownAt = now
                    LockScreen.show(this, Prefs.lockMessage)
                }
                return
            }
        }

        val reason = blockReason(pkg) ?: return

        val now = System.currentTimeMillis()
        if (pkg == lastBlockedPackage && now - lastBlockedAt < 4000) return
        lastBlockedPackage = pkg
        lastBlockedAt = now

        performGlobalAction(GLOBAL_ACTION_HOME)
        toast(reason)
    }

    private fun blockReason(pkg: String): String? {
        // "Pausar" en el panel = control suspendido: no limites ni horarios.
        // El bloqueo total es otro boton distinto.
        if (Prefs.paused) return null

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
        try {
            unregisterReceiver(configReceiver)
        } catch (_: Exception) {
        }
        handler.removeCallbacks(ticker)
        super.onDestroy()
    }
}
