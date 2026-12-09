package com.controlparental.data

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

object SupabaseClient {

    sealed class Result<out T> {
        data class Ok<T>(val value: T) : Result<T>()
        data class Err(val message: String) : Result<Nothing>()
    }

    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    fun pair(code: String, deviceUid: String, name: String, token: String): Result<PairInfo> {
        val payload = mapOf(
            "p_code" to code.trim().uppercase(),
            "p_device_uid" to deviceUid,
            "p_name" to name.trim(),
            "p_token" to token
        )
        return rpc("pair_device", payload) { el ->
            val obj = el.asJsonArray[0].asJsonObject
            PairInfo(
                deviceId = obj.get("device_id").asString,
                name = obj.get("device_name").asString
            )
        }
    }

    fun sync(token: String, day: String, items: List<UsageItem>): Result<SyncConfig> {
        val payload = mapOf(
            "p_token" to token,
            "p_day" to day,
            "p_items" to items.map {
                mapOf(
                    "package" to it.`package`,
                    "seconds" to it.seconds,
                    "label" to it.label,
                    "version" to it.version,
                    "icon" to it.icon
                )
            }
        )
        return rpc("sync_device", payload) { el -> parseConfig(el) }
    }

    private fun <T> rpc(
        function: String,
        payload: Any,
        parse: (JsonElement) -> T
    ): Result<T> {
        if (!Prefs.isConfigured) return Result.Err("missing_config")

        val url = Prefs.supabaseUrl.trimEnd('/') + "/rest/v1/rpc/" + function
        val body = gson.toJson(payload).toRequestBody(JSON)
        val request = Request.Builder()
            .url(url)
            .addHeader("apikey", Prefs.anonKey)
            .addHeader("Content-Type", "application/json")
            .post(body)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    Result.Err(errorMessage(text, response.code))
                } else {
                    Result.Ok(parse(JsonParser.parseString(text)))
                }
            }
        } catch (e: Exception) {
            Result.Err(e.message ?: "network_error")
        }
    }

    private fun errorMessage(body: String, code: Int): String {
        return try {
            val obj = JsonParser.parseString(body).asJsonObject
            obj.get("message")?.asString ?: "http_$code"
        } catch (_: Exception) {
            "http_$code"
        }
    }

    private fun parseConfig(el: JsonElement): SyncConfig {
        val obj = el.asJsonObject

        val limits = LinkedHashMap<String, Int>()
        val limitsEl = obj.get("limits")
        if (limitsEl != null && limitsEl.isJsonObject) {
            for ((key, value) in limitsEl.asJsonObject.entrySet()) {
                limits[key] = value.asInt
            }
        }

        val bedtimes = mutableListOf<Bedtime>()
        val bedtimesEl = obj.get("bedtimes")
        if (bedtimesEl != null && bedtimesEl.isJsonArray) {
            for (item in bedtimesEl.asJsonArray) {
                val b = item.asJsonObject
                val days = mutableListOf<Int>()
                val daysEl = b.get("days")
                if (daysEl != null && daysEl.isJsonArray) {
                    for (d in daysEl.asJsonArray) days.add(d.asInt)
                }
                bedtimes.add(
                    Bedtime(
                        start = b.get("start")?.asString ?: "00:00",
                        end = b.get("end")?.asString ?: "00:00",
                        days = days,
                        enabled = b.get("enabled")?.asBoolean ?: true
                    )
                )
            }
        }

        val iconsMissing: List<String>? =
            obj.get("icons_missing")?.takeIf { it.isJsonArray }?.let { arr ->
                arr.asJsonArray.mapNotNull { item ->
                    if (item.isJsonPrimitive) item.asString else null
                }
            }

        return SyncConfig(
            deviceId = obj.get("device_id")?.takeIf { !it.isJsonNull }?.asString,
            name = obj.get("name")?.takeIf { !it.isJsonNull }?.asString,
            paused = obj.get("paused")?.asBoolean ?: false,
            locked = obj.get("locked")?.asBoolean ?: false,
            lockAt = obj.get("lock_at")?.takeIf { !it.isJsonNull }?.asLong ?: 0L,
            lockMessage = obj.get("lock_message")?.takeIf { !it.isJsonNull }?.asString,
            limits = limits,
            bedtimes = bedtimes,
            phoneLimitMinutes = obj.get("phone_limit_minutes")?.takeIf { !it.isJsonNull }?.asInt ?: 0,
            iconsMissing = iconsMissing
        )
    }
}
