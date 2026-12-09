package com.controlparental.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.controlparental.R
import com.controlparental.data.Prefs
import com.controlparental.service.AppRules
import com.controlparental.service.SyncWorker
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * Pantalla que cubre el telefono cuando el padre pulsa "Bloquear telefono"
 * en el panel. No es una pantalla del sistema: es una advertencia a pantalla
 * completa. El nino puede llamar y usar emergencias, nada mas.
 */
class BlockActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var ticks = 0

    /**
     * La pantalla se cierra sola en cuanto el panel manda "desbloquear".
     * Si el telefono sigue bloqueado, pide una sincronizacion cada 30 s para
     * enterarse del cambio aunque el padre no toque nada en el telefono.
     */
    private val watcher = object : Runnable {
        override fun run() {
            if (!shouldStayBlocked()) {
                finish()
                return
            }
            ticks++
            if (ticks % 30 == 0) SyncWorker.enqueueNow(this@BlockActivity)
            handler.postDelayed(this, 1000)
        }
    }

    /**
     * La pantalla sigue puesta si el padre bloqueo el telefono o si se agoto
     * el tiempo total de uso del dia. El PIN del padre da unos minutos.
     */
    private fun shouldStayBlocked(): Boolean {
        val locked = Prefs.locked && !Prefs.inLockGrace
        val phoneLimit = Prefs.phoneLimitMinutes > 0 &&
            AppRules.phoneLimitReached(this) &&
            !Prefs.inPhoneGrace
        return locked || phoneLimit
    }

    private fun phoneLimitActive(): Boolean =
        !Prefs.locked && Prefs.phoneLimitMinutes > 0 && AppRules.phoneLimitReached(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)

        if (!shouldStayBlocked()) {
            finish()
            return
        }

        setContentView(R.layout.activity_block)
        coverWholeScreen()

        val fromPanel = intent.getStringExtra(EXTRA_MESSAGE)?.takeIf { it.isNotBlank() }
        val message = fromPanel
            ?: if (phoneLimitActive()) AppRules.phoneLimitMessage()
            else Prefs.lockMessage.takeIf { it.isNotBlank() }
            ?: "Tu padre o madre bloqueó este teléfono. Pídele que lo desbloquee."
        findViewById<TextView>(R.id.blockMessage).text = message
        findViewById<TextView>(R.id.blockTitle).text =
            if (phoneLimitActive()) "Tiempo agotado" else "Teléfono bloqueado"

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // La pantalla no se puede cerrar con "atras".
            }
        })

        findViewById<Button>(R.id.unlockPinButton).setOnClickListener {
            askPin()
        }

        handler.post(watcher)
        SyncWorker.enqueueNow(this)
    }

    override fun onResume() {
        super.onResume()
        LockScreen.attach(this)
        coverWholeScreen()
        if (!shouldStayBlocked()) finish()
    }

    /**
     * Pantalla completa real: oculta la barra de estado y la de navegacion,
     * mantiene la pantalla encendida y no deja que la activity se parta en
     * dos con la pantalla dividida.
     */
    private fun coverWholeScreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
    }

    override fun onPause() {
        LockScreen.pause(this)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(watcher)
        LockScreen.detach(this)
        super.onDestroy()
    }

    private fun askPin() {
        val now = System.currentTimeMillis()
        if (now < Prefs.lockBlockedUntil) {
            val seconds = ((Prefs.lockBlockedUntil - now) / 1000).coerceAtLeast(1)
            toast("Espera $seconds s antes de volver a intentarlo")
            return
        }

        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "PIN de padre"
            setPadding(48, 24, 48, 24)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Desbloquear 15 minutos")
            .setMessage("Escribe el PIN de padre. El teléfono volverá a bloquearse solo.")
            .setView(input)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Desbloquear", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pin = input.text.toString().trim()
                if (pin.isEmpty()) {
                    toast("Escribe el PIN")
                    return@setOnClickListener
                }

                if (!Prefs.hasPin) {
                    toast("Todavía no hay un PIN de padre configurado")
                    return@setOnClickListener
                }

                if (Prefs.checkPin(pin)) {
                    Prefs.lockAttempts = 0
                    Prefs.lockBlockedUntil = 0L
                    Prefs.grantLockGrace(15)
                    Prefs.grantGrace(15)
                    Prefs.grantSettingsPass(180)
                    Prefs.grantPhoneGrace(15)
                    toast("Desbloqueado 15 minutos")
                    dialog.dismiss()
                    finish()
                } else {
                    val attempts = Prefs.lockAttempts + 1
                    if (attempts >= 5) {
                        Prefs.lockAttempts = 0
                        Prefs.lockBlockedUntil = System.currentTimeMillis() + 60_000L
                        toast("Demasiados intentos. Espera 1 minuto.")
                        dialog.dismiss()
                    } else {
                        Prefs.lockAttempts = attempts
                        toast("PIN incorrecto (${attempts}/5)")
                        input.setText("")
                    }
                }
            }
        }

        dialog.show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val EXTRA_MESSAGE = "message"
    }
}

/**
 * Muestra u oculta la pantalla de bloqueo y decide que apps siguen permitidas.
 * Se usa desde el servicio de accesibilidad.
 */
object LockScreen {

    private var current: WeakReference<BlockActivity>? = null
    private var visible = false

    fun isVisible(): Boolean = visible && current?.get() != null

    fun show(context: Context, message: String?) {
        val intent = Intent(context, BlockActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (!message.isNullOrBlank()) putExtra("message", message)
        }
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            // Si Android no deja abrirla en ese momento, el servicio lo
            // volvera a intentar en el siguiente cambio de ventana.
        }
    }

    fun hide() {
        visible = false
        try {
            current?.get()?.finish()
        } catch (_: Exception) {
        }
    }

    fun attach(activity: BlockActivity) {
        current = WeakReference(activity)
        visible = true
    }

    fun pause(activity: BlockActivity) {
        if (current?.get() === activity) visible = false
    }

    fun detach(activity: BlockActivity) {
        if (current?.get() === activity) {
            current = null
            visible = false
        }
    }

    /** Apps que siguen funcionando con el telefono bloqueado. */
    fun isAllowedWhileLocked(pkg: String): Boolean {
        val p = pkg.lowercase(Locale.ROOT)

        // La pantalla de bloqueo del sistema y la barra de notificaciones
        // tienen que seguir funcionando; el inicio NO: si el nino pulsa
        // "Inicio" estando bloqueado, se vuelve a mostrar esta pantalla.
        if (p == "com.android.systemui") return true

        // Telefono y emergencias
        return p == "com.android.dialer" ||
            p == "com.google.android.dialer" ||
            p == "com.android.phone" ||
            p == "com.android.server.telecom" ||
            p == "com.android.incallui" ||
            p == "com.android.emergency" ||
            p == "com.samsung.android.dialer" ||
            p == "com.samsung.android.incallui" ||
            p == "com.miui.phone" ||
            p == "com.android.contacts" ||
            p.contains("deskclock") ||
            p.contains("clockpackage") ||
            p == "com.miui.clock" ||
            p.contains("emergency")
    }
}
