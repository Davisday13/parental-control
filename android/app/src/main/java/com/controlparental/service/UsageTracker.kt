package com.controlparental.service

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Process
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.Calendar

object UsageTracker {

    data class InstalledApp(val label: String, val version: String?)

    private var launchable: Set<String> = emptySet()
    private var launchableAt = 0L

    private var browsers: Set<String> = emptySet()
    private var browsersAt = 0L

    /** Componentes que nunca son uso del nino (sistema, tienda, servicios). */
    private val ignored = setOf(
        "com.android.systemui",
        "com.android.settings",
        "com.android.launcher",
        "com.android.launcher3",
        "com.google.android.apps.nexuslauncher",
        "com.miui.home",
        "com.sec.android.app.launcher",
        "com.samsung.android.app.twlauncher",
        "com.huawei.android.launcher",
        "com.hihonor.android.launcher",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.vending",
        "com.google.android.vending",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.google.android.apps.wellbeing",
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.google.android.setupwizard",
        "com.google.android.apps.restore",
        "com.google.android.apps.turboadapter",
        "com.google.android.documentsui",
        "com.android.documentsui",
        "com.android.providers.downloads",
        "android"
    )

    /**
     * Categorias de Android que se consideran "internet": redes sociales,
     * noticias, video y mapas. Los juegos van aparte (CATEGORY_GAME).
     */
    private val internetCategories = setOf(
        ApplicationInfo.CATEGORY_SOCIAL,
        ApplicationInfo.CATEGORY_NEWS,
        ApplicationInfo.CATEGORY_VIDEO,
        ApplicationInfo.CATEGORY_MAPS
    )

    /** Apps que pueden abrir enlaces http/https (navegadores). */
    private fun browserPackages(context: Context): Set<String> {
        val now = System.currentTimeMillis()
        if (browsers.isNotEmpty() && now - browsersAt < 10 * 60_000) return browsers

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com"))
        val activities = try {
            context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        } catch (_: Exception) {
            emptyList()
        }

        val set = LinkedHashSet<String>()
        for (info in activities) {
            info.activityInfo?.packageName?.let { set.add(it) }
        }
        if (set.isNotEmpty()) {
            browsers = set
            browsersAt = now
        }
        return set
    }

    fun startOfDay(): Long {
        val c = Calendar.getInstance()
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    fun usageToday(context: Context): Map<String, Long> {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return emptyMap()
        val stats = try {
            usm.queryAndAggregateUsageStats(startOfDay(), System.currentTimeMillis())
        } catch (_: Exception) {
            return emptyMap()
        }
        val result = LinkedHashMap<String, Long>()
        for ((pkg, stat) in stats) {
            if (!isGameOrInternet(context, pkg)) continue
            val seconds = stat.totalTimeInForeground / 1000L
            if (seconds > 0) result[pkg] = seconds
        }
        return result
    }

    fun usageFor(context: Context, pkg: String): Long {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return 0L
        return try {
            val stats = usm.queryAndAggregateUsageStats(startOfDay(), System.currentTimeMillis())
            (stats[pkg]?.totalTimeInForeground ?: 0L) / 1000L
        } catch (_: Exception) {
            0L
        }
    }

    /** Apps con icono en el lanzador, con su etiqueta y version instalada. */
    fun installedApps(context: Context): Map<String, InstalledApp> {
        val pm = context.packageManager
        val result = LinkedHashMap<String, InstalledApp>()

        val versions = try {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(0).associate { it.packageName to it.versionName }
        } catch (_: Exception) {
            emptyMap<String, String?>()
        }

        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = try {
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        } catch (_: Exception) {
            emptyList()
        }
        for (info in activities) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (!isGameOrInternet(context, pkg)) continue
            val label = try {
                info.loadLabel(pm).toString()
            } catch (_: Exception) {
                pkg
            }
            result[pkg] = InstalledApp(label, versions[pkg])
        }
        return result
    }

    fun labelFor(context: Context, pkg: String): String {
        return try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    /**
     * Icono de la app como PNG 64x64 en base64 (sin prefijo data:).
     * Se manda al panel una sola vez por app. null si no se puede leer.
     */
    fun iconBase64(context: Context, pkg: String): String? {
        return try {
            val pm = context.packageManager
            val drawable = pm.getApplicationIcon(pkg)
            val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, 64, 64)
            drawable.draw(canvas)
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * True si el tiempo de esa app cuenta como "uso del telefono".
     * Se descartan lanzadores, ajustes, la propia app y el sistema.
     */
    fun isCounted(context: Context, pkg: String): Boolean {
        if (pkg == context.packageName) return false
        if (pkg in ignored) return false
        val p = pkg.lowercase()
        return !p.contains("launcher") &&
            !p.endsWith(".home") &&
            !p.contains("systemui") &&
            !p.endsWith(".settings") &&
            !p.contains("vending") &&
            !p.contains("packageinstaller")
    }

    /**
     * True solo para lo que el padre quiere controlar: juegos y apps de
     * internet. Quedan fuera Google Play, los servicios de Google, los
     * componentes del sistema y las apps preinstaladas que no son de ocio.
     *
     * Reglas:
     *  - Navegadores (pueden abrir http/https) siempre cuentan.
     *  - Apps marcadas como juego o como red social/video/noticias/mapas.
     *  - Apps instaladas por el nino (no del sistema): ahi estan los juegos
     *    y las apps de internet que descarga.
     *  - Apps del sistema que no encajan en lo anterior, no cuentan.
     */
    fun isGameOrInternet(context: Context, pkg: String): Boolean {
        if (!isCounted(context, pkg)) return false

        val pm = context.packageManager
        val info = try {
            pm.getApplicationInfo(pkg, 0)
        } catch (_: Exception) {
            return false
        }

        if (pkg in browserPackages(context)) return true
        if (info.category == ApplicationInfo.CATEGORY_GAME) return true
        if (info.category in internetCategories) return true

        val system = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        val updatedSystem = (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        return !system || updatedSystem
    }

    /**
     * Apps que el nino puede abrir desde el lanzador. Solo esas cuentan como
     * tiempo de pantalla: asi no suman el dock de navegacion, el instalador
     * de paquetes, los servicios de Google ni otros componentes del sistema.
     * Se guarda unos minutos en memoria para no consultar el sistema cada vez.
     */
    fun launchablePackages(context: Context): Set<String> {
        val now = System.currentTimeMillis()
        if (launchable.isNotEmpty() && now - launchableAt < 2 * 60_000) return launchable

        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = try {
            context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        } catch (_: Exception) {
            emptyList()
        }

        val set = LinkedHashSet<String>()
        for (info in activities) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (!isGameOrInternet(context, pkg)) continue
            set.add(pkg)
        }

        if (set.isNotEmpty()) {
            launchable = set
            launchableAt = now
        }
        return set
    }

    fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }
}
