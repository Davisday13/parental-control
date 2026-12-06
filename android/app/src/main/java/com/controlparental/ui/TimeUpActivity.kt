package com.controlparental.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.controlparental.R
import com.controlparental.data.Prefs
import com.controlparental.service.AppRules
import com.controlparental.service.UsageTracker

/**
 * Pantalla que sale cuando el nino agota el tiempo de una app o entra en el
 * horario de descanso. Antes solo se cerraba la app de golpe y no quedaba
 * claro por que; ahora se explica y se puede volver al inicio.
 */
class TimeUpActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var pkg = ""

    /** Si el padre quita el limite o sube los minutos, la pantalla se cierra sola. */
    private val watcher = object : Runnable {
        override fun run() {
            if (pkg.isBlank() || AppRules.blockReason(this@TimeUpActivity, pkg) == null) {
                finish()
                return
            }
            handler.postDelayed(this, 3000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)

        pkg = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
        val reason = intent.getStringExtra(EXTRA_REASON).orEmpty()
        val bedtime = reason.contains("descansar", ignoreCase = true)

        setContentView(R.layout.activity_time_up)

        val label = if (pkg.isNotBlank()) UsageTracker.labelFor(this, pkg) else "esta app"
        val title = if (bedtime) {
            "Es hora de descansar"
        } else {
            "Se acabó el tiempo de $label"
        }

        findViewById<TextView>(R.id.timeUpTitle).text = title
        findViewById<TextView>(R.id.timeUpMessage).text = if (bedtime) {
            "El teléfono está en horario de descanso. Vuelve más tarde."
        } else {
            "Ya usaste los minutos de hoy de $label. Mañana vuelve a estar disponible."
        }

        findViewById<TextView>(R.id.timeUpDetail).text = if (bedtime) {
            ""
        } else {
            detailText()
        }

        findViewById<Button>(R.id.timeUpButton).setOnClickListener { goHome() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                goHome()
            }
        })

        handler.postDelayed(watcher, 3000)
    }

    override fun onResume() {
        super.onResume()
        showingFor = pkg
    }

    override fun onPause() {
        if (showingFor == pkg) showingFor = ""
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(watcher)
        if (showingFor == pkg) showingFor = ""
        super.onDestroy()
    }

    private fun detailText(): String {
        val limit = AppRules.limitMinutes(pkg)
        if (limit <= 0) return ""
        val used = AppRules.usageSeconds(this, pkg) / 60
        return "Hoy usaste $used min de $limit min."
    }

    private fun goHome() {
        val home = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_HOME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(home)
        } catch (_: Exception) {
        }
        finish()
    }

    companion object {
        private const val EXTRA_PACKAGE = "package"
        private const val EXTRA_REASON = "reason"

        @Volatile
        private var showingFor = ""

        /** True si esta pantalla ya esta delante para esa app. */
        fun isShowing(pkg: String): Boolean = showingFor == pkg

        /** Abre la pantalla. Devuelve false si Android no dejo mostrarla. */
        fun show(context: Context, pkg: String, reason: String): Boolean {
            val intent = Intent(context, TimeUpActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra(EXTRA_PACKAGE, pkg)
                putExtra(EXTRA_REASON, reason)
            }
            return try {
                context.startActivity(intent)
                true
            } catch (_: Exception) {
                false
            }
        }
    }
}
