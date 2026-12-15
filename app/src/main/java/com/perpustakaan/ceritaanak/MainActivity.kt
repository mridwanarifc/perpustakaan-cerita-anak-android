package com.perpustakaan.ceritaanak

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var storage: OfflineStorageManager
    private lateinit var ttsManager: TtsManager
    private lateinit var bridge: AndroidBridge
    private var lastBackPressMs = 0L

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        storage = OfflineStorageManager(this)
        webView = WebView(this)
        setContentView(webView)

        ttsManager = TtsManager(
            context = this,
            onDone = { utteranceId ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        try {
                            val quoted = JSONObject.quote(utteranceId)
                            webView.evaluateJavascript("window.__onNativeTtsDone && window.__onNativeTtsDone($quoted)", null)
                        } catch (_: Throwable) {
                        }
                    }
                }
            },
            onError = { utteranceId, err ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        try {
                            val uq = JSONObject.quote(utteranceId)
                            val eq = JSONObject.quote(err)
                            webView.evaluateJavascript("window.__onNativeTtsError && window.__onNativeTtsError($uq, $eq)", null)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        )

        bridge = AndroidBridge(this, webView, storage, ttsManager)

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/offline/", OfflineFilePathHandler(storage.offlineRootDir))
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = true
            builtInZoomControls = false
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        webView.addJavascriptInterface(bridge, "AndroidBridge")
        webView.webChromeClient = WebChromeClient()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (url.startsWith("https://appassets.androidplatform.net/")) {
                    return false
                }
                // Izinkan iframe Google Drive Preview berjalan di dalam reader
                if (url.contains("drive.google.com/file/d/") && url.contains("/preview")) {
                    return false
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(function(){ return window.__handleAndroidBack ? window.__handleAndroidBack() : false; })()"
                ) { result ->
                    if (result != "true") {
                        val now = System.currentTimeMillis()
                        if (now - lastBackPressMs < 2000) {
                            finish()
                        } else {
                            lastBackPressMs = now
                            Toast.makeText(
                                this@MainActivity,
                                "Tekan kembali sekali lagi untuk keluar",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        })

        webView.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")
    }

    fun applyStatusBarTheme(isDark: Boolean) {
        val statusColor = if (isDark) Color.parseColor("#2A1D3D") else Color.parseColor("#F97316")
        val navColor = if (isDark) Color.parseColor("#1A1226") else Color.parseColor("#FFF7ED")
        @Suppress("DEPRECATION")
        window.statusBarColor = statusColor
        @Suppress("DEPRECATION")
        window.navigationBarColor = navColor
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = !isDark
    }

    fun applyImmersiveMode(enabled: Boolean) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (enabled) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            WindowCompat.setDecorFitsSystemWindows(window, true)
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onPause() {
        super.onPause()
        ttsManager.stop()
    }

    override fun onDestroy() {
        ttsManager.shutdown()
        webView.destroy()
        super.onDestroy()
    }

    private class OfflineFilePathHandler(private val rootDir: File) : WebViewAssetLoader.PathHandler {
        override fun handle(path: String): WebResourceResponse? {
            return try {
                val target = File(rootDir, path).canonicalFile
                val rootCanonical = rootDir.canonicalPath + File.separator
                if (!target.path.startsWith(rootCanonical) || !target.exists() || !target.isFile) {
                    return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), null)
                }
                val lower = target.name.lowercase(Locale.ROOT)
                val mime = when {
                    lower.endsWith(".pdf") -> "application/pdf"
                    lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
                    lower.endsWith(".png") -> "image/png"
                    lower.endsWith(".webp") -> "image/webp"
                    else -> "application/octet-stream"
                }
                val headers = mapOf(
                    "Access-Control-Allow-Origin" to "*",
                    "Cache-Control" to "no-cache"
                )
                WebResourceResponse(mime, null, 200, "OK", headers, FileInputStream(target))
            } catch (_: Exception) {
                null
            }
        }
    }
}
