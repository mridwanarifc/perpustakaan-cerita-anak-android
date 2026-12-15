package com.perpustakaan.ceritaanak

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class TtsManager(
    context: Context,
    private val onDone: (String) -> Unit,
    private val onError: (String, String) -> Unit
) : TextToSpeech.OnInitListener {

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var ready: Boolean = false

    @Volatile
    private var initializing: Boolean = false

    init {
        initEngine()
    }

    private fun initEngine() {
        if (initializing) return
        initializing = true
        val startInit = Runnable {
            try {
                synchronized(lock) {
                    if (tts == null) {
                        tts = TextToSpeech(appContext, this)
                    } else {
                        initializing = false
                    }
                }
            } catch (_: Throwable) {
                initializing = false
                ready = false
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            startInit.run()
        } else {
            mainHandler.post(startInit)
        }
    }

    override fun onInit(status: Int) {
        initializing = false
        if (status == TextToSpeech.SUCCESS) {
            try {
                synchronized(lock) {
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
                }
                ready = true
            } catch (_: Throwable) {
                ready = false
            }
        } else {
            ready = false
        }
    }

    fun isReady(): Boolean {
        if (!ready && tts == null) initEngine()
        return ready && tts != null
    }

    /**
     * Membersihkan karakter NUL (\u0000), karakter kontrol, dan UTF-16 surrogate
     * tak berpasangan dari hasil ekstraksi PDF agar tidak memicu crash JNI / Binder IPC.
     */
    private fun sanitizeForBinder(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            when {
                ch == '\u0000' || ch == '\u007F' -> {
                    // Abaikan karakter NUL / DEL
                }
                ch < ' ' && ch != '\n' && ch != '\r' && ch != '\t' -> {
                    // Abaikan karakter kontrol ASCII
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

    fun getVoicesJson(): String {
        return try {
            if (!isReady()) return "[]"
            val engine = tts ?: return "[]"
            val rawVoices: Set<Voice> = try {
                synchronized(lock) { engine.voices } ?: emptySet()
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
            arr.toString()
        } catch (_: Throwable) {
            "[]"
        }
    }

    fun speak(utteranceId: String, text: String, langCode: String, rate: Float, voiceURI: String): Boolean {
        return try {
            if (!isReady()) {
                initEngine()
                return false
            }
            val engine = tts ?: return false
            val cleanText = sanitizeForBinder(text)
            val cleanUtteranceId = sanitizeForBinder(utteranceId).ifEmpty { "utt_safe" }

            // Jika baris hanya berisi tanda baca/simbol kosong, lewati ke kalimat berikutnya
            if (cleanText.isEmpty()) {
                mainHandler.post {
                    try {
                        onDone(cleanUtteranceId)
                    } catch (_: Throwable) {
                    }
                }
                return true
            }

            synchronized(lock) {
                try {
                    engine.setSpeechRate(rate.coerceIn(0.5f, 2.5f))
                } catch (_: Throwable) {
                }

                val isEn = langCode.lowercase(Locale.ROOT).startsWith("en")
                val targetLocale = if (isEn) Locale.US else Locale("id", "ID")

                var appliedVoice = false
                try {
                    val voices = engine.voices ?: emptySet()
                    if (voiceURI.isNotBlank()) {
                        val chosen = voices.firstOrNull { it.name == voiceURI }
                        if (chosen != null) {
                            engine.voice = chosen
                            appliedVoice = true
                        }
                    }
                    if (!appliedVoice) {
                        val best = voices.filter { v ->
                            val l = (v.locale?.language ?: "").lowercase(Locale.ROOT)
                            if (isEn) l == "en" else (l == "id" || l == "in")
                        }.sortedWith(
                            compareByDescending<Voice> {
                                try { !it.isNetworkConnectionRequired } catch (_: Throwable) { false }
                            }.thenByDescending {
                                try { it.quality } catch (_: Throwable) { 0 }
                            }.thenByDescending {
                                it.locale?.country.equals(targetLocale.country, ignoreCase = true)
                            }
                        ).firstOrNull()

                        if (best != null) {
                            engine.voice = best
                            appliedVoice = true
                        }
                    }
                } catch (_: Throwable) {
                    appliedVoice = false
                }

                if (!appliedVoice) {
                    try {
                        val langRes = engine.setLanguage(targetLocale)
                        if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                            engine.language = Locale.getDefault()
                        }
                    } catch (_: Throwable) {
                    }
                }

                val params = Bundle()
                val res = engine.speak(cleanText, TextToSpeech.QUEUE_FLUSH, params, cleanUtteranceId)
                if (res != TextToSpeech.SUCCESS) {
                    ready = false
                    initEngine()
                    false
                } else {
                    true
                }
            }
        } catch (_: Throwable) {
            ready = false
            initEngine()
            false
        }
    }

    fun stop() {
        try {
            synchronized(lock) {
                tts?.stop()
            }
        } catch (_: Throwable) {
        }
    }

    fun shutdown() {
        try {
            synchronized(lock) {
                tts?.stop()
                tts?.shutdown()
                tts = null
            }
        } catch (_: Throwable) {
        } finally {
            ready = false
            initializing = false
        }
    }
}
