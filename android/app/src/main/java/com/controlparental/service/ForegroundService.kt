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
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.controlparental.R
import com.controlparental.data.Prefs
import com.controlparental.ui.MainActivity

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

    private val watchdog = object : Runnable {
        override fun run() {
            if (Prefs.isPaired) {
                // Sync cada ~6 min (3 ticks de 2 min)
                if (tick % 3 == 0) SyncWorker.enqueueNow(this@ForegroundService)

                val accessibilityOn = isAccessibilityEnabled()
                val adminOn = isAdminActive()
                if (!accessibilityOn || !adminOn) {
                    notifyProtectionOff(accessibilityOn, adminOn)
                } else {
                    cancelProtectionWarning()
                }
            }
            tick++
            handler.postDelayed(this, 2 * 60_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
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

        handler.postDelayed(watchdog, 2 * 60_000L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        SyncWorker.enqueuePeriodic(this)
        SyncWorker.enqueueNow(this)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacks(watchdog)
        super.onDestroy()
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
            context.stopService(Intent(context, ForegroundService::class.java))
        }
    }
}
