package com.controlparental.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.controlparental.data.Prefs
import com.controlparental.service.ForegroundService
import com.controlparental.service.KeepAlive
import com.controlparental.service.SyncWorker

/**
 * Se ejecuta aunque el telefono haya cerrado la app: vuelve a programar el
 * despertador, arranca el servicio y pide una sincronizacion.
 */
class KeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        Prefs.init(context)

        // Primero se reprograma: si algo falla despues, el aviso no se pierde.
        KeepAlive.schedule(context)

        if (!Prefs.isPaired) return

        SyncWorker.enqueuePeriodic(context)
        SyncWorker.enqueueNow(context)
        try {
            ForegroundService.start(context)
        } catch (_: Exception) {
            // Android puede bloquear el arranque en segundo plano; WorkManager
            // seguira sincronizando y el aviso se reintenta en 5 minutos.
        }
    }
}
