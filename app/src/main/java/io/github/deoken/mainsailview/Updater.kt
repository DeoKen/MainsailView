package io.github.deoken.mainsailview

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Looks for a newer version among the app's GitHub releases and tells the user, who downloads
 * and installs it from the release page. The app doesn't install anything itself: an app that
 * can install apps makes Play Protect flag it as possibly harmful.
 *
 * Releases are tagged v0.3.<build number>; the build number is the app's versionCode. Builds
 * made outside the "Build APK" workflow have build number 1 and never look for updates.
 */
object Updater {
    private const val LATEST = "https://api.github.com/repos/DeoKen/MainsailView/releases/latest"
    private const val RELEASES = "https://github.com/DeoKen/MainsailView/releases/latest"
    private const val CHECK_EVERY_MS = 12 * 60 * 60_000L
    private const val CHANNEL_ID = "updates"
    private const val NOTIFICATION_ID = 2

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val http by lazy { OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).build() }

    val isReleaseBuild get() = BuildConfig.VERSION_CODE > 1

    enum class State { IDLE, CHECKING, UP_TO_DATE, FAILED }

    /** What the last check led to; a newer release is told by [availableVersion]. Main thread only. */
    var state = State.IDLE
        private set
    var error = ""
        private set

    /** Called on the main thread when [state] or [availableVersion] changed. */
    var onChange: (() -> Unit)? = null

    private fun buildNumber(name: String) = name.substringAfterLast('.').toIntOrNull() ?: 0

    /** The newest release found that is newer than this app, e.g. "0.3.26", or null. */
    fun availableVersion(context: Context): String? =
        Prefs.availableUpdate(context)?.takeIf { buildNumber(it) > BuildConfig.VERSION_CODE }

    /** The automatic check, twice a day at most. */
    fun checkInBackground(context: Context) {
        if (!Prefs.autoUpdate(context)) return
        val since = System.currentTimeMillis() - Prefs.lastUpdateCheck(context)
        if (since in 0 until CHECK_EVERY_MS) return
        check(context)
    }

    /** Looks for a newer release, and notifies the user once about each new one. */
    fun check(context: Context) {
        if (!isReleaseBuild || state == State.CHECKING) return
        val app = context.applicationContext
        set(State.CHECKING)
        executor.execute {
            try {
                File(app.cacheDir, "update").deleteRecursively() // left by versions that installed updates
                val version = fetchLatest()
                Prefs.setLastUpdateCheck(app, System.currentTimeMillis())
                val newer = version != null && buildNumber(version) > BuildConfig.VERSION_CODE
                main.post {
                    Prefs.setAvailableUpdate(app, if (newer) version else null)
                    if (newer && Prefs.notifiedUpdate(app) != version) {
                        Diag.log("Update $version is available")
                        Prefs.setNotifiedUpdate(app, version!!)
                        notifyAvailable(app, version)
                    }
                    set(if (newer) State.IDLE else State.UP_TO_DATE)
                }
            } catch (e: Exception) {
                Diag.log("Update check failed: ${e.message ?: e.javaClass.simpleName}")
                main.post { set(State.FAILED, e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    private fun set(new: State, message: String = "") {
        state = new
        error = message
        onChange?.invoke()
    }

    /** The latest release's version, or null if nothing was released yet. */
    private fun fetchLatest(): String? =
        http.newCall(Request.Builder().url(LATEST).header("Accept", "application/vnd.github+json").build()).execute().use {
            if (it.code == 404) return null
            if (!it.isSuccessful) throw IOException("GitHub answered HTTP ${it.code}")
            JSONObject(it.body?.string().orEmpty()).getString("tag_name").removePrefix("v")
        }

    private fun releasePage() = Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Opens the latest release in the browser, where the APK is downloaded and installed. */
    fun openReleasePage(context: Context) {
        try {
            context.startActivity(releasePage())
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, R.string.no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun notifyAvailable(context: Context, version: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.pref_app_version), NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(context, 2, releasePage(), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.update_available_title, version))
                .setContentText(context.getString(R.string.update_tap_download))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
        )
    }
}
