package com.controlparental.service

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.controlparental.data.Prefs
import com.controlparental.data.SupabaseClient
import com.controlparental.data.UsageItem
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class SyncWorker(appContext: Context, params: WorkerParameters) : Worker(appContext, params) {

    override fun doWork(): Result {
        if (!Prefs.isConfigured || !Prefs.isPaired) return Result.success()

        val usage = UsageTracker.usageToday(applicationContext)
        val labels = UsageTracker.installedApps(applicationContext)
        val packages = (usage.keys + labels.keys).toSortedSet()
        val items = packages.map { pkg ->
            val info = labels[pkg]
            UsageItem(
                `package` = pkg,
                seconds = usage[pkg] ?: 0L,
                label = info?.label ?: UsageTracker.labelFor(applicationContext, pkg),
                version = info?.version
            )
        }
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

        return when (val result = SupabaseClient.sync(Prefs.deviceToken, day, items)) {
            is SupabaseClient.Result.Ok -> {
                val cfg = result.value
                if (!cfg.deviceId.isNullOrBlank()) Prefs.deviceId = cfg.deviceId
                if (!cfg.name.isNullOrBlank()) Prefs.deviceName = cfg.name
                Prefs.paused = cfg.paused
                Prefs.locked = cfg.locked
                Prefs.lockMessage = cfg.lockMessage ?: ""
                Prefs.setLimits(cfg.limits)
                Prefs.setBedtimes(cfg.bedtimes)
                Prefs.lastSync = System.currentTimeMillis()
                Result.success()
            }
            is SupabaseClient.Result.Err -> Result.retry()
        }
    }

    companion object {
        private const val PERIODIC = "sync_usage_periodic"
        private const val IMMEDIATE = "sync_usage_now"

        fun enqueuePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request
            )
        }

        fun enqueueNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                IMMEDIATE, ExistingWorkPolicy.REPLACE, request
            )
        }
    }
}
