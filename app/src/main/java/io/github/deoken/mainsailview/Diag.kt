package io.github.deoken.mainsailview

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A small on-device connection log (Settings → Connection log): app lifecycle, page loads
 * and crashes, and Mainsail's websocket opening/closing, so a disconnect can be traced to
 * its real cause. Kept in the app's private storage, capped to the last few hundred lines.
 */
object Diag {
    private const val MAX_BYTES = 64_000L
    private const val KEEP_LINES = 400

    private val lock = Any()
    private var file: File? = null
    private val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    fun init(context: Context) {
        file = File(context.filesDir, "connection.log")
    }

    fun log(message: String) = synchronized(lock) {
        val f = file ?: return@synchronized
        try {
            f.appendText("${time.format(Date())}  $message\n")
            if (f.length() > MAX_BYTES) f.writeText(f.readLines().takeLast(KEEP_LINES).joinToString("\n", postfix = "\n"))
        } catch (e: IOException) {
            // Logging must never break the app.
        }
    }

    /** Notes why the app's previous process ended, as Android recorded it. */
    fun logLastExit(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        val exit = context.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(context.packageName, 0, 10)
            .firstOrNull { it.processName == context.packageName } ?: return // not the page's own processes
        val reason = when (exit.reason) {
            ApplicationExitInfo.REASON_ANR -> "it stopped responding"
            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> "it crashed"
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "something it depends on was closed"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Android closed it for using too much battery or memory"
            ApplicationExitInfo.REASON_EXIT_SELF -> "it closed itself"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "Android closed it to free memory"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "one of its permissions changed"
            ApplicationExitInfo.REASON_SIGNALED -> if (exit.status == 9) "it closed itself or was killed (signal 9)" else "signal ${exit.status}"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "closed or stopped by the user"
            14 -> "Android froze it and then had to close it" // REASON_FREEZER, Android 14
            16 -> "the app was updated" // REASON_PACKAGE_UPDATED, Android 14
            else -> "reason ${exit.reason}"
        }
        val detail = exit.description?.let { " ($it)" }.orEmpty()
        val at = synchronized(lock) { time.format(Date(exit.timestamp)) }
        log("Last time it ended at $at: $reason$detail")
    }

    fun read(): String = synchronized(lock) {
        try {
            file?.takeIf { it.exists() }?.readText().orEmpty()
        } catch (e: IOException) {
            ""
        }
    }

    fun clear() = synchronized(lock) {
        file?.delete()
        Unit
    }
}
