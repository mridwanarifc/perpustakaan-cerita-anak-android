package com.perpustakaan.ceritaanak

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class AndroidBridge(
    private val activity: MainActivity,
    private val webView: WebView,
    private val storage: OfflineStorageManager,
    private val ttsManager: TtsManager
) {
    private val prefs = activity.getSharedPreferences("pca_prefs", Context.MODE_PRIVATE)
    private val ioExecutor = Executors.newCachedThreadPool()

    @Volatile
    private var ocrRecognizer: TextRecognizer? = null

    companion object {
        private const val KEY_SERVER_URL = "apps_script_url"
    }

    private fun runJs(script: String) {
        activity.runOnUiThread {
            webView.evaluateJavascript(script, null)
        }
    }

    private fun getOrCreateOcrRecognizer(): TextRecognizer {
        ocrRecognizer?.let { return it }
        synchronized(this) {
            ocrRecognizer?.let { return it }
            val client = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            ocrRecognizer = client
            return client
        }
    }

    fun closeOcr() {
        try {
            synchronized(this) {
                ocrRecognizer?.close()
                ocrRecognizer = null
            }
        } catch (_: Throwable) {
        }
    }

    @JavascriptInterface
    fun isNativeApp(): Boolean = true

    @JavascriptInterface
    fun getServerUrl(): String {
        val saved = prefs.getString(KEY_SERVER_URL, null)?.trim()
        if (!saved.isNullOrEmpty()) return saved
        return BuildConfig.APPS_SCRIPT_URL.trim()
    }

    @JavascriptInterface
    fun setServerUrl(url: String): Boolean {
        val clean = url.trim()
        if (clean.isNotEmpty() && !clean.startsWith("https://")) return false
        prefs.edit().putString(KEY_SERVER_URL, clean).apply()
        return true
    }

    @JavascriptInterface
    fun testServerUrl(url: String) {
        ioExecutor.execute {
            val (ok, msg) = storage.testConnection(url.trim())
            val payload = JSONObject().apply {
                put("ok", ok)
                put("message", msg)
            }.toString()
            runJs("window.__onServerTestResult && window.__onServerTestResult($payload)")
        }
    }

    @JavascriptInterface
    fun isOnline(): Boolean {
        return try {
            val cm = activity.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    @JavascriptInterface
    fun getCachedCatalog(): String = storage.getCachedCatalog() ?: ""

    @JavascriptInterface
    fun fetchCatalog(forceRefresh: Boolean) {
        val serverUrl = getServerUrl()
        if (serverUrl.isBlank()) {
            val payload = JSONObject().apply {
                put("ok", false)
                put("needSetup", true)
                put("error", "URL Google Apps Script belum diatur.")
            }.toString()
            runJs("window.__onCatalogResult && window.__onCatalogResult($payload)")
            return
        }

        ioExecutor.execute {
            val (ok, result) = storage.fetchCatalogFromServer(serverUrl, forceRefresh)
            val payload = if (ok) {
                JSONObject().apply {
                    put("ok", true)
                    put("data", JSONObject(result))
                }.toString()
            } else {
                JSONObject().apply {
                    put("ok", false)
                    put("error", result)
                }.toString()
            }
            runJs("window.__onCatalogResult && window.__onCatalogResult($payload)")
        }
    }

    @JavascriptInterface
    fun recordBookView(bookId: String) {
        val serverUrl = getServerUrl()
        if (serverUrl.isBlank() || !isOnline()) return
        ioExecutor.execute {
            val views = storage.recordBookView(serverUrl, bookId)
            if (views > 0) {
                val payload = JSONObject().apply {
                    put("bookId", bookId)
                    put("views", views)
                }.toString()
                runJs("window.__onViewRecorded && window.__onViewRecorded($payload)")
            }
        }
    }

    @JavascriptInterface
    fun hasOfflineBook(bookId: String): Boolean = storage.hasOfflineBook(bookId)

    @JavascriptInterface
    fun getLocalBookUrl(bookId: String): String = storage.getLocalBookUrl(bookId)

    @JavascriptInterface
    fun getOfflineBookIds(): String = storage.getOfflineBookIdsJson()

    @JavascriptInterface
    fun getOfflineThumbIds(): String = storage.getOfflineThumbIdsJson()

    @JavascriptInterface
    fun getOfflineSummary(): String = storage.getOfflineSummaryJson()

    @JavascriptInterface
    fun deleteOfflineBook(bookId: String): Boolean = storage.deleteOfflineBook(bookId)

    @JavascriptInterface
    fun clearAllOfflineBooks(): Int = storage.clearAllOfflineBooks()

    @JavascriptInterface
    fun downloadBookForOffline(bookId: String) {
        val serverUrl = getServerUrl()
        ioExecutor.execute {
            if (storage.hasOfflineBook(bookId)) {
                val payload = JSONObject().apply {
                    put("bookId", bookId)
                    put("status", "ready")
                    put("localUrl", storage.getLocalBookUrl(bookId))
                }.toString()
                runJs("window.__onBookDownloadResult && window.__onBookDownloadResult($payload)")
                return@execute
            }

            if (serverUrl.isBlank()) {
                val payload = JSONObject().apply {
                    put("bookId", bookId)
                    put("status", "error")
                    put("message", "URL Google Apps Script belum diatur di Pengaturan.")
                }.toString()
                runJs("window.__onBookDownloadResult && window.__onBookDownloadResult($payload)")
                return@execute
            }

            val result = storage.downloadBookForOffline(serverUrl, bookId) { pct, label ->
                val prog = JSONObject().apply {
                    put("bookId", bookId)
                    put("percent", pct)
                    put("text", label)
                }.toString()
                runJs("window.__onBookDownloadProgress && window.__onBookDownloadProgress($prog)")
            }

            val payload = when (result) {
                is OfflineStorageManager.BookDownloadResult.Ready -> JSONObject().apply {
                    put("bookId", bookId)
                    put("status", "ready")
                    put("localUrl", result.localUrl)
                }
                is OfflineStorageManager.BookDownloadResult.TooLarge -> JSONObject().apply {
                    put("bookId", bookId)
                    put("status", "tooLarge")
                    put("sizeMB", result.sizeMB)
                }
                is OfflineStorageManager.BookDownloadResult.Error -> JSONObject().apply {
                    put("bookId", bookId)
                    put("status", "error")
                    put("message", result.message)
                }
            }.toString()
            runJs("window.__onBookDownloadResult && window.__onBookDownloadResult($payload)")
        }
    }

    @JavascriptInterface
    fun exportBookToDownloads(bookId: String, bookName: String) {
        ioExecutor.execute {
            val (ok, msg) = storage.exportToDownloads(bookId, bookName)
            activity.runOnUiThread {
                Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
            }
            val payload = JSONObject().apply {
                put("ok", ok)
                put("message", msg)
            }.toString()
            runJs("window.__onExportDone && window.__onExportDone($payload)")
        }
    }

    // ===== NATIVE TEXT-TO-SPEECH (AUDIOBOOK) =====
    @JavascriptInterface
    fun ttsIsReady(): Boolean = try {
        ttsManager.isReady()
    } catch (_: Throwable) {
        false
    }

    @JavascriptInterface
    fun ttsGetVoices(): String = try {
        ttsManager.getVoicesJson()
    } catch (_: Throwable) {
        "[]"
    }

    @JavascriptInterface
    fun ttsSpeak(utteranceId: String, text: String, langCode: String, rate: Float, voiceURI: String): Boolean = try {
        ttsManager.speak(utteranceId, text, langCode, rate, voiceURI)
    } catch (_: Throwable) {
        false
    }

    @JavascriptInterface
    fun ttsStop() {
        try {
            ttsManager.stop()
        } catch (_: Throwable) {
        }
    }

    // ===== NATIVE OFFLINE OCR (GAMBAR HALAMAN PDF) =====
    @JavascriptInterface
    fun recognizePageImage(reqId: String, dataUrl: String) {
        ioExecutor.execute {
            var bitmap: Bitmap? = null
            val recognizedText = try {
                val base64Part = if (dataUrl.contains(",")) dataUrl.substringAfter(",") else dataUrl
                val bytes = if (base64Part.isNotBlank()) Base64.decode(base64Part, Base64.DEFAULT) else ByteArray(0)
                bitmap = if (bytes.isNotEmpty()) BitmapFactory.decodeByteArray(bytes, 0, bytes.size) else null
                if (bitmap != null) {
                    val image = InputImage.fromBitmap(bitmap, 0)
                    val latch = CountDownLatch(1)
                    val resultRef = AtomicReference("")
                    getOrCreateOcrRecognizer().process(image)
                        .addOnSuccessListener { visionText ->
                            try {
                                val sortedBlocks = visionText.textBlocks.sortedWith(
                                    compareBy({ (it.boundingBox?.top ?: 0) / 40 }, { it.boundingBox?.left ?: 0 })
                                )
                                val joined = sortedBlocks.joinToString("\n") { block ->
                                    block.lines.joinToString(" ") { line -> line.text.trim() }.trim()
                                }.trim()
                                resultRef.set(joined.ifEmpty { visionText.text.trim() })
                            } catch (_: Throwable) {
                            } finally {
                                latch.countDown()
                            }
                        }
                        .addOnFailureListener {
                            latch.countDown()
                        }
                    latch.await(20, TimeUnit.SECONDS)
                    resultRef.get()
                } else {
                    ""
                }
            } catch (_: Throwable) {
                ""
            } finally {
                try {
                    bitmap?.recycle()
                } catch (_: Throwable) {
                }
            }

            val payload = JSONObject().apply {
                put("reqId", reqId)
                put("text", recognizedText)
            }.toString()
            runJs("window.__onNativeOcrResult && window.__onNativeOcrResult($payload)")
        }
    }

    // ===== UI HELPERS =====
    @JavascriptInterface
    fun setImmersiveMode(enabled: Boolean) {
        activity.runOnUiThread {
            activity.applyImmersiveMode(enabled)
        }
    }

    @JavascriptInterface
    fun setAppThemeColor(isDark: Boolean) {
        activity.runOnUiThread {
            activity.applyStatusBarTheme(isDark)
        }
    }

    @JavascriptInterface
    fun showToast(msg: String) {
        activity.runOnUiThread {
            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
        }
    }
}
