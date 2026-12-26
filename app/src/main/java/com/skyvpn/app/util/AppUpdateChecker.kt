package com.skyvpn.app.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.skyvpn.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class AppUpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val message: String
)

object AppUpdateChecker {
    const val UpdateInfoUrl = "https://panel.skynetvpn.biz.id/download/apk/update.json"
    const val DefaultApkUrl = "https://panel.skynetvpn.biz.id/download/apk/skynetvpn.apk"

    private const val ConnectTimeoutMs = 8000
    private const val ReadTimeoutMs = 8000

    /** Cek update tiap aplikasi dibuka. Null bila sudah terbaru atau gagal jaringan. */
    suspend fun checkForUpdate(context: Context): AppUpdateInfo? = withContext(Dispatchers.IO) {
        runCatching {
            fetchUpdateInfo()?.takeIf { it.versionCode > BuildConfig.VERSION_CODE }
        }.getOrNull()
    }

    fun openDownload(context: Context, apkUrl: String = DefaultApkUrl): Boolean {
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(apkUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.isSuccess
    }

    private fun fetchUpdateInfo(): AppUpdateInfo? {
        val connection = (URL(UpdateInfoUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = ConnectTimeoutMs
            readTimeout = ReadTimeoutMs
            setRequestProperty("Accept", "application/json")
        }

        return try {
            if (connection.responseCode !in 200..299) return null

            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val latestVersionCode = json.optInt("versionCode", -1)

            if (latestVersionCode <= 0) return null

            AppUpdateInfo(
                versionCode = latestVersionCode,
                versionName = json.optString("versionName", "Versi $latestVersionCode"),
                apkUrl = json.optString("apkUrl", DefaultApkUrl).ifBlank { DefaultApkUrl },
                message = json.optString("message", "Update terbaru tersedia")
            )
        } finally {
            connection.disconnect()
        }
    }
}
