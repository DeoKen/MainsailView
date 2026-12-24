package io.github.deoken.mainsailview

import android.content.Context
import android.os.Handler
import android.os.Looper
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** What a printer is doing. UNKNOWN: not asked yet, starting up, or it wants a login first. */
enum class PrintState {
    UNKNOWN, OFFLINE, ERROR, IDLE, PRINTING, PAUSED;

    val isActive get() = this == PRINTING || this == PAUSED
}

/**
 * Asks Moonraker (through the same address Mainsail is served from) what each printer is
 * doing: for the dots on the printer tabs while the app is open, and to keep the app open in
 * the background during a print. Runs apart from the page, which only knows its own printer.
 */
object PrinterStatus {
    private const val INTERVAL_MS = 10_000L

    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().callTimeout(6, TimeUnit.SECONDS).build()

    // By address, so an edited printer starts over. Main thread only.
    private val shown = mutableMapOf<String, PrintState>()
    private val lastReached = mutableMapOf<String, PrintState>()

    /** Called on the main thread when a printer's shown state changed. */
    var onChange: (() -> Unit)? = null

    /** The state to show for [printer]; one missed answer doesn't make it OFFLINE yet. */
    fun of(printer: Printer): PrintState = shown[printer.url] ?: PrintState.UNKNOWN

    /** What [printer] was doing when it last answered. */
    fun lastReached(printer: Printer): PrintState = lastReached[printer.url] ?: PrintState.UNKNOWN

    /** Checks every printer now and every few seconds until [stop]. */
    fun start(context: Context) {
        val app = context.applicationContext
        stop()
        val poll = object : Runnable {
            override fun run() {
                Prefs.printers(app).forEach { check(it) {} }
                main.postDelayed(this, INTERVAL_MS)
            }
        }
        polling = poll
        poll.run()
    }

    fun stop() {
        polling?.let { main.removeCallbacks(it) }
        polling = null
    }

    private var polling: Runnable? = null
    private val missed = mutableSetOf<String>()

    /** Asks [printer] once; [done] gets the plain answer on the main thread. */
    fun check(printer: Printer, done: (PrintState) -> Unit) {
        val url = endpoint(printer.url, "/printer/objects/query?webhooks=state&print_stats=state")
        if (url == null) {
            done(PrintState.UNKNOWN)
            return
        }
        get(url) { code, body, _ ->
            val state = if (code == null) PrintState.OFFLINE else parse(code, body)
            note(printer.url, state)
            done(state)
        }
    }

    private fun note(url: String, state: PrintState) {
        val firstMiss = state == PrintState.OFFLINE && missed.add(url)
        if (state != PrintState.OFFLINE) {
            missed.remove(url)
            lastReached[url] = state
        }
        // Wi-Fi may still be waking up: only a second miss in a row counts.
        if (firstMiss || shown[url] == state) return
        shown[url] = state
        onChange?.invoke()
    }

    private fun parse(code: Int, body: String): PrintState {
        if (code == 401 || code == 403) return PrintState.UNKNOWN
        val json = try {
            JSONObject(body)
        } catch (e: JSONException) {
            return PrintState.OFFLINE // the web server answers, but Moonraker behind it doesn't
        }
        // Moonraker answers with an error while Klipper itself isn't running.
        val status = json.optJSONObject("result")?.optJSONObject("status")
            ?: return if (json.has("error")) PrintState.ERROR else PrintState.OFFLINE
        return when (status.optJSONObject("webhooks")?.optString("state")) {
            "error", "shutdown" -> PrintState.ERROR
            "ready" -> when (status.optJSONObject("print_stats")?.optString("state")) {
                "printing" -> PrintState.PRINTING
                "paused" -> PrintState.PAUSED
                else -> PrintState.IDLE
            }
            else -> PrintState.UNKNOWN
        }
    }

    // --- "Test connection" when adding a printer ---

    /** Tries [address] and reports, on the main thread, a sentence for the user and whether it works. */
    fun test(context: Context, address: String, done: (message: String, ok: Boolean) -> Unit) {
        val app = context.applicationContext
        val info = endpoint(address, "/server/info")
        val page = endpoint(address, "/config.json")
        if (info == null || page == null) {
            done(app.getString(R.string.test_bad_address), false)
            return
        }
        get(info) { code, body, error ->
            val result = try {
                JSONObject(body).optJSONObject("result")
            } catch (e: JSONException) {
                null
            }
            when {
                code == null -> done(app.getString(R.string.test_unreachable, error), false)
                code == 401 || code == 403 -> done(app.getString(R.string.test_login), true)
                result == null -> done(app.getString(R.string.test_not_moonraker, code), false)
                // Moonraker's own port answers too, but Mainsail isn't there. Mainsail serves a config.json.
                else -> get(page) { pageCode, _, _ ->
                    if (pageCode == 200) {
                        done(app.getString(R.string.test_ok, result.optString("klippy_state", "?"), result.optString("moonraker_version", "?")), true)
                    } else {
                        done(app.getString(R.string.test_no_mainsail), false)
                    }
                }
            }
        }
    }

    // --- Requests ---

    private fun endpoint(address: String, path: String): HttpUrl? =
        Prefs.normalizeUrl(address)?.toHttpUrlOrNull()?.resolve(path)

    /** GETs [url]; [done] runs on the main thread with a null code when there was no answer. */
    private fun get(url: HttpUrl, done: (code: Int?, body: String, error: String) -> Unit) {
        http.newCall(Request.Builder().url(url).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                main.post { done(null, "", e.message ?: e.javaClass.simpleName) }
            }

            override fun onResponse(call: Call, response: Response) {
                val body = try {
                    response.use { it.body?.string().orEmpty() }
                } catch (e: IOException) {
                    onFailure(call, e)
                    return
                }
                main.post { done(response.code, body, "") }
            }
        })
    }
}
