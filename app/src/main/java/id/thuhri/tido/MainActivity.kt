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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONObject
import java.io.File
import android.content.ContentValues
import android.media.MediaScannerConnection
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class MainActivity : AppCompatActivity() {

    private data class PendingLogin(val username: String, val password: String, val remember: Boolean)

    private lateinit var webView: WebView
    private lateinit var credentialStore: CredentialStore
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingActions = mutableListOf<(MediaController) -> Unit>()

    @Volatile private var isOnLoginPage: Boolean = false
    private var webViewDestroyed: Boolean = false
    @Volatile private var pendingLogin: PendingLogin? = null

    private val discordLoginLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            try {
                webView.evaluateJavascript(
                    "if(typeof window.__tidoOnDiscordLogin==='function')window.__tidoOnDiscordLogin();",
                    null
                )
            } catch (_: Exception) {}
        }
    }

    private val ytImportLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val resultUrl = result.data?.getStringExtra(YtImportActivity.EXTRA_RESULT_URL)
            if (!resultUrl.isNullOrBlank() && ::webView.isInitialized) {
                val token = try {
                    Uri.parse(resultUrl).getQueryParameter("yt_import")?.trim().orEmpty()
                } catch (_: Exception) {
                    ""
                }
                webView.post {
                    if (token.isNotEmpty()) {
                        val safeTok = JSONObject.quote(token)
                        val js = "(function(){if(typeof window.openYtImportToken==='function'){window.openYtImportToken(" + safeTok + ");return 'ok';}return 'missing';})()"
                        webView.evaluateJavascript(js) { res ->
                            if (res != "\"ok\"") {
                                webView.loadUrl(resultUrl)
                            }
                        }
                    } else {
                        webView.loadUrl(resultUrl)
                    }
                }
            }
        }
    }

    companion object {
        private var lastRendererRecreateMs: Long = 0L
        private const val START_URL = "https://tidal.thuhri.my.id"
        private const val ALLOWED_HOST = "tidal.thuhri.my.id"
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun maybeRequestIgnoreBatteryOptimizations() {
        try {
            val pm = getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
            val ignBat = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                pm?.isIgnoringBatteryOptimizations(packageName) ?: true
            } else true
            val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            val restrict = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                cm?.restrictBackgroundStatus ?: -1
            } else -1
            DebugLog.i(this, "ACT", "bgCheck ignBat=$ignBat restrict=$restrict")
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M && !ignBat) {
                val prefs = getSharedPreferences("tido_prefs", android.content.Context.MODE_PRIVATE)
                if (!prefs.getBoolean("asked_ignore_battery_opt", false)) {
                    prefs.edit().putBoolean("asked_ignore_battery_opt", true).apply()
                    val intent = Intent(
                        android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                    try {
                        startActivity(intent)
                    } catch (_: Exception) {
                        startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }
                }
            }
        } catch (e: Exception) {
            DebugLog.i(this, "ACT", "bgCheckErr=${e.javaClass.simpleName}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        attachSpectrumListener()
        mainHandler.postDelayed({ if (!isFinishing && !isDestroyed) maybeRequestIgnoreBatteryOptimizations() }, 1_200L)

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

        webView = object : WebView(this) {
            override fun onWindowVisibilityChanged(visibility: Int) {
                if (
                    visibility != android.view.View.VISIBLE &&
                    !this@MainActivity.isFinishing &&
                    !this@MainActivity.isDestroyed &&
                    PlaybackService.shouldKeepWebViewAlive()
                ) {
                    super.onWindowVisibilityChanged(android.view.View.VISIBLE)
                    return
                }
                super.onWindowVisibilityChanged(visibility)
            }
        }.apply {
            setBackgroundColor(Color.parseColor("#0D0F14"))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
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

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: android.webkit.RenderProcessGoneDetail?
                ): Boolean {
                    if (::webView.isInitialized && view === this@MainActivity.webView) {
                        DebugLog.i(this@MainActivity, "WV", "onRenderProcessGone didCrash=${detail?.didCrash()}")
                        webViewDestroyed = true
                        try {
                            (view?.parent as? android.view.ViewGroup)?.removeView(view)
                            view?.destroy()
                        } catch (_: Exception) {}
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (!this@MainActivity.isFinishing && !this@MainActivity.isDestroyed) {
                            if (now - lastRendererRecreateMs > 15_000L) {
                                lastRendererRecreateMs = now
                                this@MainActivity.recreate()
                            } else {
                                Toast.makeText(
                                    this@MainActivity,
                                    "Renderer WebView dimatikan sistem.",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                        return true
                    }
                    return false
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

    private class PendingSaveSession(
        val outputStream: OutputStream,
        val displayName: String,
        val mimeType: String,
        val mediaUri: Uri? = null,
        val legacyFile: File? = null,
        var closed: Boolean = false
    )

    private val pendingSaves = ConcurrentHashMap<String, PendingSaveSession>()

    private fun sanitizeDownloadFileName(raw: String): String {
        val cleaned = raw
            .replace(Regex("""[\\/:*?"<>|\x00-\x1F]"""), "_")
            .trim()
            .trimEnd('.')
        if (cleaned.isEmpty()) return "tido_track.flac"
        val dotIdx = cleaned.lastIndexOf('.')
        if (dotIdx > 0 && cleaned.length > 180) {
            val ext = cleaned.substring(dotIdx)
            val base = cleaned.substring(0, (180 - ext.length).coerceAtLeast(1))
            return "$base$ext"
        }
        return cleaned.take(180)
    }

    private fun resolveUniqueLegacyFile(dir: File, fileName: String): File {
        val candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val dotIdx = fileName.lastIndexOf('.')
        val base = if (dotIdx > 0) fileName.substring(0, dotIdx) else fileName
        val ext = if (dotIdx > 0) fileName.substring(dotIdx) else ""
        var idx = 1
        while (idx < 10000) {
            val next = File(dir, "$base ($idx)$ext")
            if (!next.exists()) return next
            idx++
        }
        return File(dir, "${base}_${System.currentTimeMillis()}$ext")
    }

    private fun queryMediaDisplayName(uri: Uri, fallback: String): String {
        return try {
            contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() } ?: fallback
                } else {
                    fallback
                }
            } ?: fallback
        } catch (_: Exception) {
            fallback
        }
    }

    private fun abortSaveSessionInternal(session: PendingSaveSession) {
        synchronized(session) {
            if (!session.closed) {
                session.closed = true
                try { session.outputStream.close() } catch (_: Exception) {}
            }
        }
        session.mediaUri?.let { uri ->
            try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
        }
        session.legacyFile?.let { file ->
            try { if (file.exists()) file.delete() } catch (_: Exception) {}
        }
    }

    private fun cleanupPendingSaves() {
        val ids = pendingSaves.keys.toList()
        for (id in ids) {
            pendingSaves.remove(id)?.let { abortSaveSessionInternal(it) }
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
        fun playUrlAt(url: String, title: String, artist: String, coverUrl: String, trackId: String, startPosMs: Long) {
            val args = Bundle().apply {
                putString("url", url); putString("title", title); putString("artist", artist)
                putString("cover", coverUrl); putString("trackId", trackId)
                putLong("startPosMs", startPosMs.coerceAtLeast(0L))
            }
            withController { it.sendCustomCommand(SessionCommand(PlaybackService.CMD_PLAY_URL, Bundle.EMPTY), args) }
        }

        @JavascriptInterface
        fun playDashAt(mpdXml: String, title: String, artist: String, coverUrl: String, trackId: String, startPosMs: Long) {
            val file = File(cacheDir, "tido_${System.currentTimeMillis()}.mpd")
            file.writeText(mpdXml, Charsets.UTF_8)
            cacheDir.listFiles { f -> f.name.startsWith("tido_") && f.name.endsWith(".mpd") }
                ?.sortedByDescending { it.lastModified() }?.drop(2)
                ?.forEach { try { it.delete() } catch (_: Exception) {} }
            val args = Bundle().apply {
                putString("mpdPath", file.absolutePath); putString("title", title); putString("artist", artist)
                putString("cover", coverUrl); putString("trackId", trackId)
                putLong("startPosMs", startPosMs.coerceAtLeast(0L))
            }
            withController { it.sendCustomCommand(SessionCommand(PlaybackService.CMD_PLAY_DASH, Bundle.EMPTY), args) }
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
        fun beginSaveDownload(fileName: String, mimeType: String): String {
            return try {
                val safeName = sanitizeDownloadFileName(fileName)
                val safeMime = mimeType.trim().ifEmpty {
                    if (safeName.endsWith(".m4a", ignoreCase = true)) "audio/mp4" else "audio/flac"
                }

                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    val granted = ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!granted) {
                        mainHandler.post {
                            ActivityCompat.requestPermissions(
                                this@MainActivity,
                                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                                2002
                            )
                        }
                        return JSONObject()
                            .put("ok", false)
                            .put("code", "PERMISSION_REQUIRED")
                            .put("error", "Izinkan akses penyimpanan lalu tekan Download lagi")
                            .toString()
                    }
                }

                val sessionId = UUID.randomUUID().toString()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Audio.Media.DISPLAY_NAME, safeName)
                        put(MediaStore.Audio.Media.MIME_TYPE, safeMime)
                        put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/Tido")
                        put(MediaStore.Audio.Media.IS_PENDING, 1)
                    }
                    val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    val uri = contentResolver.insert(collection, values)
                        ?: return JSONObject()
                            .put("ok", false)
                            .put("code", "INSERT_FAILED")
                            .put("error", "Gagal membuat file di Music/Tido")
                            .toString()
                    val out = contentResolver.openOutputStream(uri, "w")
                    if (out == null) {
                        try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                        return JSONObject()
                            .put("ok", false)
                            .put("code", "STREAM_NULL")
                            .put("error", "Gagal membuka aliran tulis file")
                            .toString()
                    }
                    pendingSaves[sessionId] = PendingSaveSession(
                        outputStream = out,
                        displayName = safeName,
                        mimeType = safeMime,
                        mediaUri = uri
                    )
                    JSONObject()
                        .put("ok", true)
                        .put("id", sessionId)
                        .put("name", safeName)
                        .put("path", "Music/Tido/$safeName")
                        .toString()
                } else {
                    @Suppress("DEPRECATION")
                    val musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
                    val tidoDir = File(musicDir, "Tido")
                    if (!tidoDir.exists() && !tidoDir.mkdirs()) {
                        return JSONObject()
                            .put("ok", false)
                            .put("code", "MKDIR_FAILED")
                            .put("error", "Gagal membuat folder Music/Tido")
                            .toString()
                    }
                    val target = resolveUniqueLegacyFile(tidoDir, safeName)
                    val out = FileOutputStream(target)
                    pendingSaves[sessionId] = PendingSaveSession(
                        outputStream = out,
                        displayName = target.name,
                        mimeType = safeMime,
                        legacyFile = target
                    )
                    JSONObject()
                        .put("ok", true)
                        .put("id", sessionId)
                        .put("name", target.name)
                        .put("path", "Music/Tido/${target.name}")
                        .toString()
                }
            } catch (e: Exception) {
                JSONObject()
                    .put("ok", false)
                    .put("code", "EXCEPTION")
                    .put("error", e.message ?: e.javaClass.simpleName)
                    .toString()
            }
        }

        @JavascriptInterface
        fun writeSaveChunk(sessionId: String, base64Data: String): Boolean {
            val session = pendingSaves[sessionId] ?: return false
            return try {
                val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                synchronized(session) {
                    if (session.closed) return false
                    session.outputStream.write(bytes)
                }
                true
            } catch (_: Exception) {
                pendingSaves.remove(sessionId)?.let { abortSaveSessionInternal(it) }
                false
            }
        }

        @JavascriptInterface
        fun finishSaveDownload(sessionId: String): String {
            val session = pendingSaves.remove(sessionId)
                ?: return JSONObject()
                    .put("ok", false)
                    .put("error", "Sesi penyimpanan tidak ditemukan")
                    .toString()
            return try {
                synchronized(session) {
                    if (session.closed) {
                        return JSONObject()
                            .put("ok", false)
                            .put("error", "Aliran file sudah tertutup")
                            .toString()
                    }
                    session.closed = true
                    session.outputStream.flush()
                    session.outputStream.close()
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val uri = session.mediaUri
                        ?: return JSONObject().put("ok", false).put("error", "URI kosong").toString()
                    val values = ContentValues().apply {
                        put(MediaStore.Audio.Media.IS_PENDING, 0)
                    }
                    contentResolver.update(uri, values, null, null)
                    val finalName = queryMediaDisplayName(uri, session.displayName)
                    JSONObject()
                        .put("ok", true)
                        .put("name", finalName)
                        .put("path", "Music/Tido/$finalName")
                        .toString()
                } else {
                    val file = session.legacyFile
                        ?: return JSONObject().put("ok", false).put("error", "File kosong").toString()
                    MediaScannerConnection.scanFile(
                        this@MainActivity,
                        arrayOf(file.absolutePath),
                        arrayOf(session.mimeType),
                        null
                    )
                    JSONObject()
                        .put("ok", true)
                        .put("name", file.name)
                        .put("path", "Music/Tido/${file.name}")
                        .toString()
                }
            } catch (e: Exception) {
                abortSaveSessionInternal(session)
                JSONObject()
                    .put("ok", false)
                    .put("error", e.message ?: e.javaClass.simpleName)
                    .toString()
            }
        }

        @JavascriptInterface
        fun abortSaveDownload(sessionId: String) {
            pendingSaves.remove(sessionId)?.let { abortSaveSessionInternal(it) }
        }

        @JavascriptInterface
        fun logDebug(msg: String) {
            DebugLog.i(this@MainActivity, "JS", msg.take(300))
        }

        @JavascriptInterface
        fun getDebugLog(): String {
            return DebugLog.read(this@MainActivity)
        }

        @JavascriptInterface
        fun clearDebugLog() {
            DebugLog.clear(this@MainActivity)
        }

        @JavascriptInterface
        fun getPeqConfig(): String {
            return AudioPathHelper.loadPeq(this@MainActivity).toJson()
        }

        @JavascriptInterface
        fun setPeqConfig(json: String): String {
            val saved = AudioPathHelper.savePeq(this@MainActivity, json)
            withController {
                it.sendCustomCommand(SessionCommand(PlaybackService.CMD_APPLY_PEQ, Bundle.EMPTY), Bundle.EMPTY)
            }
            return saved.toJson()
        }

        @JavascriptInterface
        fun getAudioPathInfo(): String = AudioPathHelper.getAudioPathInfo(this@MainActivity)

        @JavascriptInterface
        fun getPeqPresets(): String = AudioPathHelper.loadPresetsJson(this@MainActivity)

        @JavascriptInterface
        fun savePeqPresets(json: String): String = AudioPathHelper.savePresetsJson(this@MainActivity, json)

        @JavascriptInterface
        fun getPeqDeviceConfig(): String = AudioPathHelper.getDeviceConfigJson(this@MainActivity)

        @JavascriptInterface
        fun setPeqAutoSwitch(enabled: Boolean): String {
            AudioPathHelper.setAutoSwitchEnabled(this@MainActivity, enabled)
            if (enabled) {
                val activeKey = AudioPathHelper.deviceKey(AudioPathHelper.findActiveOutput(this@MainActivity))
                if (AudioPathHelper.applyPresetForDevice(this@MainActivity, activeKey) != null) {
                    withController { it.sendCustomCommand(SessionCommand(PlaybackService.CMD_APPLY_PEQ, Bundle.EMPTY), Bundle.EMPTY) }
                }
            }
            return AudioPathHelper.getDeviceConfigJson(this@MainActivity)
        }

        @JavascriptInterface
        fun setPeqDeviceBinding(deviceKey: String, presetName: String): String {
            val applied = AudioPathHelper.bindDevicePreset(this@MainActivity, deviceKey, presetName)
            if (applied != null) {
                withController { it.sendCustomCommand(SessionCommand(PlaybackService.CMD_APPLY_PEQ, Bundle.EMPTY), Bundle.EMPTY) }
            }
            return AudioPathHelper.getDeviceConfigJson(this@MainActivity)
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

        @JavascriptInterface
        fun openYtImporter(mode: String, scriptJs: String, startUrl: String) {
            runOnUiThread {
                val safeMode = if (mode == "like") "like" else "choose"
                val safeScript = scriptJs.removePrefix("javascript:")
                if (safeScript.isBlank()) {
                    Toast.makeText(this@MainActivity, "Script impor kosong.", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val intent = Intent(this@MainActivity, YtImportActivity::class.java).apply {
                    putExtra(YtImportActivity.EXTRA_MODE, safeMode)
                    putExtra(YtImportActivity.EXTRA_SCRIPT_JS, safeScript)
                    putExtra(YtImportActivity.EXTRA_START_URL, startUrl)
                    putExtra(YtImportActivity.EXTRA_ORIGIN, START_URL)
                }
                ytImportLauncher.launch(intent)
            }
        }

        @JavascriptInterface
        fun getDiscordRpcConfig(): String {
            return DiscordRpcClient.getConfigJson(this@MainActivity)
        }

        @JavascriptInterface
        fun setDiscordRpcConfig(json: String): String {
            return DiscordRpcClient.saveConfigJson(this@MainActivity, json)
        }

        @JavascriptInterface
        fun getDiscordRpcStatus(): String {
            return DiscordRpcClient.getStatusJson(this@MainActivity)
        }

        @JavascriptInterface
        fun openDiscordLogin() {
            runOnUiThread {
                val intent = Intent(this@MainActivity, DiscordLoginActivity::class.java)
                discordLoginLauncher.launch(intent)
            }
        }

        @JavascriptInterface
        fun reconnectDiscordRpc(): String {
            DiscordRpcClient.reconnectNow()
            return DiscordRpcClient.getStatusJson(this@MainActivity)
        }

        @JavascriptInterface
        fun disconnectDiscordRpc(disable: Boolean): String {
            DiscordRpcClient.disconnect(disable, "ui")
            return DiscordRpcClient.getConfigJson(this@MainActivity)
        }

        @JavascriptInterface
        fun updateDiscordRpcMeta(
            trackId: String,
            title: String,
            artist: String,
            album: String,
            coverUrl: String,
            qualityLabel: String,
            durationMs: Long
        ) {
            DiscordRpcClient.enrichTrackMeta(
                this@MainActivity, trackId, title, artist, album, coverUrl, qualityLabel, durationMs
            )
        }
    }

    private fun attachSpectrumListener() {
        android.util.Log.d("TIDO_SPEC", "attachSpectrumListener called")
        var specCount = 0
        SpectrumTap.listener = { bands ->
            if (specCount++ % 25 == 0) {
                android.util.Log.d("TIDO_SPEC", "emit #$specCount b0=${bands.firstOrNull()} max=${bands.maxOrNull()}")
            }
            runOnUiThread {
                val sb = StringBuilder(bands.size * 6 + 32)
                sb.append("window.onAudioSpectrum&&window.onAudioSpectrum([")
                for (i in bands.indices) {
                    if (i > 0) sb.append(',')
                    sb.append(String.format(java.util.Locale.US, "%.3f", bands[i]))
                }
                sb.append("]);")
                webView.evaluateJavascript(sb.toString(), null)
            }
        }
    }

    private fun detachSpectrumListener() {
        SpectrumTap.listener = null
    }

    override fun onResume() {
        super.onResume()
        attachSpectrumListener()
    }

    override fun onPause() {
        DebugLog.i(this, "ACT", "onPause playing=${PlaybackService.isPlayingState} tid=${PlaybackService.activeTrackId}")
        flushCookies()
        super.onPause()
    }

    override fun onStop() {
        DebugLog.i(this, "ACT", "onStop playing=${PlaybackService.isPlayingState} tid=${PlaybackService.activeTrackId}")
        flushCookies()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!webViewDestroyed) webView.saveState(outState)
    }

    override fun onDestroy() {
        PlaybackService.eventListener = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        mediaController = null
        if (!webViewDestroyed) {
            webViewDestroyed = true
            webView.destroy()
        }
        detachSpectrumListener()
        super.onDestroy()
    }
}
