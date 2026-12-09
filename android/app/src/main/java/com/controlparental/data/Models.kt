package com.controlparental.data

data class UsageItem(
    val `package`: String,
    val seconds: Long,
    val label: String?,
    val version: String? = null,
    /** Icono PNG 64x64 en base64, sin prefijo data:. Se envia una sola vez. */
    val icon: String? = null
)

data class PairInfo(
    val deviceId: String,
    val name: String
)

data class Bedtime(
    val start: String,   // "HH:mm"
    val end: String,     // "HH:mm"
    val days: List<Int>, // 0=domingo ... 6=sabado
    val enabled: Boolean = true
)

data class SyncConfig(
    val deviceId: String?,
    val name: String?,
    val paused: Boolean,
    val locked: Boolean,
    /**
     * Marca del ultimo "Bloquear" del panel. Si es mas nueva que la ultima
     * vista, anula el tiempo extra del PIN (igual que en la PC).
     */
    val lockAt: Long = 0L,
    val lockMessage: String?,
    val limits: Map<String, Int>,
    val bedtimes: List<Bedtime>,
    /** Minutos de pantalla al dia para todo el telefono. 0 = sin limite. */
    val phoneLimitMinutes: Int = 0,
    /**
     * Paquetes que el servidor todavia no tiene con icono. null = la funcion
     * de Supabase es la vieja y no informa (hay que ejecutar app-icons.sql).
     */
    val iconsMissing: List<String>? = null
)
