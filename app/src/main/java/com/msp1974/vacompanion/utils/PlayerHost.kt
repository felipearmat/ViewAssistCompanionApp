package com.msp1974.vacompanion.utils

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.msp1974.vacompanion.sendspin.SendspinNowPlaying
import com.msp1974.vacompanion.settings.APPConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber

/**
 * Hosts a music player web page (player_url, from HA: e.g. a Spotify Connect speaker built on
 * the Spotify Web Playback SDK) in a WebView of its own, apart from the dashboard and the chat.
 * It lives as long as the app, is never paused, may autoplay and play DRM media (https only),
 * and reloads itself when the page fails or its renderer dies (backing off up to 5 min).
 * The page tells the app what it plays through window.VacaPlayer.estado(json); the app counts
 * that as music (threshold, own playback) and lowers it while the assistant listens via
 * window.VacaPlayerDuck(volume 0..1), if the page defines it.
 *
 * player_url may carry a secret in its fragment (#k=...): never logged; only the part before
 * '#' ever is.
 */
@SuppressLint("StaticFieldLeak")
object PlayerHost {
    enum class State { OFF, LOADING, READY, ERROR }

    private val main = Handler(Looper.getMainLooper())
    private var config: APPConfig? = null
    private var appContext: Context? = null
    var view: WebView? = null
        private set(value) {
            field = value
            viewFlow.value = value
        }
    /** The player WebView, for the UI to keep it attached (invisible) to the screen. */
    val viewFlow = kotlinx.coroutines.flow.MutableStateFlow<WebView?>(null)
    private var url = ""
    private var retryMs = 5_000L
    private val reload = Runnable { load() }

    /** A page still loading after this long is stuck (e.g. WebView timers left paused). */
    private const val LOADING_TIMEOUT_MS = 30_000L
    private val loadingWatchdog = Runnable {
        if (state == State.LOADING) {
            // Timers are process-wide: if they were left paused, nothing in the page can run.
            view?.resumeTimers()
            scheduleReload("still loading after ${LOADING_TIMEOUT_MS / 1000} s")
        }
    }

    // Sign of life: a page that calls window.VacaPlayer.vivo() (every minute) and then stops for
    // ALIVE_TIMEOUT_MS is frozen or stuck, though nothing failed that the WebView would report.
    private const val ALIVE_TIMEOUT_MS = 5 * 60_000L
    private const val ALIVE_CHECK_MS = 60_000L
    @Volatile private var lastAliveAt = 0L
    @Volatile private var pageSendsAlive = false
    private val aliveWatchdog = object : Runnable {
        override fun run() {
            if (url.isEmpty()) return
            val silentMs = android.os.SystemClock.elapsedRealtime() - lastAliveAt
            if (pageSendsAlive && state == State.READY && silentMs > ALIVE_TIMEOUT_MS) {
                view?.resumeTimers()
                pageSendsAlive = false
                scheduleReload("no sign of life from the page for ${silentMs / 60_000} min")
            }
            main.postDelayed(this, ALIVE_CHECK_MS)
        }
    }

    // Page log lines sent to HA (status player_log), at most this many per 10 min.
    private const val LOG_MAX_PER_WINDOW = 30
    private const val LOG_WINDOW_MS = 10 * 60_000L
    private var logWindowStart = 0L
    private var logSent = 0

    private fun forwardLog(line: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - logWindowStart > LOG_WINDOW_MS) { logWindowStart = now; logSent = 0 }
        if (++logSent > LOG_MAX_PER_WINDOW) return
        config?.eventBroadcaster?.notifyEvent(Event("playerLog", "", line.take(300)))
    }

    /** True while a player page is wanted: its WebView must keep running. */
    val isActive: Boolean get() = url.isNotEmpty() && state != State.OFF

    /**
     * Pauses [webView] while it is not visible. WebView.pauseTimers() is process-wide - it would
     * freeze the player page too - so the timers are only paused when no player is active.
     */
    fun pauseHidden(webView: WebView) {
        webView.onPause()
        if (!isActive) webView.pauseTimers()
    }

    @Volatile var state = State.OFF
        private set
    @Volatile var lastError: String? = null
        private set

    /** Starts, restarts or stops the player for the current player_url; safe to call often. */
    fun apply(context: Context, config: APPConfig) {
        main.post {
            this.config = config
            appContext = context.applicationContext
            val wanted = config.playerUrl.trim()
            if (wanted == url && (wanted.isEmpty() || view != null)) return@post
            url = wanted
            main.removeCallbacks(reload)
            if (wanted.isEmpty()) {
                destroy()
                setState(State.OFF, null)
                return@post
            }
            if (!wanted.startsWith("https://")) {
                destroy()
                setState(State.ERROR, "player_url must be https")
                return@post
            }
            retryMs = 5_000L
            load()
        }
    }

    private fun safe(u: String) = u.substringBefore('#')

    private fun load() {
        val context = appContext ?: return
        val v = view ?: create(context).also { view = it }
        Timber.i("Player: loading ${safe(url)}")
        setState(State.LOADING, null)
        pageSendsAlive = false
        main.removeCallbacks(aliveWatchdog)
        main.postDelayed(aliveWatchdog, ALIVE_CHECK_MS)
        // Another WebView may have paused the (process-wide) timers before a player existed.
        v.resumeTimers()
        v.onResume()
        v.loadUrl(url)
        main.removeCallbacks(loadingWatchdog)
        main.postDelayed(loadingWatchdog, LOADING_TIMEOUT_MS)
    }

    private fun destroy() {
        main.removeCallbacks(loadingWatchdog)
        main.removeCallbacks(aliveWatchdog)
        view?.let {
            (it.parent as? android.view.ViewGroup)?.removeView(it)
            it.destroy()
        }
        view = null
    }

    private fun scheduleReload(reason: String) {
        setState(State.ERROR, reason)
        forwardLog("app: $reason")
        main.removeCallbacks(reload)
        Timber.w("Player: $reason; reloading in ${retryMs / 1000} s")
        main.postDelayed(reload, retryMs)
        retryMs = (retryMs * 2).coerceAtMost(300_000L)
    }

    private fun setState(new: State, error: String?) {
        state = new
        lastError = error
        if (new != State.READY && new != State.LOADING) config?.playerPlaying = false
        config?.eventBroadcaster?.notifyEvent(Event("playerState", "", new.name.lowercase()))
    }

    /**
     * Starts the page over in a fresh WebView now: asked by HA (action reload-player, e.g. when
     * Spotify no longer knows the device) or by the page itself (VacaPlayer.recarregar).
     */
    fun reloadNow(reason: String) {
        main.post {
            if (url.isEmpty()) return@post
            Timber.w("Player: reload now ($reason)")
            forwardLog("app: reload ($reason)")
            main.removeCallbacks(reload)
            destroy()
            retryMs = 5_000L
            load()
        }
    }

    /** Now-playing card button: "play"/"pause", "next", "previous" -> the page's VacaPlayerCmd. */
    fun command(command: String) {
        val action = when (command) {
            "play", "pause" -> "tocar_pausar"
            "next" -> "proxima"
            "previous" -> "anterior"
            else -> return
        }
        main.post {
            view?.evaluateJavascript("window.VacaPlayerCmd && window.VacaPlayerCmd('$action', null)", null)
        }
    }

    // The player page's volume as last set by ducking (1 = not ducked), and the ramp under way.
    private var duckVolume = 1f
    private var duckRamp: Runnable? = null

    /**
     * Lowers (true) or restores the player's own volume while the assistant listens or speaks,
     * over duck_attack_ms / duck_release_ms (at once when 0). Not lowered in measure mode.
     */
    fun duck(on: Boolean, level: Float) {
        main.post {
            if (view == null) return@post
            if (on && com.msp1974.vacompanion.audio.MeasureMode.active) return@post
            val target = if (on) level.coerceIn(0f, 1f) else 1f
            val ms = config?.let { if (on) it.duckAttackMs else it.duckReleaseMs } ?: 0
            duckRamp?.let { main.removeCallbacks(it) }
            duckRamp = null
            val from = duckVolume
            if (ms <= 0 || from == target) {
                setPageVolume(target)
                return@post
            }
            val steps = maxOf(1, ms / RAMP_STEP_MS.toInt())
            var i = 0
            val step = object : Runnable {
                override fun run() {
                    i++
                    setPageVolume(from + (target - from) * i / steps)
                    if (i < steps) main.postDelayed(this, RAMP_STEP_MS) else duckRamp = null
                }
            }
            duckRamp = step
            step.run()
        }
    }

    private fun setPageVolume(volume: Float) {
        duckVolume = volume
        view?.evaluateJavascript("window.VacaPlayerDuck && window.VacaPlayerDuck($volume)", null)
    }

    // Step of the ducking ramps of the player page (each step is one call into the page).
    private const val RAMP_STEP_MS = 50L

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(context: Context): WebView = WebView(context).apply {
        setBackgroundColor(Color.TRANSPARENT)
        isFocusable = false
        isClickable = false
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        addJavascriptInterface(Bridge(), "VacaPlayer")
        webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                // DRM for the music service's player; secure origins only.
                if (request.origin?.scheme == "https" &&
                    PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID in request.resources) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID))
                } else {
                    request.deny()
                }
            }

            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                Timber.tag("WebConsole").i("player ${message.messageLevel()} ${safe(message.sourceId())}:${message.lineNumber()} ${message.message()}")
                // The page's own lines ("[jarvis-spotify] ...") also go to HA, which keeps them
                // longer than the phone's log does.
                val text = message.message()
                if (text.startsWith("[jarvis-spotify]")) main.post { forwardLog(text) }
                return true
            }
        }
        webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                if (state == State.LOADING) {
                    retryMs = 5_000L
                    setState(State.READY, null)
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) scheduleReload("page error ${error.errorCode}: ${error.description}")
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // The renderer died (e.g. memory): start over with a fresh WebView.
                if (this@PlayerHost.view === view) {
                    (view.parent as? android.view.ViewGroup)?.removeView(view)
                    view.destroy()
                    this@PlayerHost.view = null
                }
                scheduleReload("renderer gone")
                return true
            }
        }
    }

    private class Bridge {
        /** The page gave up on its player (SDK error, off the air): start over in a fresh WebView. */
        @JavascriptInterface
        fun recarregar(motivo: String) {
            reloadNow("page: ${motivo.take(100)}")
        }

        /** Called by the page every minute while its script runs (see aliveWatchdog). */
        @JavascriptInterface
        fun vivo() {
            lastAliveAt = android.os.SystemClock.elapsedRealtime()
            pageSendsAlive = true
        }

        @JavascriptInterface
        fun estado(json: String) {
            runCatching {
                val p = Json.parseToJsonElement(json).jsonObject
                fun text(key: String) = p[key]?.jsonPrimitive?.contentOrNull.orEmpty()
                fun number(key: String) = p[key]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()?.toLong() ?: 0L
                val playing = p["tocando"]?.jsonPrimitive?.booleanOrNull ?: false
                config?.playerPlaying = playing
                config?.playerTitle = listOf(text("artista"), text("titulo")).filter { it.isNotEmpty() }.joinToString(" - ")
                // The same now-playing card as Sendspin's: shown while a track is loaded (also
                // paused, to resume it), gone when the page reports no title.
                val nowPlaying = SendspinNowPlaying(
                    title = text("titulo"),
                    artist = text("artista"),
                    album = text("album"),
                    artworkUrl = text("capa").ifEmpty { null },
                    durationMs = number("duracao_ms"),
                    positionMs = number("posicao_ms"),
                    positionAtMs = android.os.SystemClock.elapsedRealtime(),
                    active = text("titulo").isNotEmpty() || text("artista").isNotEmpty(),
                    playing = playing,
                    commands = setOf(if (playing) "pause" else "play", "next", "previous"),
                )
                config?.eventBroadcaster?.notifyEvent(Event("playerNowPlaying", "", nowPlaying))
            }.onFailure { Timber.w("Player: bad estado(): ${it.message}") }
        }
    }
}
