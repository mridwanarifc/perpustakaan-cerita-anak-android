package com.perpustakaan.ceritaanak

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.TimeUnit

class OcrManager {

    @Volatile
    private var recognizer: TextRecognizer? = null

    private fun getOrCreateRecognizer(): TextRecognizer {
        recognizer?.let { return it }
        synchronized(this) {
            recognizer?.let { return it }
            val client = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            recognizer = client
            return client
        }
    }

    fun recognizeFromDataUrl(dataUrl: String): String {
        var bitmap: Bitmap? = null
        return try {
            val base64Part = if (dataUrl.contains(",")) {
                dataUrl.substringAfter(",")
            } else {
                dataUrl
            }
            if (base64Part.isBlank()) return ""

            val bytes = Base64.decode(base64Part, Base64.DEFAULT)
            if (bytes.isEmpty()) return ""

            bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return ""
            val image = InputImage.fromBitmap(bitmap, 0)
            val visionText = Tasks.await(getOrCreateRecognizer().process(image), 20, TimeUnit.SECONDS)

            // Urutkan blok teks dari atas ke bawah lalu kiri ke kanan sesuai alur cerita
            val sortedBlocks = visionText.textBlocks.sortedWith(
                compareBy({ (it.boundingBox?.top ?: 0) / 40 }, { it.boundingBox?.left ?: 0 })
            )

            val result = sortedBlocks.joinToString("\n") { block ->
                block.lines.joinToString(" ") { line -> line.text.trim() }.trim()
            }.trim()

            result.ifEmpty { visionText.text.trim() }
        } catch (_: Throwable) {
            ""
        } finally {
            try {
                bitmap?.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    fun close() {
        try {
            synchronized(this) {
                recognizer?.close()
                recognizer = null
            }
        } catch (_: Throwable) {
        }
    }
}
