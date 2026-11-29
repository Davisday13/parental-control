package com.controlparental

import android.app.Application
import com.controlparental.data.Prefs
import com.controlparental.service.SyncWorker

class ParentalApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        SyncWorker.enqueuePeriodic(this)
    }
}
