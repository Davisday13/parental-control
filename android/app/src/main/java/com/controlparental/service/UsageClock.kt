package com.controlparental.service

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import com.controlparental.data.Prefs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Cuenta el tiempo de uso la propia app.
 *
 * Android solo apunta el tiempo de una app en las estadisticas cuando esa app
 * pasa a segundo plano; mientras el nino la tiene abierta, los minutos se
 * quedan quietos. Por eso un limite de 30 min podia no cumplirse nunca si
 * jugaba dos horas seguidas. Este contador es propio y no depende de las
 * estadisticas ni del permiso de "acceso al uso".
 *
 * Los valores se guardan por dia y se borran solos al cambiar de dia.
 */
object UsageClock {

    private const val DAY_KEY = "clock_day"
    private const val PREFIX = "clock_"

    /** Tramos mas largos que esto no se cuentan (telefono dormido, servicio parado). */
    private const val MAX_STEP_SECONDS = 90L

    private var lastPkg = ""
    private var lastAt = 0L
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /** Al empezar un dia nuevo se borra lo contado ayer. */
    private fun ensureToday() {
        val prefs = Prefs.store()
        val day = today()
        if (prefs.getString(DAY_KEY, "") == day) return

        val edit = prefs.edit().putString(DAY_KEY, day)
        for (key in prefs.all.keys) {
            // Ojo: DAY_KEY ("clock_day") tambien empieza por PREFIX ("clock_").
            // Si se borrara, el dia nunca quedaria guardado y los contadores
            // se reiniciarian en cada tick, sin llegar nunca al limite.
            if (key != DAY_KEY && key.startsWith(PREFIX)) edit.remove(key)
        }
        edit.apply()
        lastAt = 0L
    }

    fun secondsFor(context: Context, pkg: String): Long {
        if (appContext == null) appContext = context.applicationContext
        ensureToday()
        return Prefs.store().getLong(PREFIX + pkg, 0L)
    }

    fun all(context: Context): Map<String, Long> {
        if (appContext == null) appContext = context.applicationContext
        ensureToday()
        val result = LinkedHashMap<String, Long>()
        for ((key, value) in Prefs.store().all) {
            if (key == DAY_KEY || !key.startsWith(PREFIX)) continue
            val seconds = (value as? Long) ?: continue
            if (seconds > 0) result[key.removePrefix(PREFIX)] = seconds
        }
        return result
    }

    private fun add(pkg: String, seconds: Long) {
        if (pkg.isBlank() || seconds <= 0) return
        ensureToday()
        val prefs = Prefs.store()
        val key = PREFIX + pkg
        prefs.edit().putLong(key, prefs.getLong(key, 0L) + seconds).apply()
    }

    /**
     * Suma el tramo desde la ultima llamada y deja [pkg] como app en primer plano.
     * Se llama en cada cambio de ventana y cada pocos segundos.
     */
    fun tick(pkg: String? = null) {
        val now = SystemClock.elapsedRealtime()
        val counting = lastPkg.isNotBlank() && lastAt > 0 && isInteractive()

        if (counting) {
            val step = ((now - lastAt) / 1000L).coerceIn(0L, MAX_STEP_SECONDS)
            add(lastPkg, step)
        }

        lastAt = now
        if (pkg != null) lastPkg = pkg
    }

    /** El telefono apagado o en el bolsillo no cuenta como uso. */
    private fun isInteractive(): Boolean {
        val context = appContext ?: return true
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return true
        return power.isInteractive
    }
}
