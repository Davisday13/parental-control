package com.controlparental.ui

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.controlparental.R
import com.controlparental.data.Prefs
import com.controlparental.data.SupabaseClient
import com.controlparental.data.UpdateChecker
import com.controlparental.receiver.ParentalDeviceAdminReceiver
import com.controlparental.service.AppRules
import com.controlparental.service.ForegroundService
import com.controlparental.service.KeepAlive
import com.controlparental.service.SyncWorker
import com.controlparental.service.UsageClock
import com.controlparental.service.UsageTracker
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var setupGroup: LinearLayout
    private lateinit var pairGroup: LinearLayout
    private lateinit var mainGroup: LinearLayout
    private lateinit var urlInput: EditText
    private lateinit var keyInput: EditText
    private lateinit var codeInput: EditText
    private lateinit var nameInput: EditText
    private lateinit var saveSetupButton: Button
    private lateinit var pairButton: Button
    private lateinit var syncButton: Button
    private lateinit var usageAccessButton: Button
    private lateinit var accessibilityButton: Button
    private lateinit var batteryButton: Button
    private lateinit var deviceAdminButton: Button
    private lateinit var changePinButton: Button
    private lateinit var updateButton: Button
    private lateinit var unpairButton: Button
    private lateinit var deviceNameText: TextView
    private lateinit var syncText: TextView
    private lateinit var usageContainer: LinearLayout

    /** Actualización pendiente de permiso de instalación. */
    private var pendingUpdate: UpdateChecker.Info? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        setContentView(R.layout.activity_main)

        // Si el telefono ya estaba vinculado y Honor cerro la app/servicio,
        // al abrirla se reactiva todo y se vuelve a programar el despertador.
        if (Prefs.isPaired) {
            KeepAlive.schedule(this)
            try {
                ForegroundService.start(this)
            } catch (_: Exception) {
            }
            SyncWorker.enqueueNow(this)
        }

        bindViews()
        ensureDeviceUid()
        setupListeners()
        refreshUi()
        requestNotificationPermission()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()

        // Si el padre fue a conceder "instalar apps desconocidas", seguimos solos.
        val pending = pendingUpdate
        if (pending != null) {
            if (UpdateChecker.canInstall(this)) {
                startUpdate(pending)
            }
        } else {
            checkForUpdates(manual = false)
        }
    }

    private fun bindViews() {
        statusText = findViewById(R.id.statusText)
        setupGroup = findViewById(R.id.setupGroup)
        pairGroup = findViewById(R.id.pairGroup)
        mainGroup = findViewById(R.id.mainGroup)
        urlInput = findViewById(R.id.urlInput)
        keyInput = findViewById(R.id.keyInput)
        codeInput = findViewById(R.id.codeInput)
        nameInput = findViewById(R.id.nameInput)
        saveSetupButton = findViewById(R.id.saveSetupButton)
        pairButton = findViewById(R.id.pairButton)
        syncButton = findViewById(R.id.syncButton)
        usageAccessButton = findViewById(R.id.usageAccessButton)
        accessibilityButton = findViewById(R.id.accessibilityButton)
        batteryButton = findViewById(R.id.batteryButton)
        deviceAdminButton = findViewById(R.id.deviceAdminButton)
        changePinButton = findViewById(R.id.changePinButton)
        updateButton = findViewById(R.id.updateButton)
        unpairButton = findViewById(R.id.unpairButton)
        deviceNameText = findViewById(R.id.deviceNameText)
        syncText = findViewById(R.id.syncText)
        usageContainer = findViewById(R.id.usageContainer)
    }

    private fun setupListeners() {
        saveSetupButton.setOnClickListener {
            requireParent(allowGrace = false) { saveSetup() }
        }

        pairButton.setOnClickListener { pairDevice() }

        syncButton.setOnClickListener {
            SyncWorker.enqueueNow(this)
            toast("Sincronizando…")
            refreshUi()
        }

        usageAccessButton.setOnClickListener {
            requireParent {
                Prefs.grantSettingsPass(180)
                try {
                    startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                } catch (_: Exception) {
                    toast("Abre Ajustes > Uso de datos de apps")
                }
            }
        }

        accessibilityButton.setOnClickListener {
            requireParent {
                Prefs.grantSettingsPass(180)
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Exception) {
                    toast("Abre Ajustes > Accesibilidad")
                }
            }
        }

        batteryButton.setOnClickListener {
            requireParent {
                Prefs.grantSettingsPass(180)
                val intent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
                try {
                    startActivity(intent)
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
        }

        deviceAdminButton.setOnClickListener {
            if (isAdminActive()) {
                toast("La protección ya está activa")
            } else {
                requireParent {
                    Prefs.grantSettingsPass(180)
                    requestAdmin()
                }
            }
        }

        changePinButton.setOnClickListener {
            requireParent(allowGrace = false) {
                promptCreatePin("Cambiar PIN de padre") { }
            }
        }

        updateButton.setOnClickListener {
            checkForUpdates(manual = true)
        }

        unpairButton.setOnClickListener {
            requireParent(allowGrace = false) {
                AlertDialog.Builder(this)
                    .setTitle("Desvincular")
                    .setMessage("El teléfono dejará de enviar uso y de recibir límites. ¿Continuar?")
                    .setNegativeButton("Cancelar", null)
                    .setPositiveButton("Desvincular") { _, _ ->
                        Prefs.clearPairing()
                        ForegroundService.stop(this)
                        refreshUi()
                    }
                    .show()
            }
        }
    }

    private fun saveSetup() {
        val url = urlInput.text.toString().trim()
        val key = keyInput.text.toString().trim()
        if (!url.startsWith("http") || key.isBlank()) {
            toast("Escribe la URL y la anon key de Supabase")
            return
        }
        Prefs.supabaseUrl = url
        Prefs.anonKey = key
        toast("Conexión guardada")
        refreshUi()
    }

    private fun pairDevice() {
        val code = codeInput.text.toString().trim()
        val name = nameInput.text.toString().trim()
        if (code.length < 6) {
            toast("El código debe tener al menos 6 caracteres")
            return
        }

        pairButton.isEnabled = false
        statusText.text = "Emparejando…"

        val token = randomHex(32)
        thread {
            val result = SupabaseClient.pair(
                code = code,
                deviceUid = Prefs.deviceUid,
                name = name.ifBlank { "Teléfono" },
                token = token
            )
            runOnUiThread {
                pairButton.isEnabled = true
                when (result) {
                    is SupabaseClient.Result.Ok -> {
                        Prefs.deviceToken = token
                        Prefs.deviceId = result.value.deviceId
                        Prefs.deviceName = result.value.name
                        SyncWorker.enqueueNow(this)
                        try {
                            ForegroundService.start(this)
                        } catch (_: Exception) {
                        }
                        toast("Teléfono vinculado")
                        refreshUi()
                        if (!Prefs.hasPin) {
                            promptCreatePin("Crea un PIN de padre") { offerAdmin() }
                        } else {
                            offerAdmin()
                        }
                    }
                    is SupabaseClient.Result.Err -> {
                        statusText.text = "No se pudo emparejar: ${friendlyError(result.message)}"
                    }
                }
            }
        }
    }

    private fun refreshUi() {
        setupGroup.visibility = if (Prefs.isConfigured) View.GONE else View.VISIBLE
        pairGroup.visibility =
            if (Prefs.isConfigured && !Prefs.isPaired) View.VISIBLE else View.GONE
        mainGroup.visibility = if (Prefs.isPaired) View.VISIBLE else View.GONE

        if (urlInput.text.isBlank() && Prefs.isConfigured) urlInput.setText(Prefs.supabaseUrl)
        if (keyInput.text.isBlank() && Prefs.isConfigured) keyInput.setText(Prefs.anonKey)

        statusText.text = when {
            !Prefs.isConfigured -> "Configura la conexión con tu proyecto Supabase."
            !Prefs.isPaired -> "Escribe el código que generó el panel del padre."
            else -> "Teléfono vinculado. Control de uso activo."
        }

        if (Prefs.isPaired) {
            deviceNameText.text = Prefs.deviceName.ifBlank { "Teléfono vinculado" }

            val parts = mutableListOf<String>()
            if (Prefs.lastSync > 0) {
                val fmt = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())
                parts.add("Última sincronización: ${fmt.format(Date(Prefs.lastSync))}")
                if (System.currentTimeMillis() - Prefs.lastSync > 20 * 60_000L) {
                    parts.add("⚠ Sin conexión con el panel desde hace más de 20 min. Abre la app o revisa Inicio de apps / batería.")
                }
            } else {
                parts.add("Aún sin sincronizar")
            }
            val power = getSystemService(PowerManager::class.java)
            if (power != null && !power.isIgnoringBatteryOptimizations(packageName)) {
                parts.add("⚠ Batería: pulsa 'Batería sin restricciones' y elige Sin restricciones")
            }
            if (!UsageTracker.hasUsageAccess(this)) {
                parts.add("⚠ Falta permiso de uso de apps (opcional: mejora las estadísticas)")
            }
            val activeLimits = Prefs.limits().size
            if (activeLimits > 0) {
                parts.add("⏱ Límites activos: $activeLimits app(s)")
            }
            if (Prefs.phoneLimitMinutes > 0) {
                val total = AppRules.totalUsageSeconds(this)
                val reached = total >= Prefs.phoneLimitMinutes * 60L
                parts.add(
                    if (reached) {
                        "⛔ Tiempo de uso agotado hoy (${formatDuration(total)} de ${Prefs.phoneLimitMinutes} min)"
                    } else {
                        "⏳ Uso de hoy: ${formatDuration(total)} de ${Prefs.phoneLimitMinutes} min"
                    }
                )
            }
            if (!isAccessibilityEnabled()) {
                parts.add("⚠ Falta activar el bloqueo por accesibilidad")
            }
            if (!isAdminActive()) {
                parts.add("⚠ Falta activar la protección (anti-desinstalación)")
            } else {
                parts.add("🛡 Protección activa: no se puede desinstalar sin PIN")
            }
            if (!Prefs.hasPin) {
                parts.add("⚠ Sin PIN de padre: cualquiera puede desvincular")
            }
            if (Prefs.paused) {
                parts.add("⏸ El padre puso el teléfono en pausa")
            }
            if (Prefs.locked) {
                parts.add("🔒 El padre bloqueó el teléfono")
            }
            syncText.text = parts.joinToString("\n")

            deviceAdminButton.text =
                if (isAdminActive()) "Protección activa ✓" else "Activar protección (anti-desinstalación)"
            deviceAdminButton.isEnabled = !isAdminActive()

            renderUsage()
        }
    }

    private fun renderUsage() {
        usageContainer.removeAllViews()

        val usage = LinkedHashMap(UsageTracker.usageToday(this))
        for ((pkg, seconds) in UsageClock.all(this)) {
            if (!UsageTracker.isGameOrInternet(this, pkg)) continue
            if (seconds > (usage[pkg] ?: 0L)) usage[pkg] = seconds
        }

        // 1) Apps con limite: lo primero, para ver de un vistazo cuanto queda.
        val limits = Prefs.limits()
        if (limits.isNotEmpty()) {
            addSectionTitle("Límites de hoy")
            for (pkg in limits.keys.sortedBy { UsageTracker.labelFor(this, it).lowercase(Locale.ROOT) }) {
                val minutes = limits[pkg] ?: continue
                val usedSeconds = usage[pkg] ?: 0L
                val usedMinutes = usedSeconds / 60
                val left = (minutes - usedMinutes).coerceAtLeast(0)
                val blocked = usedSeconds >= minutes * 60L
                val label = UsageTracker.labelFor(this, pkg)

                val tv = TextView(this)
                tv.text = if (blocked) {
                    "$label — $usedMinutes de $minutes min · bloqueada"
                } else {
                    "$label — $usedMinutes de $minutes min · faltan $left min"
                }
                tv.setTextColor(
                    ContextCompat.getColor(this, if (blocked) R.color.danger else R.color.text_primary)
                )
                tv.textSize = 14f
                tv.setPadding(0, 8, 0, 8)
                usageContainer.addView(tv)
            }
        }

        // 2) El resto, de mas a menos uso.
        val top = usage.entries
            .filter { it.key !in limits }
            .sortedByDescending { it.value }
            .take(8)

        if (top.isNotEmpty()) {
            addSectionTitle("Lo más usado hoy")
            for ((pkg, seconds) in top) {
                val label = UsageTracker.labelFor(this, pkg)
                val tv = TextView(this)
                tv.text = "$label — ${formatDuration(seconds)}"
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                tv.textSize = 14f
                tv.setPadding(0, 8, 0, 8)
                usageContainer.addView(tv)
            }
        }

        if (limits.isEmpty() && top.isEmpty()) {
            val tv = TextView(this)
            tv.text = "Sin datos todavía. Pide al panel que ponga un límite y usa la app un rato."
            tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            usageContainer.addView(tv)
        }
    }

    private fun addSectionTitle(text: String) {
        val tv = TextView(this)
        tv.text = text
        tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        tv.textSize = 12f
        tv.setTypeface(null, Typeface.BOLD)
        tv.setPadding(0, 14, 0, 4)
        usageContainer.addView(tv)
    }

    private fun formatDuration(seconds: Long): String {
        val minutes = seconds / 60
        return if (minutes < 60) {
            "$minutes min"
        } else {
            "${minutes / 60} h ${minutes % 60} min"
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.contains(packageName)
    }

    private fun ensureDeviceUid() {
        if (Prefs.deviceUid.isBlank()) {
            Prefs.deviceUid = randomHex(16)
        }
    }

    private fun randomHex(bytes: Int): String {
        val buffer = ByteArray(bytes)
        SecureRandom().nextBytes(buffer)
        return buffer.joinToString("") { "%02x".format(it) }
    }

    private fun friendlyError(message: String): String = when {
        message.contains("invalid_code") -> "código incorrecto o vencido"
        message.contains("invalid_token") -> "token inválido"
        message.contains("unauthorized") -> "token no autorizado"
        else -> message
    }

    /* ---------- PIN y proteccion ---------- */

    private fun adminComponent() = ComponentName(this, ParentalDeviceAdminReceiver::class.java)

    private fun isAdminActive(): Boolean {
        val dpm = getSystemService(DevicePolicyManager::class.java) ?: return false
        return dpm.isAdminActive(adminComponent())
    }

    private fun requestAdmin() {
        if (isAdminActive()) {
            toast("La protección ya está activa")
            refreshUi()
            return
        }
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent())
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Impide que la app se desinstale o se fuerce su detención. Es visible y se puede quitar con tu PIN."
            )
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            toast("Abre Ajustes > Seguridad > Administradores del dispositivo")
        }
    }

    private fun offerAdmin() {
        if (isAdminActive()) return
        AlertDialog.Builder(this)
            .setTitle("Protege la app")
            .setMessage(
                "Activa la protección para que tu hijo no pueda desinstalar ni " +
                    "desactivar el control parental sin tu PIN."
            )
            .setNegativeButton("Después", null)
            .setPositiveButton("Activar") { _, _ -> requestAdmin() }
            .show()
    }

    /** Pide el PIN del padre (o lo crea la primera vez) antes de una accion sensible. */
    private fun requireParent(allowGrace: Boolean = true, action: () -> Unit) {
        if (allowGrace && Prefs.inGrace) {
            action()
            return
        }
        if (!Prefs.hasPin) {
            promptCreatePin("Crea un PIN de padre") { action() }
            return
        }

        val input = pinField("PIN de padre")
        val dialog = AlertDialog.Builder(this)
            .setTitle("PIN de padre")
            .setMessage("Solo el padre o la madre puede hacer esto.")
            .setView(input)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Aceptar", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (Prefs.checkPin(input.text.toString())) {
                    Prefs.grantGrace(10)
                    dialog.dismiss()
                    action()
                } else {
                    input.error = "PIN incorrecto"
                    input.text?.clear()
                }
            }
        }
        dialog.show()
    }

    private fun promptCreatePin(title: String, onDone: () -> Unit) {
        val input = pinField("4 a 6 dígitos")
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(
                "Con este PIN podrás desvincular el teléfono o cambiar ajustes. " +
                    "Tu hijo no lo sabrá."
            )
            .setView(input)
            .setCancelable(false)
            .setNegativeButton("Ahora no", null)
            .setPositiveButton("Guardar", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pin = input.text.toString().trim()
                if (pin.length !in 4..6 || pin.toIntOrNull() == null) {
                    input.error = "Debe tener de 4 a 6 dígitos"
                    return@setOnClickListener
                }
                Prefs.setPin(pin)
                Prefs.grantGrace(5)
                toast("PIN guardado")
                dialog.dismiss()
                onDone()
            }
        }
        dialog.show()
    }

    private fun pinField(hintText: String) = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        hint = hintText
        setPadding(48, 24, 48, 24)
    }

    /* ---------- actualizaciones ---------- */

    private fun checkForUpdates(manual: Boolean) {
        if (Prefs.updateUrl.isBlank()) return

        val now = System.currentTimeMillis()
        if (!manual && now - Prefs.lastUpdateCheck < 12 * 60 * 60 * 1000L) return
        Prefs.lastUpdateCheck = now

        if (manual) {
            updateButton.isEnabled = false
            updateButton.text = "Buscando…"
        }

        thread {
            val result = UpdateChecker.check(this)
            runOnUiThread {
                if (manual) {
                    updateButton.isEnabled = true
                    updateButton.text = "Buscar actualización"
                }
                when (result) {
                    is UpdateChecker.Result.Ok -> {
                        val info = result.value
                        if (info != null) {
                            showUpdateDialog(info)
                        } else if (manual) {
                            toast("Ya tienes la última versión")
                        }
                    }
                    is UpdateChecker.Result.Err -> {
                        if (manual) toast("No se pudo comprobar: ${result.message}")
                    }
                }
            }
        }
    }

    private fun showUpdateDialog(info: UpdateChecker.Info) {
        val notes = info.notes?.takeIf { it.isNotBlank() }?.let { "\n\n$it" } ?: ""
        AlertDialog.Builder(this)
            .setTitle("Actualización ${info.versionName}")
            .setMessage(
                "Hay una versión nueva de Control Parental.$notes\n\n" +
                    "¿Descargarla e instalarla?"
            )
            .setNegativeButton("Ahora no", null)
            .setPositiveButton("Actualizar") { _, _ -> startUpdate(info) }
            .show()
    }

    private fun startUpdate(info: UpdateChecker.Info) {
        // El padre esta actualizando: dejamos pasar por Ajustes/instalador.
        Prefs.grantGrace(5)
        Prefs.grantSettingsPass(300)

        if (!UpdateChecker.canInstall(this)) {
            pendingUpdate = info
            AlertDialog.Builder(this)
                .setTitle("Permiso necesario")
                .setMessage(
                    "Android necesita que permitas instalar apps desde Control Parental.\n\n" +
                        "Al volver de ese ajuste, la actualización continuará sola."
                )
                .setNegativeButton("Cancelar") { _, _ -> pendingUpdate = null }
                .setPositiveButton("Abrir ajuste") { _, _ ->
                    UpdateChecker.openInstallPermission(this)
                }
                .show()
            return
        }

        pendingUpdate = null
        toast("Descargando actualización…")
        thread {
            val result = UpdateChecker.download(this, info)
            runOnUiThread {
                when (result) {
                    is UpdateChecker.Result.Ok -> {
                        try {
                            Prefs.grantGrace(5)
                            UpdateChecker.install(this, result.value)
                        } catch (e: Exception) {
                            showError("No se pudo abrir el instalador", e.message)
                        }
                    }
                    is UpdateChecker.Result.Err ->
                        showError("No se pudo descargar la actualización", result.message)
                }
            }
        }
    }

    private fun showError(title: String, detail: String?) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(detail ?: "Error desconocido")
            .setPositiveButton("Entendido", null)
            .show()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                100
            )
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
}
