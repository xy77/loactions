package com.yuan.appmdm.guard

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

class SilentUpdater(private val context: Context) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun checkAndInstallIfNeeded(config: GuardConfig, remote: RemoteSyncConfig): Boolean =
        withContext(Dispatchers.IO) {
            val targetCode = remote.latestVersionCode
            val apkUrl = remote.apkDownloadUrl.trim()
            if (targetCode <= BuildConfig.VERSION_CODE || apkUrl.isBlank()) {
                return@withContext false
            }

            val updateDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val apkFile = File(updateDir, "yuan_v${targetCode}.apk")

            val downloaded = runCatching {
                val req = Request.Builder().url(apkUrl).get().build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val body = resp.body ?: return@use false
                    apkFile.outputStream().use { out ->
                        body.byteStream().copyTo(out)
                    }
                    apkFile.exists() && apkFile.length() > 100_000L
                }
            }.getOrDefault(false)

            if (!downloaded) return@withContext false

            installSilently(apkFile)
        }

    private fun installSilently(apkFile: File): Boolean {
        return runCatching {
            val packageInstaller = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
            }
            val sessionId = packageInstaller.createSession(params)
            val session = packageInstaller.openSession(sessionId)

            session.use { s ->
                apkFile.inputStream().use { input ->
                    s.openWrite("yuan_update.apk", 0, apkFile.length()).use { output ->
                        input.copyTo(output)
                        s.fsync(output)
                    }
                }
                val callbackIntent = Intent(context, GuardReceiver::class.java).apply {
                    action = "${context.packageName}.ACTION_INSTALL_RESULT"
                }
                val pendingIntent = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    callbackIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                s.commit(pendingIntent.intentSender)
            }
            true
        }.getOrDefault(false)
    }
}
