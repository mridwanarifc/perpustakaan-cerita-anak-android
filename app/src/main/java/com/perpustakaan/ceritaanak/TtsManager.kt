package com.perpustakaan.ceritaanak

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors

class TtsManager(
    context: Context,
    private val onDone: (String) -> Unit,
    private val onError: (String, String) -> Unit
) {
    private val appContext: Context = context.applicationContext
    // Semua operasi TextToSpeech dijalankan berurutan pada 1 thread tunggal
    // untuk mencegah race condition (crash native/JNI) & tidak memblokir WebView.
    private val ttsExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var ready: Boolean = false

    @Volatile
    private var initializing: Boolean = false

    @Volatile
    private var triedGoogleFallback: Boolean = false

    @Volatile
    private var cachedVoicesJson: String = "[]"

    init {
        scheduleInit(useGoogleEngine = false)
    }

    private fun scheduleInit(useGoogleEngine: Boolean) {
        if (initializing) return
        initializing = true
        ttsExecutor.execute {
            try {
                try {
                    tts?.stop()
                    tts?.shutdown()
                } catch (_: Throwable) {
                }
                tts = null
                ready = false

                val listener = TextToSpeech.OnInitListener { status ->
                    ttsExecutor.execute {
                        handleInitResult(status, useGoogleEngine)
                    }
                }

                tts = if (useGoogleEngine) {
                    TextToSpeech(appContext, listener, "com.google.android.tts")
                } else {
                    TextToSpeech(appContext, listener)
                }
            } catch (_: Throwable) {
                initializing = false
                ready = false
                if (!useGoogleEngine && !triedGoogleFallback) {
                    triedGoogleFallback = true
                    scheduleInit(useGoogleEngine = true)
                }
            }
        }
    }

    private fun handleInitResult(status: Int, wasGoogleEngine: Boolean) {
        initializing = false
        if (status == TextToSpeech.SUCCESS && tts != null) {
            try {
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}

                    override fun onDone(utteranceId: String?) {
                        if (!utteranceId.isNullOrEmpty()) {
                            try {
                                onDone(utteranceId)
                            } catch (_: Throwable) {
                            }
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (!utteranceId.isNullOrEmpty()) {
                            try {
                                onError(utteranceId, "TTS error")
                            } catch (_: Throwable) {
                            }
                        }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (!utteranceId.isNullOrEmpty()) {
                            try {
                                onError(utteranceId, "TTS error $errorCode")
                            } catch (_: Throwable) {
                            }
                        }
                    }
                })
                ready = true
                refreshVoicesCacheInternal()
            } catch (_: Throwable) {
                ready = false
            }
        } else {
            ready = false
            if (!wasGoogleEngine && !triedGoogleFallback) {
                triedGoogleFallback = true
                scheduleInit(useGoogleEngine = true)
            }
        }
    }

    fun isReady(): Boolean {
        if (!ready && !initializing) {
            scheduleInit(useGoogleEngine = false)
        }
        return ready && tts != null
    }

    fun getVoicesJson(): String {
        if (!ready && !initializing) {
            scheduleInit(useGoogleEngine = false)
        }
        return cachedVoicesJson
    }

    private fun refreshVoicesCacheInternal() {
        try {
            val engine = tts ?: return
            val rawVoices: Set<Voice> = try {
                engine.voices ?: emptySet()
            } catch (_: Throwable) {
                emptySet()
            }

            data class VoiceItem(
                val uri: String,
                val label: String,
                val lang: String,
                val offline: Boolean
            )

            val parsed = mutableListOf<VoiceItem>()
            for (v in rawVoices) {
                try {
                    val vName = v.name ?: continue
                    val vLocale = v.locale ?: continue
                    val features = try {
                        v.features ?: emptySet()
                    } catch (_: Throwable) {
                        emptySet()
                    }
                    // Lewati paket suara yang belum terunduh di perangkat
                    if (features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue

                    val langCode = (vLocale.language ?: "").lowercase(Locale.ROOT)
                    if (langCode != "id" && langCode != "in" && langCode != "en") continue

                    val isOffline = try {
                        !v.isNetworkConnectionRequired
                    } catch (_: Throwable) {
                        true
                    }
                    val rawTag = try {
                        vLocale.toLanguageTag()
                    } catch (_: Throwable) {
                        if (langCode == "en") "en-US" else "id-ID"
                    }
                    val normalizedLang = if (rawTag.startsWith("in", ignoreCase = true)) {
                        "id" + rawTag.substring(2)
                    } else {
                        rawTag
                    }
                    val shortName = vName.substringAfterLast("#").ifBlank { vName }
                    val offlineTag = if (isOffline) "Offline" else "Online"
                    parsed.add(
                        VoiceItem(
                            uri = vName,
                            label = "$shortName ($offlineTag)",
                            lang = normalizedLang,
                            offline = isOffline
                        )
                    )
                } catch (_: Throwable) {
                }
            }

            val finalList = parsed.filter { it.offline }.ifEmpty { parsed }
                .sortedWith(compareBy({ it.lang }, { !it.offline }, { it.label }))

            val arr = JSONArray()
            for (item in finalList) {
                arr.put(JSONObject().apply {
                    put("voiceURI", item.uri)
                    put("name", item.label)
                    put("lang", item.lang)
                    put("offline", item.offline)
                })
            }
            cachedVoicesJson = arr.toString()
        } catch (_: Throwable) {
            cachedVoicesJson = "[]"
        }
    }

    /**
     * Membersihkan karakter NUL (\u0000), karakter kontrol, dan UTF-16 surrogate
     * tak berpasangan dari ekstraksi teks PDF agar aman dikirim lewat Android Binder IPC.
     */
    private fun sanitizeForBinder(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            when {
                ch == '\u0000' || ch == '\u007F' -> {
                    // Abaikan NUL / DEL
                }
                ch < ' ' && ch != '\n' && ch != '\r' && ch != '\t' -> {
                    // Abaikan karakter kontrol
                }
                Character.isHighSurrogate(ch) -> {
                    if (i + 1 < raw.length && Character.isLowSurrogate(raw[i + 1])) {
                        sb.append(ch)
                        sb.append(raw[i + 1])
                        i++
                    }
                }
                Character.isLowSurrogate(ch) -> {
                    // Abaikan low surrogate tanpa pasangan
                }
                else -> sb.append(ch)
            }
            i++
        }
        val cleaned = sb.toString().replace(Regex("\\s+"), " ").trim()
        val maxLen = try {
            TextToSpeech.getMaxSpeechInputLength().coerceIn(500, 3500)
        } catch (_: Throwable) {
            3500
        }
        return if (cleaned.length > maxLen) cleaned.substring(0, maxLen) else cleaned
    }

    fun speak(utteranceId: String, text: String, langCode: String, rate: Float, voiceURI: String): Boolean {
        if (!ready || tts == null) {
            if (!initializing) scheduleInit(useGoogleEngine = false)
            return false
        }

        val cleanText = sanitizeForBinder(text)
        val cleanUtteranceId = sanitizeForBinder(utteranceId).ifEmpty { "utt_safe" }

        ttsExecutor.execute {
            try {
                val engine = tts
                if (!ready || engine == null) {
                    onError(cleanUtteranceId, "TTS belum siap")
                    return@execute
                }

                // Jika baris kosong / hanya tanda baca, langsung lanjut ke kalimat berikutnya
                if (cleanText.isEmpty()) {
                    onDone(cleanUtteranceId)
                    return@execute
                }

                try {
                    engine.setSpeechRate(rate.coerceIn(0.5f, 2.5f))
                } catch (_: Throwable) {
                }

                val isEn = langCode.lowercase(Locale.ROOT).startsWith("en")
                val targetLocale = if (isEn) Locale.US else Locale("id", "ID")

                // Gunakan setVoice HANYA jika pengguna memilih suara spesifik di dropdown
                var appliedCustomVoice = false
                if (voiceURI.isNotBlank()) {
                    try {
                        val voices = engine.voices ?: emptySet()
                        val chosen = voices.firstOrNull { it.name == voiceURI }
                        if (chosen != null) {
                            val resVoice = engine.setVoice(chosen)
                            appliedCustomVoice = (resVoice == TextToSpeech.SUCCESS)
                        }
                    } catch (_: Throwable) {
                        appliedCustomVoice = false
                    }
                }

                // Default aman di semua merek HP Android: gunakan setLanguage()
                if (!appliedCustomVoice) {
                    try {
                        var langRes = engine.setLanguage(targetLocale)
                        if (!isEn && (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED)) {
                            langRes = engine.setLanguage(Locale("in", "ID"))
                        }
                        if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                            langRes = engine.setLanguage(Locale.US)
                        }
                        if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                            engine.setLanguage(Locale.getDefault())
                        }
                    } catch (_: Throwable) {
                    }
                }

                val params = Bundle()
                val res = engine.speak(cleanText, TextToSpeech.QUEUE_FLUSH, params, cleanUtteranceId)
                if (res != TextToSpeech.SUCCESS) {
                    ready = false
                    onError(cleanUtteranceId, "Gagal memulai suara ($res)")
                    scheduleInit(useGoogleEngine = false)
                }
            } catch (t: Throwable) {
                ready = false
                try {
                    onError(cleanUtteranceId, t.message ?: "TTS exception")
                } catch (_: Throwable) {
                }
                scheduleInit(useGoogleEngine = false)
            }
        }
        return true
    }

    fun stop() {
        ttsExecutor.execute {
            try {
                tts?.stop()
            } catch (_: Throwable) {
            }
        }
    }

    fun shutdown() {
        ttsExecutor.execute {
            try {
                tts?.stop()
                tts?.shutdown()
            } catch (_: Throwable) {
            } finally {
                tts = null
                ready = false
                initializing = false
            }
        }
    }
}
