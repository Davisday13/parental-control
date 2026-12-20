package com.controlparental.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.controlparental.R
import com.controlparental.data.Prefs
import com.controlparental.data.SupabaseClient
import com.controlparental.ui.LockScreen
import com.controlparental.ui.MainActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Notificacion permanente y visible: el telefono siempre muestra que el
 * control parental esta activo. No es un servicio oculto.
 *
 * Ademas hace dos tareas de vigilancia cada pocos minutos:
 *  - adelanta la sincronizacion (no esperar siempre a los 15 min de WorkManager)
 *  - avisa si alguien desactivo el servicio de accesibilidad
 */
class ForegroundService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var tick = 0

    private val poller = Executors.newSingleThreadExecutor()
    private val polling = AtomicBoolean(false)

    /**
     * Consulta ligera del panel: descarga solo la configuracion (bloqueo,
     * pausa, limites, horario) sin subir el uso de apps. Se hace cada 15 s
     * con la pantalla encendida y cada 2 min con la pantalla apagada, para
     * que "Bloquear telefono" llegue en segundos y no en minutos.
     */
    private fun pollConfig() {
        if (!Prefs.isConfigured || !Prefs.isPaired) return
        if (!polling.compareAndSet(false, true)) return

        poller.execute {
            try {
                val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                when (val result = SupabaseClient.sync(Prefs.deviceToken, day, emptyList())) {
                    is SupabaseClient.Result.Ok ->
                        SyncWorker.applyConfig(this, result.value)
                    is SupabaseClient.Result.Err -> Unit
                }
            } catch (_: Exception) {
            } finally {
                polling.set(false)
            }
        }
    }

    private val watchdog = object : Runnable {
        override fun run() {
            Prefs.serviceAliveAt = System.currentTimeMillis()
            if (Prefs.isPaired) {
                val interactive =
                    (getSystemService(PowerManager::class.java))?.isInteractive ?: true

                // Respaldo del servicio de accesibilidad: cuenta el audio que
                // sigue sonando con la pantalla apagada y lo corta al agotar
                // el tiempo, aunque el telefono este en reposo.
                UsageClock.tick()
                AppRules.enforceMediaLimit(this@ForegroundService)

                // Y si el bloqueo por accesibilidad esta apagado (por ejemplo
                // Honor lo desactivo al actualizar), este servicio sigue
                // mostrando la pantalla de bloqueo por su cuenta.
                enforceBlockScreen()

                if (interactive) {
                    pollConfig()
                    // Subida completa de uso cada ~6 min (24 ticks de 15 s).
                    if (tick % 24 == 0) SyncWorker.enqueueNow(this@ForegroundService)
                } else if (tick % 8 == 0) {
                    pollConfig()
                }

                val accessibilityOn = isAccessibilityEnabled()
                val adminOn = isAdminActive()
                if (!accessibilityOn || !adminOn) {
                    notifyProtectionOff(accessibilityOn, adminOn)
                } else {
                    cancelProtectionWarning()
                }
            }
            tick++
            handler.postDelayed(this, 15_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        UsageClock.init(this)
        KeepAlive.schedule(this)
        createChannel()

        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setOngoing(true)
            .setContentIntent(openApp)
            .build()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)

        handler.post(watchdog)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Prefs.serviceAliveAt = System.currentTimeMillis()
        KeepAlive.schedule(this)
        SyncWorker.enqueuePeriodic(this)
        SyncWorker.enqueueNow(this)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // El nino (o Honor) cerro la app desde Recientes: reprogramar.
        KeepAlive.schedule(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacks(watchdog)
        poller.shutdownNow()
        // Si el sistema cierra el servicio (bateria, memoria, Honor), que
        // vuelva solo. Si el padre desvinculo, isPaired ya es false y el
        // receptor no arranca nada.
        if (Prefs.isPaired) KeepAlive.schedule(this)
        super.onDestroy()
    }

    /**
     * Aplica el bloqueo tambien desde el servicio en primer plano, sin
     * depender de la accesibilidad. Si Honor la desactivo (por ejemplo tras
     * una actualizacion), la pantalla de bloqueo sigue apareciendo cada 15 s.
     */
    private fun enforceBlockScreen() {
        val locked = Prefs.locked && !Prefs.inLockGrace
        val phoneLimited = AppRules.phoneLimitReached(this) && !Prefs.inPhoneGrace
        if (!locked && !phoneLimited) {
            if (!Prefs.locked && !AppRules.phoneLimitReached(this)) LockScreen.hide()
            return
        }
        AppRules.stopMediaPlayback(this)
        if (!LockScreen.isVisible()) {
            val message = if (locked) {
                Prefs.lockMessage.takeIf { it.isNotBlank() }
                    ?: "Tu padre o madre bloqueó este teléfono. Pídele que lo desbloquee."
            } else {
                AppRules.phoneLimitMessage()
            }
            LockScreen.show(this, message)
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.contains(packageName)
    }

    private fun isAdminActive(): Boolean {
        val dpm = getSystemService(android.app.admin.DevicePolicyManager::class.java) ?: return false
        return dpm.isAdminActive(
            android.content.ComponentName(
                this,
                com.controlparental.receiver.ParentalDeviceAdminReceiver::class.java
            )
        )
    }

    private fun notifyProtectionOff(accessibilityOn: Boolean, adminOn: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val open = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val message = when {
            !adminOn && !accessibilityOn ->
                "Falta la protección anti-desinstalación y el bloqueo. Ábrela para activarlos."
            !adminOn ->
                "La protección anti-desinstalación está apagada. Ábrela para activarla."
            else ->
                "El bloqueo por accesibilidad está apagado. Ábrela para activarlo."
        }

        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Protección incompleta")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()

        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(ALERT_ID, notification)
    }

    private fun cancelProtectionWarning() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(ALERT_ID)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return

        val channel = NotificationChannel(
            CHANNEL_ID,
            "Control parental",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Estado del control de uso de apps"
        }
        manager.createNotificationChannel(channel)

        val alert = NotificationChannel(
            ALERT_CHANNEL_ID,
            "Avisos de protección",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Avisa si el bloqueo parental se desactiva"
        }
        manager.createNotificationChannel(alert)
    }

    companion object {
        private const val CHANNEL_ID = "control_parental"
        private const val ALERT_CHANNEL_ID = "control_parental_alertas"
        private const val NOTIFICATION_ID = 1
        private const val ALERT_ID = 2

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ForegroundService::class.java)
            )
        }

        fun stop(context: Context) {
            KeepAlive.cancel(context)
            context.stopService(Intent(context, ForegroundService::class.java))
        }
    }
}
