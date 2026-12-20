package com.controlparental.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.controlparental.data.Prefs
import com.controlparental.data.SupabaseClient
import com.controlparental.ui.LockScreen
import com.controlparental.ui.TimeUpActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Servicio de accesibilidad que mira el paquete de las ventanas visibles para
 * aplicar limites de tiempo y horario de descanso.
 *
 * No guarda texto, mensajes ni contenido de la pantalla. Solo usa el nombre
 * del paquete y, para los dialogos de desinstalacion, busca palabras como
 * "desinstalar" en la ventana activa.
 */
class AppBlockAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var foregroundPackage = ""
    private var lastBlockedPackage = ""
    private var lastBlockedAt = 0L
    private var lastGuardAt = 0L
    private var lastLockShownAt = 0L
    private var lastPhoneShownAt = 0L
    private var lastWindowsCheckAt = 0L
    private var lastPipActionAt = 0L
    private var pipStep = 0
    private var lastFloatActionAt = 0L
    private var floatStep = 0
    private var lastRecentsGuardAt = 0L
    private var splitHomeAt = 0L
    private var stubbornPkg = ""
    private var stubbornSince = 0L

    // Latido de conexion: si el servicio en primer plano muere (Honor lo
    // cierra al optimizar), el servicio de accesibilidad sigue vivo y maniene
    // el telefono "En linea" y recibiendo el bloqueo.
    private val syncPoller = Executors.newSingleThreadExecutor()
    private val syncBusy = AtomicBoolean(false)
    private var lastHeartbeatAt = 0L

    // Ultimo recurso cuando una ventanita se niega a cerrarse: se abre la
    // pantalla de "Informacion de la app" y se pulsa "Forzar detencion".
    // Requiere accesibilidad (ya la tenemos) y no necesita root.
    private var forceStopPkg = ""
    private var forceStopUntil = 0L
    private var forceStopStepAt = 0L
    private var forceStopClicks = 0
    private val lastForceStopByPkg = HashMap<String, Long>()

    /**
     * Revisa aunque el nino no cambie de ventana. Cada 5 s si la app abierta
     * tiene limite, para cortar en cuanto se agota el tiempo; cada 20 s si no.
     */
    private val ticker = object : Runnable {
        override fun run() {
            if (isForceStopping()) {
                pollForceStop()
                handler.postDelayed(this, 700)
                return
            }
            UsageClock.tick()
            heartbeat()
            AppRules.enforceMediaLimit(this@AppBlockAccessibilityService)
            evaluateVisibleWindows()
            enforcePipBlocked()
            enforceFloatingBlocked()
            handler.postDelayed(this, tickDelay())
        }
    }

    private fun tickDelay(): Long {
        val limited = AppRules.limitMinutes(foregroundPackage) > 0 ||
            Prefs.limits().isNotEmpty()
        val phoneLimit = Prefs.phoneLimitMinutes > 0
        if (pipWindows().isNotEmpty() || floatingWindows().isNotEmpty()) return 1_000
        return if (limited || phoneLimit || Prefs.locked || AppRules.isBedtimeNow()) {
            5_000
        } else {
            20_000
        }
    }

    /**
     * Mantiene el telefono conectado aunque Honor haya cerrado el servicio en
     * primer plano. Se ejecuta desde el servicio de accesibilidad, que es el
     * que el sistema mantiene vivo para poder bloquear.
     */
    private fun heartbeat() {
        if (!Prefs.isConfigured || !Prefs.isPaired) return

        val now = System.currentTimeMillis()
        if (now - lastHeartbeatAt < 60_000) return
        lastHeartbeatAt = now

        // El servicio en primer plano no da senal desde hace 2 minutos:
        // probablemente Honor lo cerro. Volver a arrancarlo.
        if (now - Prefs.serviceAliveAt > 2 * 60_000) {
            try {
                ForegroundService.start(this)
            } catch (_: Exception) {
            }
        }

        // Si la ultima sincronizacion es vieja, consultar el panel ya.
        if (now - Prefs.lastSync < 90_000) return
        if (!syncBusy.compareAndSet(false, true)) return

        syncPoller.execute {
            try {
                val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                when (val result = SupabaseClient.sync(Prefs.deviceToken, day, emptyList())) {
                    is SupabaseClient.Result.Ok ->
                        SyncWorker.applyConfig(this, result.value)
                    is SupabaseClient.Result.Err -> Unit
                }
            } catch (_: Exception) {
            } finally {
                syncBusy.set(false)
            }
        }
    }

    /** El panel cambio algo: aplicarlo ya, sin esperar a la proxima ventana. */
    private val configReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (isForceStopping()) return
            evaluate(foregroundPackage)
            // El panel pudo bloquear o cambiar un limite con una ventanita
            // abierta: revisar tambien PiP/pantalla dividida sin esperar.
            lastWindowsCheckAt = 0
            evaluateVisibleWindows()
            enforcePipBlocked()
            AppRules.enforceMediaLimit(this@AppBlockAccessibilityService)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Prefs.accessibilitySeen = true
        UsageClock.init(this)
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
        handler.postDelayed(ticker, 2_000)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        // Mientras se cierra por la fuerza una ventanita, no se muestra la
        // pantalla de bloqueo encima de Ajustes: romperia la operacion.
        if (isForceStopping()) {
            pollForceStop()
            return
        }

        // Una ventana cambio de tamano, se abrio una ventanita flotante o
        // entro en modo imagen en imagen (PiP). Revisar todas las visibles.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            evaluateVisibleWindows()
            return
        }

        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isBlank()) return

        // Suma el tiempo de la app anterior y empieza a contar la nueva.
        UsageClock.tick(pkg)

        val cls = event.className?.toString().orEmpty()
        val text = event.text?.joinToString(" ")?.lowercase(Locale.ROOT).orEmpty()
        guardSettings(pkg, cls, text)

        foregroundPackage = pkg
        preventNewFloatingWindows(pkg, cls)
        evaluate(pkg)
    }

    /**
     * Ademas de la app en primer plano, mira las demas ventanas visibles:
     * pantalla dividida, ventanas flotantes y el modo imagen en imagen.
     * Antes una app que seguia visible en una ventanita se escapaba del
     * bloqueo porque solo se miraba el "cambio de ventana" principal.
     */
    private fun evaluateVisibleWindows() {
        if (isForceStopping()) return

        // Las animaciones de PiP y de pantalla dividida generan muchos
        // eventos: no hace falta revisar mas de dos veces por segundo.
        val now = System.currentTimeMillis()
        if (now - lastWindowsCheckAt < 500) return
        lastWindowsCheckAt = now

        val candidates = LinkedHashSet<String>()
        if (foregroundPackage.isNotBlank()) candidates.add(foregroundPackage)
        candidates.addAll(visiblePackages())

        val locked = Prefs.locked && !Prefs.inLockGrace
        val phoneLimited = AppRules.phoneLimitReached(this) && !Prefs.inPhoneGrace
        val bedtime = AppRules.isBedtimeNow()

        for (pkg in candidates) {
            if (pkg.isBlank()) continue
            if (pkg == packageName) continue
            if (pkg == "com.android.systemui" || pkg == "android") continue

            val hasLimit = AppRules.limitMinutes(pkg) > 0
            if (!locked && !phoneLimited && !bedtime && !hasLimit) continue
            evaluate(pkg)
        }

        enforcePipBlocked()
        enforceFloatingBlocked()
    }

    /**
     * Cierra la ventanita de imagen en imagen (PiP) cuando el telefono esta
     * bloqueado o la app ya agoto su tiempo. El PiP flota SIEMPRE encima de
     * cualquier pantalla, incluida la de bloqueo, asi que si no se cierra el
     * nino puede seguir viendo y tocando la app en miniatura.
     *
     * No hay API publica para cerrar el PiP de otra app: se usan los mismos
     * gestos que haria una persona (tocar para ver los controles, tocar la X
     * de la esquina, o arrastrarla hacia abajo).
     */
    private fun enforcePipBlocked() {
        val pips = pipWindows()
        if (pips.isEmpty()) {
            pipStep = 0
            return
        }

        val now = System.currentTimeMillis()
        if (now - lastPipActionAt < 700) return

        val globallyBlocked = globallyBlocked()
        val target = pips.firstOrNull { pip ->
            val pkg = packageOf(pip).ifBlank { foregroundPackage }
            if (pkg == packageName) return@firstOrNull false
            if (pkg.isNotBlank() && LockScreen.isAllowedWhileLocked(pkg)) return@firstOrNull false
            globallyBlocked || (pkg.isNotBlank() && shouldClosePip(pkg))
        } ?: return

        lastPipActionAt = now
        noteStubborn(packageOf(target).ifBlank { foregroundPackage })

        val bounds = Rect()
        try {
            target.getBoundsInScreen(bounds)
        } catch (_: Exception) {
            return
        }
        if (bounds.width() <= 0 || bounds.height() <= 0) return

        // 0: pedir a Android que cierre la ventana.
        // 1: un toque en el centro muestra los controles.
        // 2-3: tocar la X de la esquina superior derecha.
        // 4: arrastrar la ventanita hacia el borde inferior.
        val closeX = (bounds.right - dp(22)).coerceIn(bounds.left + dp(8), bounds.right - dp(4))
        val closeY = (bounds.top + dp(22)).coerceIn(bounds.top + dp(4), bounds.bottom - dp(4))
        when (pipStep % 5) {
            0 -> dismissWindow(target)
            1 -> tapAt(bounds.centerX(), bounds.centerY())
            2, 3 -> tapAt(closeX, closeY)
            else -> dragToBottom(bounds.centerX(), bounds.centerY())
        }
        pipStep++
    }

    private fun pipWindows(): List<AccessibilityWindowInfo> {
        val wins = try {
            windows
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        return wins.filter {
            try {
                it.isInPictureInPictureMode
            } catch (_: Exception) {
                false
            }
        }
    }

    /**
     * Tamano real de la pantalla. displayMetrics puede venir recortado por la
     * barra de navegacion; con esto una ventanita se mide contra la pantalla
     * completa (Honor WDY-LX3: 1612 x 720).
     */
    private fun realScreen(): Rect {
        val metrics = resources.displayMetrics
        var width = metrics.widthPixels
        var height = metrics.heightPixels

        val wm = try {
            getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
        } catch (_: Exception) {
            null
        }

        // El mayor de los dos: currentWindowMetrics suele dar la pantalla
        // completa, getRealSize tambien incluye las barras del sistema.
        try {
            if (wm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val b = wm.currentWindowMetrics.bounds
                    if (b.width() > 0 && b.height() > 0) {
                        width = maxOf(width, b.width())
                        height = maxOf(height, b.height())
                    }
                }
                @Suppress("DEPRECATION")
                val point = android.graphics.Point()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealSize(point)
                if (point.x > 0 && point.y > 0) {
                    width = maxOf(width, point.x)
                    height = maxOf(height, point.y)
                }
            }
        } catch (_: Exception) {
        }

        return Rect(0, 0, width, height)
    }

    /**
     * Ventanas flotantes de Honor/Huawei/Samsung: la app reducida a una
     * ventanita con barra arriba (Multiventana). No son PiP y tambien flotan
     * por encima del bloqueo. Solo se devuelven apps reducidas de verdad,
     * no la app a pantalla completa.
     */
    private fun floatingWindows(): List<AccessibilityWindowInfo> {
        val wins = try {
            windows
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        val screen = realScreen()
        return wins.filter { window ->
            try {
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) {
                    return@filter false
                }
                if (window.isInPictureInPictureMode) return@filter false

                val bounds = Rect()
                window.getBoundsInScreen(bounds)
                if (bounds.width() <= 0 || bounds.height() <= 0) return@filter false

                // Una ventanita ocupa menos ancho o menos alto que la pantalla
                // (ventana flotante o pantalla dividida). El 92/88 deja margen
                // para los bordes curvos y las barras del sistema.
                val reduced = bounds.width() < screen.width() * 92 / 100 ||
                    bounds.height() < screen.height() * 88 / 100
                reduced
            } catch (_: Exception) {
                false
            }
        }
    }

    /**
     * Cierra la ventanita flotante (Multiventana de Honor, ventana libre de
     * Samsung, etc.) cuando el telefono esta bloqueado o la app agoto su
     * tiempo. Tampoco hay API publica: se repiten los gestos que haria una
     * persona hasta que la ventana desaparece.
     */
    private fun enforceFloatingBlocked() {
        // Pantalla dividida: no se puede "cerrar" como una ventanita, pero
        // volver al inicio la deja en segundo plano y aparece el bloqueo.
        if (globallyBlocked() && isSplitScreen()) {
            val now = System.currentTimeMillis()
            if (now - splitHomeAt > 2500) {
                splitHomeAt = now
                performGlobalAction(GLOBAL_ACTION_HOME)
                LockScreen.show(this, Prefs.lockMessage)
            }
            return
        }

        val floats = floatingWindows()
        if (floats.isEmpty()) {
            floatStep = 0
            stubbornPkg = ""
            return
        }

        val now = System.currentTimeMillis()
        if (now - lastFloatActionAt < 700) return

        val globally = globallyBlocked()
        val target = floats.firstOrNull { window ->
            val pkg = packageOf(window).ifBlank { foregroundPackage }
            if (pkg == packageName) return@firstOrNull false
            if (pkg == "com.android.systemui" || pkg == "android") return@firstOrNull false
            if (pkg.isNotBlank() && LockScreen.isAllowedWhileLocked(pkg)) return@firstOrNull false
            globally || (pkg.isNotBlank() && shouldClosePip(pkg))
        } ?: return

        val targetPkg = packageOf(target).ifBlank { foregroundPackage }
        lastFloatActionAt = now
        AppRules.stopMediaPlayback(this)
        noteStubborn(targetPkg)

        val bounds = Rect()
        try {
            target.getBoundsInScreen(bounds)
        } catch (_: Exception) {
            return
        }
        if (bounds.width() <= 0 || bounds.height() <= 0) return

        // Honor/Huawei: la ventanita se cierra deslizando hacia arriba desde
        // la barrita de abajo, o pulsando X tras tocar la barra de arriba.
        // 0: tocar la barra superior para que salgan los controles.
        // 1-2: tocar la X (derecha o izquierda).
        // 3: deslizar hacia arriba desde la barra inferior (lo oficial).
        // 4: arrastrar la ventana al borde superior.
        // 5: atras.
        val barY = (bounds.top + dp(14)).coerceIn(bounds.top + dp(4), bounds.bottom - dp(4))
        val rightX = (bounds.right - dp(22)).coerceIn(bounds.left + dp(8), bounds.right - dp(4))
        val leftX = (bounds.left + dp(22)).coerceIn(bounds.left + dp(4), bounds.right - dp(8))
        when (floatStep % 6) {
            0 -> tapAt(bounds.centerX(), barY)
            1 -> tapAt(rightX, barY)
            2 -> tapAt(leftX, barY)
            3 -> swipeUpFromBottomBar(bounds)
            4 -> dragTo(bounds.centerX(), barY, bounds.centerX(), 1, 450)
            else -> performGlobalAction(GLOBAL_ACTION_BACK)
        }
        floatStep++
    }

    /** Desliza hacia arriba desde la barra inferior de la ventanita. */
    private fun swipeUpFromBottomBar(bounds: Rect) {
        val x = bounds.centerX()
        val startY = (bounds.bottom - dp(12)).coerceAtLeast(bounds.top + dp(30))
        val endY = (bounds.top - dp(80)).coerceAtLeast(0)
        dragTo(x, startY, x, endY, 320)
    }

    /** Dos apps ocupando media pantalla cada una = pantalla dividida. */
    private fun isSplitScreen(): Boolean {
        val wins = try {
            windows
        } catch (_: Exception) {
            null
        } ?: return false
        val screen = realScreen()
        var tall = 0
        for (window in wins) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            if (window.isInPictureInPictureMode) continue
            if (packageOf(window) == packageName) continue
            val bounds = Rect()
            try {
                window.getBoundsInScreen(bounds)
            } catch (_: Exception) {
                continue
            }
            if (bounds.width() >= screen.width() * 45 / 100 &&
                bounds.height() >= screen.height() * 40 / 100
            ) {
                tall++
            }
        }
        return tall >= 2
    }

    /**
     * Si la misma ventanita sigue ahi despues de varios intentos, se cierra
     * la app entera (Forzar detencion). Es la unica forma fiable de quitar
     * una ventana flotante que se dibuja por encima del bloqueo.
     */
    private fun noteStubborn(pkg: String) {
        if (pkg.isBlank()) return
        val now = System.currentTimeMillis()
        if (pkg != stubbornPkg) {
            stubbornPkg = pkg
            stubbornSince = now
            return
        }
        if (now - stubbornSince < 8_000) return
        stubbornSince = now
        requestForceStop(pkg)
    }

    private fun isForceStopping(): Boolean {
        if (forceStopPkg.isBlank()) return false
        if (System.currentTimeMillis() < forceStopUntil) return true
        endForceStop()
        return false
    }

    private fun requestForceStop(pkg: String) {
        if (pkg.isBlank() || pkg == packageName) return
        val lower = pkg.lowercase(Locale.ROOT)
        if (pkg == "android" || pkg == "com.android.systemui") return
        if (isSettings(lower)) return
        if (LockScreen.isAllowedWhileLocked(pkg)) return
        // Nunca cerrar el inicio, el instalador de permisos ni la tienda del
        // sistema: son piezas de Android y dejarian el telefono raro.
        if (lower.contains("launcher") ||
            lower.contains("permissioncontroller") ||
            lower.contains("packageinstaller") ||
            lower.contains("package.installer") ||
            lower.contains("systemmanager")
        ) {
            return
        }

        val launch = try {
            packageManager.getLaunchIntentForPackage(pkg)
        } catch (_: Exception) {
            null
        } ?: return

        val now = System.currentTimeMillis()
        if (now - (lastForceStopByPkg[pkg] ?: 0L) < 120_000) return
        lastForceStopByPkg[pkg] = now

        forceStopPkg = pkg
        forceStopUntil = now + 12_000
        forceStopStepAt = 0
        forceStopClicks = 0

        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$pkg")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
        } catch (_: Exception) {
            endForceStop()
        }
    }

    /** Pulsa "Forzar detencion" y luego "Aceptar" en la pantalla de Ajustes. */
    private fun pollForceStop() {
        if (forceStopPkg.isBlank()) return
        val now = System.currentTimeMillis()
        if (now >= forceStopUntil) {
            endForceStop()
            return
        }
        if (now - forceStopStepAt < 800) return
        forceStopStepAt = now

        val root = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        } ?: return

        try {
            if (forceStopClicks > 0 &&
                clickExact(root, listOf("aceptar", "ok"))
            ) {
                forceStopClicks = 0
                handler.postDelayed({ endForceStop() }, 900)
                return
            }

            val clicked = clickExact(
                root,
                listOf(
                    "forzar detención",
                    "forzar detencion",
                    "force stop",
                    "finalizar",
                    "detener",
                    "cerrar aplicación",
                    "cerrar aplicacion"
                )
            )
            if (clicked) {
                forceStopClicks++
                if (forceStopClicks >= 2) endForceStop()
            }
        } finally {
            try {
                root.recycle()
            } catch (_: Exception) {
            }
        }
    }

    private fun endForceStop() {
        val pkg = forceStopPkg
        forceStopPkg = ""
        forceStopClicks = 0
        forceStopUntil = 0L
        stubbornPkg = ""
        if (pkg.isBlank()) return
        handler.postDelayed({
            if (globallyBlocked()) {
                performGlobalAction(GLOBAL_ACTION_HOME)
                LockScreen.show(this, Prefs.lockMessage)
            }
        }, 500)
    }

    /** Pulsa el primer nodo con ese texto o descripcion exacta. */
    private fun clickExact(root: android.view.accessibility.AccessibilityNodeInfo, texts: List<String>): Boolean {
        var found: android.view.accessibility.AccessibilityNodeInfo? = null

        fun visit(node: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 30 || found != null) return
            val t = node.text?.toString()?.lowercase(Locale.ROOT)?.trim().orEmpty()
            val d = node.contentDescription?.toString()?.lowercase(Locale.ROOT)?.trim().orEmpty()
            if (texts.any { t == it || d == it }) {
                var clickable: android.view.accessibility.AccessibilityNodeInfo? = node
                var hops = 0
                while (clickable != null && hops < 4 && !clickable.isClickable) {
                    clickable = clickable.parent
                    hops++
                }
                if (clickable != null && clickable.isClickable) {
                    found = clickable
                    return
                }
            }
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }

        visit(root, 0)
        val node = found ?: return false
        return try {
            node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: Exception) {
            false
        } finally {
            try {
                node.recycle()
            } catch (_: Exception) {
            }
        }
    }

    private fun dismissWindow(window: AccessibilityWindowInfo): Boolean {
        val root = try {
            window.root
        } catch (_: Exception) {
            null
        } ?: return false
        return try {
            root.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_DISMISS)
        } catch (_: Exception) {
            false
        } finally {
            try {
                root.recycle()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Mientras el telefono este bloqueado, si el nino abre "Recientes" para
     * sacar una app en ventanita, se vuelve al inicio y se cierra ese menu.
     */
    private fun preventNewFloatingWindows(pkg: String, cls: String) {
        if (!globallyBlocked()) return
        val name = cls.lowercase(Locale.ROOT)
        val pkgLower = pkg.lowercase(Locale.ROOT)
        val recents = name.contains("recent") ||
            name.contains("overview") ||
            pkgLower.contains("recents")
        if (!recents) return

        val now = System.currentTimeMillis()
        if (now - lastRecentsGuardAt < 2000) return
        lastRecentsGuardAt = now
        performGlobalAction(GLOBAL_ACTION_HOME)
        LockScreen.show(this, Prefs.lockMessage)
    }

    private fun packageOf(window: AccessibilityWindowInfo): String {
        val root = try {
            window.root
        } catch (_: Exception) {
            null
        } ?: return ""
        return try {
            root.packageName?.toString().orEmpty()
        } finally {
            try {
                root.recycle()
            } catch (_: Exception) {
            }
        }
    }

    private fun globallyBlocked(): Boolean {
        if (Prefs.paused) return false
        if (Prefs.locked && !Prefs.inLockGrace) return true
        if (AppRules.phoneLimitReached(this) && !Prefs.inPhoneGrace) return true
        return AppRules.isBedtimeNow()
    }

    private fun shouldClosePip(pkg: String): Boolean {
        if (Prefs.paused) return false
        return AppRules.blockReason(this, pkg) != null
    }

    private fun tapAt(x: Int, y: Int) {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        dispatch(path, 80)
    }

    private fun dragToBottom(x: Int, y: Int) {
        dragTo(x, y, x, resources.displayMetrics.heightPixels, 450)
    }

    private fun dragTo(startX: Int, startY: Int, endX: Int, endY: Int, duration: Long) {
        val path = Path().apply {
            moveTo(startX.toFloat(), startY.toFloat())
            lineTo(endX.toFloat(), endY.toFloat())
        }
        dispatch(path, duration)
    }

    private fun dispatch(path: Path, duration: Long) {
        try {
            val stroke = GestureDescription.StrokeDescription(path, 0, duration)
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        } catch (_: Exception) {
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    /** Paquetes de todas las ventanas visibles (incluye PiP y pantalla dividida). */
    private fun visiblePackages(): List<String> {
        val result = LinkedHashSet<String>()
        val wins = try {
            windows
        } catch (_: Exception) {
            null
        } ?: return emptyList()

        for (window in wins) {
            val pip = try {
                window.isInPictureInPictureMode
            } catch (_: Exception) {
                false
            }
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION && !pip) continue

            val root = try {
                window.root
            } catch (_: Exception) {
                null
            } ?: continue

            try {
                root.packageName?.toString()?.takeIf { it.isNotBlank() }?.let { result.add(it) }
            } finally {
                try {
                    root.recycle()
                } catch (_: Exception) {
                }
            }
        }
        return result.toList()
    }

    /**
     * Impide que el nino llegue a las pantallas donde se desactiva el control
     * o desinstala la app. El padre puede pasar durante unos minutos despues
     * de escribir su PIN en la app (Prefs.inGrace).
     */
    private fun guardSettings(pkg: String, className: String, windowText: String) {
        if (!Prefs.isPaired) return
        if (isForceStopping()) return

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
            name.contains("multiwindow") ||
            name.contains("multiwin") ||
            name.contains("floatingwindow") ||
            name.contains("floating_window") ||
            name.contains("windowsettings") ||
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
            text.contains("multiventana") ||
            text.contains("multi-window") ||
            text.contains("multiwindow") ||
            text.contains("ventana flotante") ||
            text.contains("ventanas flotantes") ||
            text.contains("floating window") ||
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

    private fun isScreenOn(): Boolean {
        val power = getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return true
        return power.isInteractive
    }

    private fun isSettings(pkgLower: String): Boolean {
        return pkgLower == "com.android.settings" ||
            pkgLower == "com.android.settings.intelligence" ||
            pkgLower == "com.miui.securitycenter" ||
            pkgLower == "com.samsung.android.lool" ||
            pkgLower == "com.samsung.android.sm" ||
            pkgLower == "com.huawei.systemmanager" ||
            pkgLower == "com.hihonor.systemmanager" ||
            pkgLower == "com.hihonor.android.systemmanager" ||
            pkgLower == "com.honor.systemmanager" ||
            pkgLower == "com.hihonor.settings" ||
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
        if (isForceStopping()) return

        // Si el panel ya desbloqueo (o se acabo el tiempo total), cerramos la
        // pantalla de bloqueo aunque el evento venga de nuestra propia app.
        val phoneLimited = AppRules.phoneLimitReached(this)
        if (!Prefs.locked && !phoneLimited) LockScreen.hide()

        if (pkg == packageName) return          // deja usar esta app
        if (pkg == "com.android.systemui") return

        // Con la pantalla apagada no se abre ninguna pantalla: eso encenderia
        // el telefono. El audio se corta desde el vigilante de segundo plano.
        if (!isScreenOn()) {
            if (Prefs.locked || phoneLimited ||
                AppRules.blockReason(this, pkg) != null
            ) {
                AppRules.stopMediaPlayback(this)
            }
            return
        }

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
                    AppRules.stopMediaPlayback(this)
                    if (!LockScreen.isVisible()) LockScreen.show(this, Prefs.lockMessage)
                }
                return
            }
        }

        // Se agoto el tiempo total de pantalla del dia (ej. 2 horas).
        if (phoneLimited) {
            if (Prefs.inPhoneGrace) {
                LockScreen.hide()
            } else if (LockScreen.isAllowedWhileLocked(pkg)) {
                LockScreen.hide()
                return
            } else {
                val now = System.currentTimeMillis()
                if (now - lastPhoneShownAt > 1000) {
                    lastPhoneShownAt = now
                    AppRules.stopMediaPlayback(this)
                    if (!LockScreen.isVisible()) {
                        LockScreen.show(this, AppRules.phoneLimitMessage())
                    }
                }
                return
            }
        }

        val reason = AppRules.blockReason(this, pkg) ?: return

        val now = System.currentTimeMillis()
        if (pkg == lastBlockedPackage && now - lastBlockedAt < 1500) return
        lastBlockedPackage = pkg
        lastBlockedAt = now

        // Pantalla completa explicando por que no puede seguir. Si Android no
        // deja abrirla, al menos se vuelve al inicio.
        AppRules.stopMediaPlayback(this)
        if (!TimeUpActivity.isShowing(pkg)) {
            if (!TimeUpActivity.show(this, pkg, reason)) {
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
            toast(reason)
        }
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
        try {
            syncPoller.shutdownNow()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
