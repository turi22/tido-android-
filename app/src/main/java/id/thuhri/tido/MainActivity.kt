package id.thuhri.tido

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONObject
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingActions = mutableListOf<(MediaController) -> Unit>()

    companion object {
        private const val START_URL = "https://tidal.thuhri.my.id"
        private const val ALLOWED_HOST = "tidal.thuhri.my.id"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    1001
                )
            }
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0D0F14"))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                loadsImagesAutomatically = true
                userAgentString = "$userAgentString TidoAndroid/0.2"
            }

            addJavascriptInterface(TidoBridge(), "TidoNative")

            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase() ?: return false
                    if (scheme != "http" && scheme != "https") return false
                    if (uri.host.equals(ALLOWED_HOST, ignoreCase = true)) return false

                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
            }
        }

        setContentView(webView)
        connectController()

        PlaybackService.eventListener = { event, payloadJson ->
            mainHandler.post {
                try {
                    val js = "window.__tidoNativeEvent && window.__tidoNativeEvent(${JSONObject.quote(event)}, $payloadJson);"
                    webView.evaluateJavascript(js, null)
                } catch (_: Exception) {}
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })

        if (savedInstanceState == null) {
            webView.loadUrl(START_URL)
        } else {
            webView.restoreState(savedInstanceState)
        }
    }

    private fun connectController() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            try {
                val controller = future.get()
                mediaController = controller
                val queued = pendingActions.toList()
                pendingActions.clear()
                queued.forEach { it(controller) }
            } catch (_: Exception) {}
        }, ContextCompat.getMainExecutor(this))
    }

    private fun withController(action: (MediaController) -> Unit) {
        mainHandler.post {
            val controller = mediaController
            if (controller != null) {
                action(controller)
            } else {
                pendingActions.add(action)
            }
        }
    }

    private inner class TidoBridge {

        @JavascriptInterface
        fun isAvailable(): Boolean = true

        @JavascriptInterface
        fun getVersion(): String = "0.2-media3"

        @JavascriptInterface
        fun playUrl(url: String, title: String, artist: String, coverUrl: String, trackId: String) {
            val args = Bundle().apply {
                putString("url", url)
                putString("title", title)
                putString("artist", artist)
                putString("cover", coverUrl)
                putString("trackId", trackId)
            }
            withController {
                it.sendCustomCommand(SessionCommand(PlaybackService.CMD_PLAY_URL, Bundle.EMPTY), args)
            }
        }

        @JavascriptInterface
        fun playDash(mpdXml: String, title: String, artist: String, coverUrl: String, trackId: String) {
            val file = File(cacheDir, "tido_${System.currentTimeMillis()}.mpd")
            file.writeText(mpdXml, Charsets.UTF_8)
            val oldFiles = cacheDir.listFiles { f -> f.name.startsWith("tido_") && f.name.endsWith(".mpd") }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(2)
                ?: emptyList()
            oldFiles.forEach { try { it.delete() } catch (_: Exception) {} }

            val args = Bundle().apply {
                putString("mpdPath", file.absolutePath)
                putString("title", title)
                putString("artist", artist)
                putString("cover", coverUrl)
                putString("trackId", trackId)
            }
            withController {
                it.sendCustomCommand(SessionCommand(PlaybackService.CMD_PLAY_DASH, Bundle.EMPTY), args)
            }
        }

        @JavascriptInterface
        fun play() {
            withController { it.play() }
        }

        @JavascriptInterface
        fun pause() {
            withController { it.pause() }
        }

        @JavascriptInterface
        fun seekToMs(positionMs: Long) {
            withController { it.seekTo(positionMs.coerceAtLeast(0L)) }
        }

        @JavascriptInterface
        fun stop() {
            withController {
                it.sendCustomCommand(SessionCommand(PlaybackService.CMD_STOP, Bundle.EMPTY), Bundle.EMPTY)
            }
        }

        @JavascriptInterface
        fun getPositionMs(): Long = PlaybackService.positionMs

        @JavascriptInterface
        fun getDurationMs(): Long = PlaybackService.durationMs

        @JavascriptInterface
        fun isPlaying(): Boolean = PlaybackService.isPlayingState

        @JavascriptInterface
        fun hasSource(): Boolean = PlaybackService.hasSource

        @JavascriptInterface
        fun getAudioSessionId(): Int = PlaybackService.audioSessionId

        @JavascriptInterface
        fun getStateJson(): String {
            return JSONObject()
                .put("playing", PlaybackService.isPlayingState)
                .put("positionMs", PlaybackService.positionMs)
                .put("durationMs", PlaybackService.durationMs)
                .put("trackId", PlaybackService.activeTrackId)
                .put("hasSource", PlaybackService.hasSource)
                .put("audioSessionId", PlaybackService.audioSessionId)
                .toString()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onDestroy() {
        PlaybackService.eventListener = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        mediaController = null
        webView.destroy()
        super.onDestroy()
    }
}
