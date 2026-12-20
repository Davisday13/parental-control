package com.controlparental.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.controlparental.receiver.KeepAliveReceiver

/**
 * Despertador propio que sobrevive a que Honor cierre la app.
 *
 * Cada 5 minutos (el sistema lo puede retrasar en reposo, pero no lo elimina)
 * despierta al receptor, que vuelve a arrancar el servicio en primer plano y
 * pide una sincronizacion. Asi el telefono no se queda "Desconectado" en el
 * panel durante horas ni deja de recibir el bloqueo.
 */
object KeepAlive {

    private const val ACTION = "com.controlparental.KEEPALIVE"
    private const val REQUEST_CODE = 4210
    private const val INTERVAL_MS = 5 * 60 * 1000L

    fun schedule(context: Context) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return
        val pending = pending(context)

        // Se cancela el anterior para que no se acumulen alarmas repetidas.
        try {
            manager.cancel(pending)
        } catch (_: Exception) {
        }

        val at = System.currentTimeMillis() + INTERVAL_MS
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
            } else {
                manager.set(AlarmManager.RTC_WAKEUP, at, pending)
            }
        } catch (_: Exception) {
            try {
                manager.set(AlarmManager.RTC_WAKEUP, at, pending)
            } catch (_: Exception) {
            }
        }
    }

    fun cancel(context: Context) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return
        try {
            manager.cancel(pending(context))
        } catch (_: Exception) {
        }
    }

    private fun pending(context: Context): PendingIntent {
        val intent = Intent(context, KeepAliveReceiver::class.java).setAction(ACTION)
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
