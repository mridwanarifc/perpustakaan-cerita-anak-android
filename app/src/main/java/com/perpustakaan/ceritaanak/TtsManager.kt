package com.perpustakaan.ceritaanak

import android.content.Context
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

    private var tts: TextToSpeech? = null
    @Volatile
    private var ready: Boolean = false

    init {
        try {
            tts = TextToSpeech(context.applicationContext, this)
        } catch (_: Exception) {
            ready = false
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ready = true
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}

                override fun onDone(utteranceId: String?) {
                    if (!utteranceId.isNullOrEmpty()) onDone(utteranceId)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (!utteranceId.isNullOrEmpty()) onError(utteranceId, "TTS error")
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (!utteranceId.isNullOrEmpty()) onError(utteranceId, "TTS error $errorCode")
                }
            })
        } else {
            ready = false
        }
    }

    fun isReady(): Boolean = ready

    fun getVoicesJson(): String {
        val arr = JSONArray()
        if (!ready) return arr.toString()
        try {
            val voices = tts?.voices ?: emptySet()
            val filtered = voices.filter { v ->
                val lang = v.locale?.language?.lowercase(Locale.ROOT) ?: ""
                (lang == "id" || lang == "in" || lang == "en") && !v.isNetworkConnectionRequired
            }.ifEmpty {
                voices.filter { v ->
                    val lang = v.locale?.language?.lowercase(Locale.ROOT) ?: ""
                    lang == "id" || lang == "in" || lang == "en"
                }
            }.sortedWith(compareBy<Voice>({ it.locale?.language ?: "" }, { it.isNetworkConnectionRequired }, { it.name }))

            for (v in filtered) {
                val langTag = v.locale?.toLanguageTag() ?: "id-ID"
                val normalizedLang = if (langTag.startsWith("in", ignoreCase = true)) {
                    "id" + langTag.substring(2)
                } else langTag
                arr.put(JSONObject().apply {
                    put("voiceURI", v.name)
                    put("name", formatVoiceLabel(v, normalizedLang))
                    put("lang", normalizedLang)
                    put("offline", !v.isNetworkConnectionRequired)
                })
            }
        } catch (_: Exception) {
        }
        return arr.toString()
    }

    private fun formatVoiceLabel(v: Voice, lang: String): String {
        val offlineTag = if (!v.isNetworkConnectionRequired) "Offline" else "Online"
        val shortName = v.name.substringAfterLast("#").ifBlank { v.name }
        return "$shortName ($offlineTag)"
    }

    fun speak(utteranceId: String, text: String, langCode: String, rate: Float, voiceURI: String): Boolean {
        if (!ready || tts == null) return false
        return try {
            val engine = tts ?: return false
            engine.setSpeechRate(rate.coerceIn(0.5f, 2.5f))

            var appliedVoice = false
            val voices = engine.voices ?: emptySet()
            if (voiceURI.isNotBlank()) {
                val chosen = voices.firstOrNull { it.name == voiceURI }
                if (chosen != null) {
                    engine.voice = chosen
                    appliedVoice = true
                }
            }

            if (!appliedVoice) {
                val isEn = langCode.lowercase(Locale.ROOT).startsWith("en")
                val targetLocale = if (isEn) Locale.US else Locale("id", "ID")
                val best = voices.filter { v ->
                    val l = v.locale?.language?.lowercase(Locale.ROOT) ?: ""
                    if (isEn) l == "en" else (l == "id" || l == "in")
                }.sortedWith(
                    compareByDescending<Voice> { !it.isNetworkConnectionRequired }
                        .thenByDescending { it.quality }
                        .thenByDescending { it.locale?.country.equals(targetLocale.country, ignoreCase = true) }
                ).firstOrNull()

                if (best != null) {
                    engine.voice = best
                } else {
                    engine.language = targetLocale
                }
            }

            val res = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            res == TextToSpeech.SUCCESS
        } catch (_: Exception) {
            false
        }
    }

    fun stop() {
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    fun shutdown() {
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        ready = false
        tts = null
    }
}
