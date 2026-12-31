package com.cutbypham.tinymanga

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import eu.kanade.tachiyomi.network.NetworkHelper
import okhttp3.Request
import org.json.JSONObject
import java.io.File

data class AppReleaseInfo(
    val tagName: String,
    val versionName: String,
    val notes: String,
    val htmlUrl: String,
    val apkUrl: String?,
    val apkName: String?
)

/**
 * Checks GitHub Releases for newer tiny-manga APKs and posts a local update notification.
 */
object AppUpdateChecker {
    private const val PREFS_NAME = "tiny_manga_prefs"
    private const val KEY_LAST_CHECK_MS = "last_app_update_check_ms"
    private const val KEY_LAST_NOTIFIED_TAG = "last_app_update_notified_tag"
    private const val CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
    private const val RELEASES_API = "https://api.github.com/repos/cutbypham/tiny-manga/releases/latest"
    private const val CHANNEL_ID = "tiny_manga_updates"
    private const val NOTIFICATION_ID = 3001

    const val EXTRA_SHOW_UPDATE_DIALOG = "extra_show_update_dialog"

    @Volatile var pendingRelease: AppReleaseInfo? = null

    fun checkLatestRelease(context: Context, force: Boolean = false): Result<AppReleaseInfo?> = runCatching {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && (now - prefs.getLong(KEY_LAST_CHECK_MS, 0L)) < CHECK_INTERVAL_MS) {
            return@runCatching pendingRelease
        }

        val req = Request.Builder()
            .url(RELEASES_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "tiny-manga/${BuildConfig.VERSION_NAME}")
            .build()

        val body = NetworkHelper.client.newCall(req).execute().use { resp ->
            if (resp.code == 404) {
                prefs.edit().putLong(KEY_LAST_CHECK_MS, now).apply()
                pendingRelease = null
                return@runCatching null
            }
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }

        prefs.edit().putLong(KEY_LAST_CHECK_MS, now).apply()
        val obj = JSONObject(body)
        val tag = obj.optString("tag_name", "").trim()
        if (tag.isBlank()) return@runCatching null
        val remoteVer = tag.removePrefix("v").removePrefix("V")
        val notes = obj.optString("body", "").trim()
        val htmlUrl = obj.optString("html_url", "https://github.com/cutbypham/tiny-manga/releases")

        var apkUrl: String? = null
        var apkName: String? = null
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val n = a.optString("name", "")
                if (n.endsWith(".apk", ignoreCase = true)) {
                    apkUrl = a.optString("browser_download_url", "").ifBlank { null }
                    apkName = n
                    break
                }
            }
        }

        if (isNewerVersion(remoteVer, BuildConfig.VERSION_NAME)) {
            val info = AppReleaseInfo(
                tagName = tag,
                versionName = remoteVer,
                notes = notes,
                htmlUrl = htmlUrl,
                apkUrl = apkUrl,
                apkName = apkName
            )
            pendingRelease = info
            val lastNotified = prefs.getString(KEY_LAST_NOTIFIED_TAG, "")
            if (force || lastNotified != tag) {
                showUpdateNotification(context, info)
                prefs.edit().putString(KEY_LAST_NOTIFIED_TAG, tag).apply()
            }
            info
        } else {
            pendingRelease = null
            null
        }
    }

    fun isNewerVersion(remote: String, current: String): Boolean {
        val rParts = remote.removePrefix("v").removePrefix("V").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val cParts = current.removePrefix("v").removePrefix("V").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val c = cParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    fun showUpdateNotification(context: Context, info: AppReleaseInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "App Updates",
            NotificationManager.IMPORTANCE_DEFAULT
        )
        nm.createNotificationChannel(channel)

        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_SHOW_UPDATE_DIALOG, true)
        }
        val pi = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("tiny-manga ${info.tagName} available")
            .setContentText("Tap to download and install from GitHub Releases")
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        runCatching { nm.notify(NOTIFICATION_ID, notif) }
    }

    fun downloadApk(context: Context, info: AppReleaseInfo): Result<File> = runCatching {
        ImageCache.cleanupTempApks(context)
        val url = info.apkUrl ?: error("No APK asset attached to ${info.tagName}")
        val outDir = File(context.cacheDir, "ext_apks").apply { mkdirs() }
        val fileName = info.apkName?.ifBlank { null } ?: "tiny-manga-${info.tagName}.apk"
        val outFile = File(outDir, fileName)
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "tiny-manga/${BuildConfig.VERSION_NAME}")
            .build()
        NetworkHelper.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            resp.body?.byteStream()?.use { input ->
                outFile.outputStream().use { output -> input.copyTo(output) }
            } ?: error("Empty APK body")
        }
        outFile
    }
}
