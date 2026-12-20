package com.yuan.appmdm.guard

import android.app.Application
import android.content.Context
import android.os.Process
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File

class YuanApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val systemHandler = Thread.getDefaultUncaughtExceptionHandler() ?: return
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                if (error !is OutOfMemoryError) CrashDetails.record(this, error)
            } catch (_: Throwable) {
                // A failed diagnostic write must never replace the original exception.
            } finally {
                systemHandler.uncaughtException(thread, error)
            }
        }
    }
}

/** Keep only the most recent failure. Never store exception messages, UI text or network data. */
internal object CrashDetails {
    private fun file(context: Context) = AtomicFile(
        File(context.createDeviceProtectedStorageContext().noBackupFilesDir, "last_exception.json")
    )

    @Synchronized
    fun record(context: Context, error: Throwable) {
        val causes = generateSequence(error) { it.cause }.take(8).toList().asReversed()
        val frames = causes.asSequence().flatMap { it.stackTrace.asSequence() }
            .filter { it.className.startsWith(BuildConfig.APPLICATION_ID + ".") }
            .take(3).joinToString("\n") { frame ->
                val name = frame.className.substringAfterLast('.')
                "$name.${frame.methodName} · ${frame.fileName ?: "?"}:${frame.lineNumber}"
            }
        val data = JSONObject().put("at", System.currentTimeMillis()).put("pid", Process.myPid())
            .put("version", BuildConfig.VERSION_NAME).put("type", causes.first().javaClass.name)
            .put("frames", frames).toString().toByteArray()
        val target = file(context)
        val output = target.startWrite()
        try {
            output.write(data)
            target.finishWrite(output)
        } catch (e: Exception) {
            target.failWrite(output)
            throw e
        }
    }

    @Synchronized
    fun read(context: Context): JSONObject? = runCatching {
        val target = file(context)
        if (!target.baseFile.exists()) return null
        JSONObject(String(target.readFully()))
    }.getOrNull()
}
