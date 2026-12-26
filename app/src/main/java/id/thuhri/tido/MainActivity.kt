package id.thuhri.tido

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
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

    private data class PendingLogin(val username: String, val password: String, val remember: Boolean)

    private lateinit var webView: WebView
    private lateinit var credentialStore: CredentialStore
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingActions = mutableListOf<(MediaController) -> Unit>()

    @Volatile private var isOnLoginPage: Boolean = false
    @Volatile private var pendingLogin: PendingLogin? = null

    companion object {
        private const val START_URL = "https://tidal.thuhri.my.id"
        private const val ALLOWED_HOST = "tidal.thuhri.my.id"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        credentialStore = CredentialStore(this)
        try {
            CookieManager.getInstance().setAcceptCookie(true)
        } catch (_: Exception) {}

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

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (!isAllowedUrl(url)) {
                        isOnLoginPage = false
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (view == null || !isAllowedUrl(url)) {
                        isOnLoginPage = false
                        return
                    }
                    flushCookies()
                    inspectPageAndHandleAuth(view)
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

    private fun isAllowedUrl(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        return try {
            val uri = Uri.parse(rawUrl)
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host.equals(ALLOWED_HOST, ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    private fun flushCookies() {
        try {
            CookieManager.getInstance().flush()
        } catch (_: Exception) {}
    }

    private fun inspectPageAndHandleAuth(view: WebView) {
        val detectJs = """
            (function () {
              var form = document.querySelector('form[action="/login"]');
              if (form) {
                var hasErr = !!document.querySelector('.err-msg') || location.search.indexOf('err=') !== -1;
                return hasErr ? 'login_err' : 'login';
              }
              if (document.getElementById('audioEl')) {
                return 'player';
              }
              return 'other';
            })();
        """.trimIndent()

        view.evaluateJavascript(detectJs) { raw ->
            when (raw?.trim()?.removeSurrounding("\"")) {
                "player" -> {
                    isOnLoginPage = false
                    handleLoginSuccess()
                }
                "login" -> {
                    isOnLoginPage = true
                    pendingLogin = null
                    injectLoginUi(view, isError = false)
                }
                "login_err" -> {
                    isOnLoginPage = true
                    pendingLogin = null
                    injectLoginUi(view, isError = true)
                }
            }
        }
    }

    private fun handleLoginSuccess() {
        val pending = pendingLogin ?: return
        pendingLogin = null
        if (pending.remember) {
            val prev = credentialStore.load()
            if (prev?.username != pending.username || prev.password != pending.password) {
                if (credentialStore.save(pending.username, pending.password)) {
                    Toast.makeText(this, "Username & password disimpan", Toast.LENGTH_SHORT).show()
                }
            }
        } else if (credentialStore.hasSaved()) {
            credentialStore.clear()
            Toast.makeText(this, "Kredensial tersimpan dihapus", Toast.LENGTH_SHORT).show()
        }
        flushCookies()
    }

    private fun injectLoginUi(view: WebView, isError: Boolean) {
        val saved = credentialStore.load()
        val hasSaved = saved != null
        val uJson = JSONObject.quote(if (!isError && saved != null) saved.username else "")
        val pJson = JSONObject.quote(if (!isError && saved != null) saved.password else "")
        val hasSavedJs = if (hasSaved) "true" else "false"

        val js = """
            (function () {
              var form = document.querySelector('form[action="/login"]');
              if (!form) return;
              var u = form.querySelector('input[name="username"]');
              var p = form.querySelector('input[name="password"]');
              if (!u || !p) return;

              var savedU = $uJson;
              var savedP = $pJson;
              var hasSaved = $hasSavedJs;

              var wrap = document.getElementById('tidoRememberWrap');
              if (!wrap) {
                wrap = document.createElement('div');
                wrap.id = 'tidoRememberWrap';
                wrap.style.cssText = 'display:flex;align-items:center;justify-content:space-between;gap:10px;margin-top:2px;font-size:13px;color:#cbd5e1;';

                var label = document.createElement('label');
                label.style.cssText = 'display:inline-flex;align-items:center;gap:8px;cursor:pointer;user-select:none;';

                var cb = document.createElement('input');
                cb.type = 'checkbox';
                cb.id = 'tidoRememberCb';
                cb.style.cssText = 'flex:0 0 auto;width:18px;height:18px;min-width:18px;min-height:18px;padding:0;margin:0;border-radius:4px;accent-color:#38bdf8;cursor:pointer;';

                var span = document.createElement('span');
                span.textContent = 'Ingat username & password';

                label.appendChild(cb);
                label.appendChild(span);
                wrap.appendChild(label);

                var delBtn = document.createElement('button');
                delBtn.type = 'button';
                delBtn.id = 'tidoClearCredBtn';
                delBtn.textContent = 'Hapus';
                delBtn.style.cssText = 'flex:0 0 auto;background:transparent;background-image:none;border:none;box-shadow:none;color:#fca5a5;font-size:12px;font-weight:600;padding:4px 8px;margin:0;border-radius:6px;cursor:pointer;';
                delBtn.addEventListener('click', function () {
                  try {
                    if (window.TidoNative && typeof window.TidoNative.clearSavedCredentials === 'function') {
                      window.TidoNative.clearSavedCredentials();
                    }
                  } catch (e) {}
                  u.value = '';
                  p.value = '';
                  cb.checked = false;
                  delBtn.style.display = 'none';
                });
                wrap.appendChild(delBtn);

                form.appendChild(wrap);
              }

              var cbEl = document.getElementById('tidoRememberCb');
              var delEl = document.getElementById('tidoClearCredBtn');
              if (cbEl) cbEl.checked = true;
              if (delEl) delEl.style.display = hasSaved ? 'inline-block' : 'none';

              if (savedU && savedP && !u.value && !p.value) {
                u.value = savedU;
                p.value = savedP;
              }

              if (!form.__tidoCredBound) {
                form.__tidoCredBound = true;
                form.addEventListener('submit', function () {
                  try {
                    if (window.TidoNative && typeof window.TidoNative.stageLoginCredentials === 'function') {
                      var rem = cbEl ? !!cbEl.checked : false;
                      window.TidoNative.stageLoginCredentials(String(u.value || ''), String(p.value || ''), rem);
                    }
                  } catch (e) {}
                });
              }
            })();
        """.trimIndent()

        view.evaluateJavascript(js, null)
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
        fun stageLoginCredentials(username: String, password: String, remember: Boolean) {
            if (!isOnLoginPage) return
            val cleanUser = username.trim()
            pendingLogin = if (remember) {
                if (cleanUser.isNotEmpty() && password.isNotEmpty()) {
                    PendingLogin(cleanUser, password, true)
                } else {
                    null
                }
            } else {
                PendingLogin("", "", false)
            }
        }

        @JavascriptInterface
        fun clearSavedCredentials() {
            if (!isOnLoginPage) return
            pendingLogin = null
            credentialStore.clear()
            mainHandler.post {
                Toast.makeText(this@MainActivity, "Kredensial tersimpan dihapus", Toast.LENGTH_SHORT).show()
            }
        }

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
        fun setLikedState(trackId: String, liked: Boolean) {
            val args = Bundle().apply {
                putString("trackId", trackId)
                putBoolean("liked", liked)
            }
            withController {
                it.sendCustomCommand(SessionCommand(PlaybackService.CMD_SET_LIKED, Bundle.EMPTY), args)
            }
        }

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

    override fun onPause() {
        flushCookies()
        super.onPause()
    }

    override fun onStop() {
        flushCookies()
        super.onStop()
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
