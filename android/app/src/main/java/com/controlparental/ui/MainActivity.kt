package com.controlparental.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
import com.controlparental.service.ForegroundService
import com.controlparental.service.SyncWorker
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
    private lateinit var unpairButton: Button
    private lateinit var deviceNameText: TextView
    private lateinit var syncText: TextView
    private lateinit var usageContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        setContentView(R.layout.activity_main)

        bindViews()
        ensureDeviceUid()
        setupListeners()
        refreshUi()
        requestNotificationPermission()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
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
        unpairButton = findViewById(R.id.unpairButton)
        deviceNameText = findViewById(R.id.deviceNameText)
        syncText = findViewById(R.id.syncText)
        usageContainer = findViewById(R.id.usageContainer)
    }

    private fun setupListeners() {
        saveSetupButton.setOnClickListener {
            val url = urlInput.text.toString().trim()
            val key = keyInput.text.toString().trim()
            if (!url.startsWith("http") || key.isBlank()) {
                toast("Escribe la URL y la anon key de Supabase")
                return@setOnClickListener
            }
            Prefs.supabaseUrl = url
            Prefs.anonKey = key
            toast("Conexión guardada")
            refreshUi()
        }

        pairButton.setOnClickListener { pairDevice() }

        syncButton.setOnClickListener {
            SyncWorker.enqueueNow(this)
            toast("Sincronizando…")
            refreshUi()
        }

        usageAccessButton.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (_: Exception) {
                toast("Abre Ajustes > Uso de datos de apps")
            }
        }

        accessibilityButton.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) {
                toast("Abre Ajustes > Accesibilidad")
            }
        }

        batteryButton.setOnClickListener {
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

        unpairButton.setOnClickListener {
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
            } else {
                parts.add("Aún sin sincronizar")
            }
            if (!UsageTracker.hasUsageAccess(this)) {
                parts.add("⚠ Falta permiso de uso de apps")
            }
            if (!isAccessibilityEnabled()) {
                parts.add("⚠ Falta activar el bloqueo por accesibilidad")
            }
            if (Prefs.paused) {
                parts.add("⏸ El padre puso el teléfono en pausa")
            }
            syncText.text = parts.joinToString("\n")

            renderUsage()
        }
    }

    private fun renderUsage() {
        usageContainer.removeAllViews()
        val usage = UsageTracker.usageToday(this)
            .entries
            .sortedByDescending { it.value }
            .take(8)

        if (usage.isEmpty()) {
            val tv = TextView(this)
            tv.text = "Sin datos todavía. Activa el acceso al uso de apps."
            tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            usageContainer.addView(tv)
            return
        }

        for ((pkg, seconds) in usage) {
            val label = UsageTracker.labelFor(this, pkg)
            val tv = TextView(this)
            tv.text = "$label — ${formatDuration(seconds)}"
            tv.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            tv.textSize = 14f
            tv.setPadding(0, 8, 0, 8)
            usageContainer.addView(tv)
        }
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
