package com.controlparental.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Comprueba si hay una version nueva de la app en el panel publicado
 * (docs/version.json) y la descarga para instalarla encima de la actual.
 *
 * No actualiza sola: el padre confirma en un dialogo y en el instalador de
 * Android. Asi no se puede reemplazar la app por otra sin permiso.
 */
object UpdateChecker {

    sealed class Result<out T> {
        data class Ok<T>(val value: T) : Result<T>()
        data class Err(val message: String) : Result<Nothing>()
    }

    data class Info(
        val versionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val notes: String?,
        val sha256: String?
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun installedVersionCode(context: Context): Int {
        val pm = context.packageManager
        return try {
            val info = pm.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                info.versionCode
            }
        } catch (_: Exception) {
            0
        }
    }

    /** Devuelve Ok(null) si ya estas en la ultima version. */
    fun check(context: Context): Result<Info?> {
        val url = Prefs.updateUrl
        if (url.isBlank()) return Result.Err("missing_url")

        val request = Request.Builder()
            .url(url)
            .header("Cache-Control", "no-cache")
            .get()
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return Result.Err("http_${response.code}")

                val text = response.body?.string().orEmpty()
                val obj = JsonParser.parseString(text).asJsonObject
                val code = obj.get("versionCode")?.asInt ?: return Result.Err("bad_manifest")

                if (code <= installedVersionCode(context)) return Result.Ok(null)

                val apk = obj.get("apkUrl")?.takeIf { !it.isJsonNull }?.asString
                    ?: return Result.Err("missing_apk")

                Result.Ok(
                    Info(
                        versionCode = code,
                        versionName = obj.get("versionName")?.takeIf { !it.isJsonNull }?.asString
                            ?: code.toString(),
                        apkUrl = apk,
                        notes = obj.get("notes")?.takeIf { !it.isJsonNull }?.asString,
                        sha256 = obj.get("sha256")?.takeIf { !it.isJsonNull }?.asString
                    )
                )
            }
        } catch (e: Exception) {
            Result.Err(e.message ?: "network_error")
        }
    }

    fun download(context: Context, info: Info): Result<File> {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val file = File(dir, "controlparental-${info.versionCode}.apk")
        if (file.exists()) file.delete()

        val request = Request.Builder().url(info.apkUrl).build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return Result.Err("http_${response.code}")
                val body = response.body ?: return Result.Err("empty_body")
                file.outputStream().use { out -> body.byteStream().copyTo(out) }
            }

            if (!info.sha256.isNullOrBlank() &&
                !sha256(file).equals(info.sha256, ignoreCase = true)
            ) {
                file.delete()
                return Result.Err("hash_mismatch")
            }
            Result.Ok(file)
        } catch (e: Exception) {
            file.delete()
            Result.Err(e.message ?: "download_error")
        }
    }

    fun canInstall(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermission(context: Context) {
        try {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
    }

    fun install(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
