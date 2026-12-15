package com.perpustakaan.ceritaanak

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class OfflineStorageManager(private val context: Context) {

    val offlineRootDir: File = File(context.filesDir, "offline").apply { mkdirs() }
    val booksDir: File = File(offlineRootDir, "books").apply { mkdirs() }
    val thumbsDir: File = File(offlineRootDir, "thumbs").apply { mkdirs() }
    private val catalogCacheFile: File = File(context.filesDir, "catalog_cache.json")

    private val thumbExecutor = Executors.newFixedThreadPool(2)
    private val thumbInFlight = ConcurrentHashMap.newKeySet<String>()

    companion object {
        const val ASSET_HOST = "https://appassets.androidplatform.net"
    }

    sealed class BookDownloadResult {
        data class Ready(val localUrl: String) : BookDownloadResult()
        data class TooLarge(val sizeMB: String) : BookDownloadResult()
        data class Error(val message: String) : BookDownloadResult()
    }

    fun sanitizeId(id: String): String = id.replace(Regex("[^A-Za-z0-9_-]"), "")

    fun getBookFile(bookId: String): File = File(booksDir, "${sanitizeId(bookId)}.pdf")
    fun getThumbFile(bookId: String): File = File(thumbsDir, "${sanitizeId(bookId)}.jpg")

    fun getLocalBookUrl(bookId: String): String =
        "$ASSET_HOST/offline/books/${sanitizeId(bookId)}.pdf"

    fun getLocalThumbUrl(bookId: String): String =
        "$ASSET_HOST/offline/thumbs/${sanitizeId(bookId)}.jpg"

    fun hasOfflineBook(bookId: String): Boolean {
        val safe = sanitizeId(bookId)
        if (safe.isEmpty()) return false
        val f = File(booksDir, "$safe.pdf")
        return f.exists() && f.isFile && f.length() > 100
    }

    fun hasOfflineThumb(bookId: String): Boolean {
        val safe = sanitizeId(bookId)
        if (safe.isEmpty()) return false
        val f = File(thumbsDir, "$safe.jpg")
        return f.exists() && f.isFile && f.length() > 100
    }

    fun getOfflineBookIdsJson(): String {
        val arr = JSONArray()
        booksDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".pdf") && f.length() > 100) {
                arr.put(f.name.removeSuffix(".pdf"))
            }
        }
        return arr.toString()
    }

    fun getOfflineThumbIdsJson(): String {
        val arr = JSONArray()
        thumbsDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".jpg") && f.length() > 100) {
                arr.put(f.name.removeSuffix(".jpg"))
            }
        }
        return arr.toString()
    }

    fun getOfflineSummaryJson(): String {
        var count = 0
        var totalBytes = 0L
        val items = JSONArray()
        booksDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".pdf") && f.length() > 100) {
                count++
                totalBytes += f.length()
                items.put(JSONObject().apply {
                    put("id", f.name.removeSuffix(".pdf"))
                    put("sizeBytes", f.length())
                    put("lastModified", f.lastModified())
                })
            }
        }
        return JSONObject().apply {
            put("count", count)
            put("totalBytes", totalBytes)
            put("totalMB", String.format("%.2f", totalBytes / (1024.0 * 1024.0)))
            put("items", items)
        }.toString()
    }

    fun deleteOfflineBook(bookId: String): Boolean {
        val f = getBookFile(bookId)
        val part = File(booksDir, "${sanitizeId(bookId)}.pdf.part")
        if (part.exists()) part.delete()
        return !f.exists() || f.delete()
    }

    fun clearAllOfflineBooks(): Int {
        var removed = 0
        booksDir.listFiles()?.forEach { f ->
            if (f.isFile && f.delete()) removed++
        }
        return removed
    }

    fun getCachedCatalog(): String? {
        return try {
            if (catalogCacheFile.exists() && catalogCacheFile.length() > 2) {
                catalogCacheFile.readText(Charsets.UTF_8)
            } else null
        } catch (_: Exception) {
            null
        }
    }

    fun saveCachedCatalog(jsonStr: String) {
        try {
            val tmp = File(context.filesDir, "catalog_cache.json.tmp")
            tmp.writeText(jsonStr, Charsets.UTF_8)
            tmp.renameTo(catalogCacheFile)
        } catch (_: Exception) {
        }
    }

    private fun buildApiUrl(baseUrl: String, params: Map<String, String>): String {
        val cleanBase = baseUrl.trim()
        val sep = if (cleanBase.contains("?")) "&" else "?"
        val query = params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        return "$cleanBase$sep$query"
    }

    @Throws(IOException::class)
    private fun openFollowingRedirects(
        urlStr: String,
        connectTimeoutMs: Int = 20000,
        readTimeoutMs: Int = 60000
    ): HttpURLConnection {
        var currentUrl = URL(urlStr)
        var redirects = 0
        while (redirects < 8) {
            val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                requestMethod = "GET"
                setRequestProperty("User-Agent", "PerpustakaanCeritaAnak-Android/1.0")
                setRequestProperty("Accept", "*/*")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IOException("Redirect tanpa Location header")
                currentUrl = URL(currentUrl, loc)
                redirects++
            } else {
                return conn
            }
        }
        throw IOException("Terlalu banyak pengalihan (redirect)")
    }

    @Throws(IOException::class)
    private fun fetchString(urlStr: String, readTimeoutMs: Int = 45000): String {
        val conn = openFollowingRedirects(urlStr, 20000, readTimeoutMs)
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                throw IOException("HTTP $code")
            }
            return body
        } finally {
            conn.disconnect()
        }
    }

    fun testConnection(serverUrl: String): Pair<Boolean, String> {
        return try {
            val url = buildApiUrl(serverUrl, mapOf("action" to "ping"))
            val body = fetchString(url, 20000)
            val json = JSONObject(body)
            if (json.optBoolean("ok", false)) {
                true to "Terhubung ke ${json.optString("app", "Perpustakaan Cerita Anak")}!"
            } else {
                false to json.optString("error", "Respon server tidak valid")
            }
        } catch (e: Exception) {
            false to ("Gagal terhubung: ${e.message ?: "periksa URL Apps Script"}")
        }
    }

    fun fetchCatalogFromServer(serverUrl: String, forceRefresh: Boolean): Pair<Boolean, String> {
        return try {
            val url = buildApiUrl(
                serverUrl,
                mapOf("action" to "catalog", "force" to if (forceRefresh) "1" else "0")
            )
            val body = fetchString(url, 45000)
            val json = JSONObject(body)
            if (!json.optBoolean("ok", false)) {
                return false to json.optString("error", "Gagal memuat katalog dari server.")
            }
            val dataObj = json.getJSONObject("data")
            val dataStr = dataObj.toString()
            saveCachedCatalog(dataStr)
            scheduleThumbnailCaching(dataObj.optJSONArray("books"))
            true to dataStr
        } catch (e: Exception) {
            false to (e.message ?: "Gagal terhubung ke Google Apps Script")
        }
    }

    fun recordBookView(serverUrl: String, bookId: String): Int {
        return try {
            if (serverUrl.isBlank()) return 0
            val url = buildApiUrl(serverUrl, mapOf("action" to "view", "id" to bookId))
            val body = fetchString(url, 12000)
            JSONObject(body).optInt("views", 0)
        } catch (_: Exception) {
            0
        }
    }

    private fun scheduleThumbnailCaching(books: JSONArray?) {
        if (books == null) return
        for (i in 0 until books.length()) {
            val b = books.optJSONObject(i) ?: continue
            val id = sanitizeId(b.optString("id", ""))
            val thumbUrl = b.optString("thumbnailUrl", "")
            if (id.isEmpty() || thumbUrl.isEmpty() || hasOfflineThumb(id)) continue
            if (!thumbInFlight.add(id)) continue

            thumbExecutor.execute {
                try {
                    val conn = openFollowingRedirects(thumbUrl, 12000, 15000)
                    try {
                        if (conn.responseCode in 200..299) {
                            val cType = (conn.contentType ?: "").lowercase()
                            if (cType.startsWith("image/")) {
                                val bytes = conn.inputStream.use { it.readBytes() }
                                if (bytes.size > 200) {
                                    val tmp = File(thumbsDir, "$id.jpg.part")
                                    tmp.writeBytes(bytes)
                                    tmp.renameTo(File(thumbsDir, "$id.jpg"))
                                }
                            }
                        }
                    } finally {
                        conn.disconnect()
                    }
                } catch (_: Exception) {
                } finally {
                    thumbInFlight.remove(id)
                }
            }
        }
    }

    /**
     * Mengunduh PDF dan langsung menyimpannya ke penyimpanan offline aplikasi.
     * 1) Mencoba direct download Google Drive (cepat & hemat RAM).
     * 2) Jika bukan file PDF langsung (misal folder privat / halaman konfirmasi), otomatis fallback ke
     *    unduhan berpotongan (chunked) dari Apps Script (aman sampai 100 MB!).
     */
    fun downloadBookForOffline(
        serverUrl: String,
        bookId: String,
        onProgress: (Int, String) -> Unit
    ): BookDownloadResult {
        val safeId = sanitizeId(bookId)
        if (safeId.isEmpty()) return BookDownloadResult.Error("ID buku tidak valid.")
        if (hasOfflineBook(safeId)) {
            return BookDownloadResult.Ready(getLocalBookUrl(safeId))
        }

        val targetFile = getBookFile(safeId)
        val partFile = File(booksDir, "$safeId.pdf.part")

        return try {
            onProgress(3, "Memeriksa informasi buku...")
            val infoUrl = buildApiUrl(serverUrl, mapOf("action" to "pdfInfo", "id" to safeId))
            val infoResp = JSONObject(fetchString(infoUrl, 30000))
            if (!infoResp.optBoolean("ok", false)) {
                return BookDownloadResult.Error(infoResp.optString("error", "Gagal memuat info buku"))
            }
            val info = infoResp.getJSONObject("data")
            val sizeMB = info.optString("sizeMB", "?")
            if (info.optBoolean("tooLarge", false)) {
                return BookDownloadResult.TooLarge(sizeMB)
            }

            val expectedSize = info.optLong("sizeBytes", 0L)
            val totalChunks = info.optInt("totalChunks", 1).coerceAtLeast(1)

            // ===== CARA 1 (CEPAT): Direct Download Google Drive =====
            onProgress(8, "Mengunduh cerita ($sizeMB MB)...")
            val directOk = tryDirectDriveDownload(safeId, partFile, expectedSize) { pct ->
                onProgress(pct, "Mengunduh & menyimpan offline... $pct% ($sizeMB MB)")
            }
            if (directOk && partFile.exists() && partFile.length() > 100) {
                if (targetFile.exists()) targetFile.delete()
                if (partFile.renameTo(targetFile)) {
                    onProgress(100, "Tersimpan offline! Membuka cerita...")
                    return BookDownloadResult.Ready(getLocalBookUrl(safeId))
                }
            }
            if (partFile.exists()) partFile.delete()

            // ===== CARA 2 (ANDAL): Unduhan Berpotongan via Apps Script =====
            BufferedOutputStream(FileOutputStream(partFile)).use { bos ->
                for (i in 0 until totalChunks) {
                    var chunkBytes: ByteArray? = null
                    var lastErr: Exception? = null
                    for (attempt in 0 until 3) {
                        try {
                            val chunkUrl = buildApiUrl(
                                serverUrl,
                                mapOf("action" to "pdfChunk", "id" to safeId, "index" to i.toString())
                            )
                            val resp = JSONObject(fetchString(chunkUrl, 60000))
                            if (!resp.optBoolean("ok", false)) {
                                throw IOException(resp.optString("error", "Potongan gagal dimuat"))
                            }
                            val b64 = resp.optString("chunk", "")
                            chunkBytes = Base64.decode(b64, Base64.DEFAULT)
                            break
                        } catch (e: Exception) {
                            lastErr = e
                            try { Thread.sleep(700L * (attempt + 1)) } catch (_: InterruptedException) {}
                        }
                    }
                    if (chunkBytes == null) {
                        throw lastErr ?: IOException("Gagal mengunduh bagian ${i + 1}")
                    }
                    bos.write(chunkBytes)
                    val pct = (((i + 1) * 100) / totalChunks).coerceIn(5, 99)
                    onProgress(pct, "Menyimpan cerita offline... $pct% ($sizeMB MB)")
                }
                bos.flush()
            }

            if (!isValidPdfFile(partFile)) {
                partFile.delete()
                return BookDownloadResult.Error("File yang diunduh bukan PDF yang valid.")
            }

            if (targetFile.exists()) targetFile.delete()
            if (!partFile.renameTo(targetFile)) {
                return BookDownloadResult.Error("Gagal menyimpan file ke memori perangkat.")
            }
            onProgress(100, "Tersimpan offline! Membuka cerita...")
            BookDownloadResult.Ready(getLocalBookUrl(safeId))
        } catch (e: Exception) {
            if (partFile.exists()) partFile.delete()
            BookDownloadResult.Error(e.message ?: "Koneksi terputus saat mengunduh buku")
        }
    }

    private fun tryDirectDriveDownload(
        bookId: String,
        destPart: File,
        expectedSize: Long,
        onProgress: (Int) -> Unit
    ): Boolean {
        return try {
            val url = "https://drive.google.com/uc?export=download&id=$bookId&confirm=t"
            val conn = openFollowingRedirects(url, 15000, 45000)
            try {
                if (conn.responseCode !in 200..299) return false
                val cType = (conn.contentType ?: "").lowercase()
                if (cType.contains("text/html")) return false

                BufferedInputStream(conn.inputStream).use { bis ->
                    val header = ByteArray(5)
                    val readHead = readFully(bis, header)
                    if (readHead < 5 || String(header, Charsets.US_ASCII) != "%PDF-") {
                        return false
                    }
                    val totalLen = if (conn.contentLengthLong > 0) conn.contentLengthLong else expectedSize
                    var downloaded = readHead.toLong()
                    var lastPct = 8

                    BufferedOutputStream(FileOutputStream(destPart)).use { bos ->
                        bos.write(header, 0, readHead)
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = bis.read(buf)
                            if (n <= 0) break
                            bos.write(buf, 0, n)
                            downloaded += n
                            if (totalLen > 0) {
                                val pct = ((downloaded * 98) / totalLen).toInt().coerceIn(8, 98)
                                if (pct >= lastPct + 3) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        bos.flush()
                    }
                    downloaded > 100
                }
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun readFully(input: BufferedInputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun isValidPdfFile(file: File): Boolean {
        if (!file.exists() || file.length() < 10) return false
        return try {
            FileInputStream(file).use { fis ->
                val head = ByteArray(5)
                val n = fis.read(head)
                n == 5 && String(head, Charsets.US_ASCII) == "%PDF-"
            }
        } catch (_: Exception) {
            false
        }
    }

    fun exportToDownloads(bookId: String, bookName: String): Pair<Boolean, String> {
        val src = getBookFile(bookId)
        if (!src.exists() || src.length() < 100) {
            return false to "Buka buku terlebih dahulu agar tersimpan offline sebelum menyalin ke folder Unduhan."
        }
        val cleanName = bookName.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { bookId } + ".pdf"

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, cleanName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/PerpustakaanCeritaAnak")
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return false to "Gagal membuat file di folder Downloads."
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(src).use { it.copyTo(out) }
                }
                true to "Disimpan ke Downloads/PerpustakaanCeritaAnak/$cleanName"
            } else {
                @Suppress("DEPRECATION")
                val dlDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "PerpustakaanCeritaAnak"
                ).apply { mkdirs() }
                val dest = File(dlDir, cleanName)
                FileInputStream(src).use { input ->
                    FileOutputStream(dest).use { output -> input.copyTo(output) }
                }
                true to "Disimpan ke Downloads/PerpustakaanCeritaAnak/$cleanName"
            }
        } catch (e: Exception) {
            false to ("Gagal menyimpan ke Downloads: ${e.message}")
        }
    }
}
