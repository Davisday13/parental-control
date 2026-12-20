package com.controlparental.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.controlparental.service.ForegroundService
import com.controlparental.service.KeepAlive
import com.controlparental.service.SyncWorker

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        KeepAlive.schedule(context)
        SyncWorker.enqueuePeriodic(context)
        SyncWorker.enqueueNow(context)
        try {
            ForegroundService.start(context)
        } catch (_: Exception) {
            // Algunos fabricantes bloquean el inicio en segundo plano; el
            // servicio de accesibilidad y WorkManager siguen funcionando.
        }
    }
}
