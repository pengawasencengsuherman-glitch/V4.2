package com.example.service

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.util.Log
import com.example.core.SignalDirection
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-device, zero-API-key TextToSpeech speaker announcing aligned BUY/SELL confluence signals.
 */
class VoiceAlertSpeaker(private val context: Context) : TextToSpeech.OnInitListener {

    companion object {
        private const val TAG = "VoiceAlertSpeaker"
        private const val UTTERANCE_CONFLUENCE = "zuhri_confluence_alert"
        private const val UTTERANCE_TEST = "zuhri_voice_test"
    }

    private var tts: TextToSpeech? = null
    private val isReady = AtomicBoolean(false)
    private var isIndonesianSupported = true
    private val pendingMessages = ArrayDeque<Triple<String, String, String>>()

    @Synchronized
    private fun ensureInitialized() {
        if (tts != null) return
        try {
            tts = TextToSpeech(context.applicationContext, this)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize TextToSpeech", e)
        }
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            Log.w(TAG, "TTS init failed with status=$status")
            isReady.set(false)
            return
        }
        val engine = tts ?: return
        try {
            val idLocale = Locale.Builder().setLanguage("id").setRegion("ID").build()
            val langResult = engine.setLanguage(idLocale)
            if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                isIndonesianSupported = false
                engine.language = Locale.US
            } else {
                isIndonesianSupported = true
            }

            engine.setSpeechRate(0.95f)
            engine.setPitch(1.02f)
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            isReady.set(true)

            synchronized(this) {
                while (pendingMessages.isNotEmpty()) {
                    val (idText, enText, id) = pendingMessages.removeFirst()
                    val finalText = if (isIndonesianSupported) idText else enText
                    speakNow(engine, finalText, id, flush = false)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error configuring TTS", e)
        }
    }

    fun speakConfluence(
        direction: SignalDirection,
        playbookCode: String,
        agreementCount: Int,
        totalEngines: Int
    ) {
        val dirWord = if (direction == SignalDirection.BUY) "BUY" else "SELL"
        val idText = when {
            agreementCount >= 9 -> "Perhatian. Sinyal absolut sembilan dari sembilan XAUUSD searah $dirWord. Seluruh 9 mesin dan 6 keluarga strategi sepakat $dirWord."
            agreementCount >= 8 -> "Perhatian. Sinyal mutlak XAUUSD searah $dirWord. $agreementCount dari $totalEngines mesin sepakat $dirWord."
            agreementCount >= 7 -> "Perhatian. Sinyal mutlak XAUUSD searah $dirWord. $agreementCount dari $totalEngines mesin independen sepakat $dirWord."
            agreementCount >= 6 -> "Perhatian. Sinyal sempurna mutlak XAUUSD searah $dirWord. $agreementCount dari $totalEngines mesin sepakat $dirWord."
            agreementCount >= 5 -> "Perhatian. Sinyal mutlak XAUUSD searah $dirWord. $agreementCount dari $totalEngines mesin sepakat $dirWord."
            agreementCount >= 4 -> "Perhatian. Sinyal sempurna XAUUSD searah $dirWord. $agreementCount dari $totalEngines mesin sepakat $dirWord."
            agreementCount >= 3 -> "Perhatian. Sinyal super kuat XAUUSD searah $dirWord. $agreementCount dari $totalEngines mesin independen sepakat $dirWord."
            else -> "Perhatian. Sinyal XAUUSD searah $dirWord. $agreementCount dari $totalEngines mesin sepakat."
        }
        val enText = when {
            agreementCount >= 9 -> "Absolute nona alert. All 9 independent engines across 6 strategy families aligned XAUUSD $dirWord."
            agreementCount >= 8 -> "Maximum octa alert. $agreementCount of $totalEngines engines aligned XAUUSD $dirWord."
            agreementCount >= 7 -> "Maximum hepta alert. $agreementCount of $totalEngines engines aligned XAUUSD $dirWord."
            agreementCount >= 6 -> "Maximum hexa alert. $agreementCount of $totalEngines engines aligned XAUUSD $dirWord."
            agreementCount >= 5 -> "Maximum alert. $agreementCount of $totalEngines engines aligned XAUUSD $dirWord."
            agreementCount >= 4 -> "Perfect alert. $agreementCount of $totalEngines engines aligned XAUUSD $dirWord."
            agreementCount >= 3 -> "Super alert. $agreementCount of $totalEngines engines aligned XAUUSD $dirWord."
            else -> "Alert. $agreementCount of $totalEngines engines aligned XAUUSD $dirWord."
        }
        enqueueSpeech(idText, enText, UTTERANCE_CONFLUENCE)
    }

    fun speakTest(direction: SignalDirection) {
        val dirWord = if (direction == SignalDirection.BUY) "BUY" else "SELL"
        val idText = "Tes suara aktif. Sinyal emas searah $dirWord."
        val enText = "Voice test active. Aligned gold $dirWord signal."
        enqueueSpeech(idText, enText, UTTERANCE_TEST, flush = true)
    }

    fun speakTradeMilestone(idText: String, enText: String) {
        enqueueSpeech(idText, enText, "zuhri_trade_milestone", flush = false)
    }

    @Synchronized
    private fun enqueueSpeech(idText: String, enText: String, utteranceId: String, flush: Boolean = false) {
        ensureInitialized()
        val engine = tts
        if (engine != null && isReady.get()) {
            val message = if (isIndonesianSupported) idText else enText
            speakNow(engine, message, utteranceId, flush)
        } else {
            if (flush) pendingMessages.clear()
            while (pendingMessages.size >= 3) pendingMessages.removeFirst()
            pendingMessages.addLast(Triple(idText, enText, utteranceId))
        }
    }

    private fun speakNow(engine: TextToSpeech, text: String, utteranceId: String, flush: Boolean) {
        try {
            val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            engine.speak(text, mode, null, utteranceId)
        } catch (e: Exception) {
            Log.e(TAG, "TTS speak failed", e)
        }
    }

    @Synchronized
    fun shutdown() {
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        } finally {
            tts = null
            isReady.set(false)
            pendingMessages.clear()
        }
    }
}