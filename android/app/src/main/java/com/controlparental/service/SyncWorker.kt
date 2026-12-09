package com.controlparental.service

import android.content.Context
import android.content.Intent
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
import com.controlparental.data.SyncConfig
import com.controlparental.data.UsageItem
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class SyncWorker(appContext: Context, params: WorkerParameters) : Worker(appContext, params) {

    override fun doWork(): Result {
        if (!Prefs.isConfigured || !Prefs.isPaired) return Result.success()

        // Lo que cuenta la propia app manda cuando es mayor: las estadisticas
        // de Android se actualizan con retraso mientras la app sigue abierta.
        val usage = LinkedHashMap(UsageTracker.usageToday(applicationContext))
        for ((pkg, seconds) in UsageClock.all(applicationContext)) {
            if (!UsageTracker.isGameOrInternet(applicationContext, pkg)) continue
            if (seconds > (usage[pkg] ?: 0L)) usage[pkg] = seconds
        }
        val labels = UsageTracker.installedApps(applicationContext)
        // Subimos solo apps que el nino puede abrir. Asi el panel no muestra
        // ni suma dock de navegacion, instalador de paquetes, servicios de
        // Google y otros componentes que no son uso real del telefono.
        val packages = labels.keys.toSortedSet()
        // El icono se manda una sola vez por app: el panel lo guarda.
        val iconSent = Prefs.iconSent
        val items = packages.map { pkg ->
            val info = labels[pkg]
            UsageItem(
                `package` = pkg,
                seconds = usage[pkg] ?: 0L,
                label = info?.label ?: UsageTracker.labelFor(applicationContext, pkg),
                version = info?.version,
                icon = if (pkg in iconSent) null
                else UsageTracker.iconBase64(applicationContext, pkg)
            )
        }
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

        return when (val result = SupabaseClient.sync(Prefs.deviceToken, day, items)) {
            is SupabaseClient.Result.Ok -> {
                applyConfig(applicationContext, result.value)
                rememberIcons(result.value, packages)
                Result.success()
            }
            is SupabaseClient.Result.Err -> Result.retry()
        }
    }

    /**
     * Recuerda que iconos ya se enviaron para no subirlos en cada sync.
     * Si el servidor dice que le falta alguno (por ejemplo, porque el SQL
     * de iconos se ejecuto despues), se olvida para reenviarlo.
     */
    private fun rememberIcons(cfg: SyncConfig, packages: Set<String>) {
        val sent = Prefs.iconSent + packages
        val missing = cfg.iconsMissing
        Prefs.iconSent = if (missing == null) sent else sent - missing.toSet()
    }

    companion object {
        const val ACTION_CONFIG_CHANGED = "com.controlparental.CONFIG_CHANGED"

        private const val PERIODIC = "sync_usage_periodic"
        private const val IMMEDIATE = "sync_usage_now"

        /**
         * Guarda la configuracion que llega del panel y avisa al servicio de
         * accesibilidad para que aplique el cambio al instante (bloqueo,
         * limites, horario) sin esperar al siguiente cambio de ventana.
         */
        fun applyConfig(context: Context, cfg: SyncConfig) {
            if (!cfg.deviceId.isNullOrBlank()) Prefs.deviceId = cfg.deviceId
            if (!cfg.name.isNullOrBlank()) Prefs.deviceName = cfg.name
            Prefs.paused = cfg.paused
            Prefs.applyConfigLock(cfg.locked, cfg.lockAt)
            Prefs.lockMessage = cfg.lockMessage ?: ""
            Prefs.setLimits(cfg.limits)
            Prefs.setBedtimes(cfg.bedtimes)
            Prefs.phoneLimitMinutes = cfg.phoneLimitMinutes
            Prefs.lastSync = System.currentTimeMillis()

            try {
                context.sendBroadcast(
                    Intent(ACTION_CONFIG_CHANGED).setPackage(context.packageName)
                )
            } catch (_: Exception) {
            }
        }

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
