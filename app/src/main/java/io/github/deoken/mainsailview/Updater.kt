package io.github.deoken.mainsailview

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import androidx.core.content.pm.PackageInfoCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Updates the app from its GitHub releases. A new version is downloaded while the app is open
 * and installed when the app next closes, so an update never interrupts a connection. Android
 * itself only accepts an update signed with the same key as the installed app.
 *
 * Releases are tagged v0.3.<build number>; the build number is the app's versionCode. Builds
 * made outside the "Build APK" workflow have build number 1 and never update themselves.
 */
object Updater {
    private const val LATEST = "https://api.github.com/repos/DeoKen/MainsailView/releases/latest"
    private const val CHECK_EVERY_MS = 12 * 60 * 60_000L

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val http by lazy { OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).build() }

    val isReleaseBuild get() = BuildConfig.VERSION_CODE > 1

    enum class State { IDLE, CHECKING, UP_TO_DATE, FAILED }

    /** What the last check led to; a downloaded update is told by [readyVersion]. Main thread only. */
    var state = State.IDLE
        private set
    var error = ""
        private set

    /** Called on the main thread when [state] or [readyVersion] changed. */
    var onChange: (() -> Unit)? = null

    private fun dir(context: Context) = File(context.cacheDir, "update")

    private fun buildNumber(name: String) = name.substringAfterLast('.').toIntOrNull() ?: 0

    /** The downloaded update waiting to be installed, named by its version, e.g. "0.3.25". */
    private fun readyFile(context: Context): File? = dir(context).listFiles()
        ?.filter { !it.name.endsWith(".part") && buildNumber(it.name) > BuildConfig.VERSION_CODE }
        ?.maxByOrNull { buildNumber(it.name) }

    fun readyVersion(context: Context): String? = readyFile(context)?.name

    fun canInstall(context: Context) = context.packageManager.canRequestPackageInstalls()

    /** Opens Android's "Install unknown apps" switch for this app. */
    fun requestPermission(context: Context) = context.startActivity(
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
    )

    /** The automatic check, twice a day at most. */
    fun checkInBackground(context: Context) {
        if (!Prefs.autoUpdate(context)) return
        val since = System.currentTimeMillis() - Prefs.lastUpdateCheck(context)
        if (since in 0 until CHECK_EVERY_MS) return
        check(context)
    }

    /** Looks for a newer release and downloads it. */
    fun check(context: Context) {
        if (!isReleaseBuild || state == State.CHECKING) return
        val app = context.applicationContext
        set(State.CHECKING)
        executor.execute {
            try {
                val found = fetchLatest(app)
                Prefs.setLastUpdateCheck(app, System.currentTimeMillis())
                main.post { set(if (found) State.IDLE else State.UP_TO_DATE) }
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

    /** Returns whether a newer version is now downloaded. */
    private fun fetchLatest(app: Context): Boolean {
        val release = http.newCall(Request.Builder().url(LATEST).header("Accept", "application/vnd.github+json").build()).execute().use {
            if (it.code == 404) return false // nothing released yet
            if (!it.isSuccessful) throw IOException("GitHub answered HTTP ${it.code}")
            JSONObject(it.body?.string().orEmpty())
        }
        val version = release.getString("tag_name").removePrefix("v")
        dir(app).listFiles()?.forEach { if (it.name != version || buildNumber(version) <= BuildConfig.VERSION_CODE) it.delete() }
        if (buildNumber(version) <= BuildConfig.VERSION_CODE) return false
        val target = File(dir(app), version)
        if (target.exists()) return true

        val assets = release.getJSONArray("assets")
        val asset = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.getString("name").endsWith(".apk") }
            ?: throw IOException("release $version has no APK")
        dir(app).mkdirs()
        val part = File(dir(app), "$version.part")
        try {
            download(asset.getString("browser_download_url"), part, asset.optString("digest"))
            val info = app.packageManager.getPackageArchiveInfo(part.path, 0) ?: throw IOException("the downloaded APK is unreadable")
            if (info.packageName != app.packageName || PackageInfoCompat.getLongVersionCode(info) <= BuildConfig.VERSION_CODE) {
                throw IOException("the downloaded APK isn't a newer version of this app")
            }
            if (!part.renameTo(target)) throw IOException("couldn't store the update")
        } finally {
            part.delete()
        }
        Diag.log("Downloaded update $version")
        return true
    }

    private fun download(url: String, target: File, digest: String) {
        val sha = MessageDigest.getInstance("SHA-256")
        http.newCall(Request.Builder().url(url).build()).execute().use { response ->
            val body = response.body
            if (!response.isSuccessful || body == null) throw IOException("download: HTTP ${response.code}")
            target.outputStream().use { out ->
                val input = body.byteStream()
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    sha.update(buffer, 0, n)
                }
            }
        }
        val actual = "sha256:" + sha.digest().joinToString("") { "%02x".format(it) }
        if (digest.startsWith("sha256:") && !digest.equals(actual, ignoreCase = true)) throw IOException("the download is damaged")
    }

    /**
     * As the app closes: installs a waiting update, calling [then] once Android has it (or it
     * failed). Returns false, without calling [then], when there is nothing to install.
     */
    fun installOnClose(context: Context, then: () -> Unit): Boolean {
        // Before Android 12 every install asks the user, which makes no sense while closing.
        if (Build.VERSION.SDK_INT < 31 || !Prefs.autoUpdate(context) || !canInstall(context) || readyFile(context) == null) return false
        install(context, then)
        return true
    }

    /** Hands the waiting update to Android. If that works, Android closes the app and replaces it. */
    fun install(context: Context, then: () -> Unit = {}) {
        val app = context.applicationContext
        val file = readyFile(app) ?: return then()
        executor.execute {
            try {
                Diag.log("Installing update ${file.name}")
                val installer = app.packageManager.packageInstaller
                installer.mySessions.forEach { // earlier, unfinished tries
                    try {
                        installer.abandonSession(it.sessionId)
                    } catch (e: SecurityException) {
                        // Already finished.
                    }
                }
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(app.packageName)
                    setSize(file.length())
                    if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
                installer.openSession(installer.createSession(params)).use { session ->
                    session.openWrite("app.apk", 0, file.length()).use { out ->
                        file.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                    val result = PendingIntent.getBroadcast(
                        app, 0, Intent(app, UpdateReceiver::class.java).putExtra(UpdateReceiver.EXTRA_VERSION, file.name),
                        // Android adds the result to it, so it has to be mutable.
                        PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                    )
                    session.commit(result.intentSender)
                }
            } catch (e: Exception) {
                Diag.log("Couldn't install the update: ${e.message ?: e.javaClass.simpleName}")
                main.post { set(State.FAILED, e.message ?: e.javaClass.simpleName) }
            }
            main.post(then)
        }
    }

    /** Android refused [version]: forget the file, so the next check downloads it afresh. */
    fun discard(context: Context, version: String) {
        File(dir(context), version).delete()
        onChange?.invoke()
    }
}

/** Told by Android how installing an update went. */
class UpdateReceiver : BroadcastReceiver() {
    companion object {
        const val EXTRA_VERSION = "version"
        private const val CHANNEL_ID = "updates"
        private const val NOTIFICATION_ID = 2
    }

    override fun onReceive(context: Context, intent: Intent) {
        val version = intent.getStringExtra(EXTRA_VERSION).orEmpty()
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_SUCCESS -> Diag.log("Updated to $version")
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) ?: return
                if (App.instance.isInForeground) context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                else notifyConfirm(context, version, confirm)
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> Diag.log("Update $version not installed: $message")
            else -> {
                Diag.log("Update $version failed: $message")
                Updater.discard(context, version)
                if (App.instance.isInForeground) {
                    Toast.makeText(context, context.getString(R.string.update_failed, message), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Android wants the user to confirm, but the app isn't on screen to ask. */
    private fun notifyConfirm(context: Context, version: String, confirm: Intent) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.pref_app_version), NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(context, 2, confirm, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.update_ready_title, version))
                .setContentText(context.getString(R.string.update_tap_install))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
        )
    }
}
