package com.controlparental

import android.app.Application
import com.controlparental.data.Prefs
import com.controlparental.service.KeepAlive
import com.controlparental.service.SyncWorker
import com.controlparental.service.UsageClock

class ParentalApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        UsageClock.init(this)
        SyncWorker.enqueuePeriodic(this)
        if (Prefs.isPaired) {
            KeepAlive.schedule(this)
        }
    }
}
