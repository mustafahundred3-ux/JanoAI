package com.assistant.screenagent

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID

class ScreenReaderTts(
    context: Context,
    private val onStatus: ((String) -> Unit)? = null,
    private val onAvailabilityChanged: ((TtsAvailability) -> Unit)? = null
) : TextToSpeech.OnInitListener {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var urduAvailable = false

    @Volatile
    private var englishAvailable = false

    @Volatile
    private var currentSessionId = 0

    @Volatile
    private var queue: List<SpeechChunk> = emptyList()

    @Volatile
    private var queueIndex = 0

    @Volatile
    private var onQueueFinished: (() -> Unit)? = null

    @Volatile
    var isSpeaking: Boolean = false
        private set

    private data class SpeechChunk(
        val text: String,
        val isUrdu: Boolean
    )

    private val urduLocalePk = Locale("ur", "PK")
    private val urduLocaleGeneric = Locale("ur")

    init {
        tts = TextToSpeech(appContext, this)
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            initialized = false
            val info = TtsAvailability(
                ready = false,
                urduAvailable = false,
                englishAvailable = false,
                statusMessage = "TTS failed to initialize. Install Google Speech Services."
            )
            postAvailability(info)
            return
        }

        initialized = true
        val engine = tts ?: return

        urduAvailable = isLocaleSupported(engine, urduLocalePk) || isLocaleSupported(engine, urduLocaleGeneric)
        englishAvailable = isLocaleSupported(engine, Locale.US) ||
            isLocaleSupported(engine, Locale.UK) ||
            isLocaleSupported(engine, Locale.ENGLISH)

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                // No-op
            }

            override fun onDone(utteranceId: String?) {
                mainHandler.post {
                    handleUtteranceDone(utteranceId)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                mainHandler.post {
                    handleUtteranceDone(utteranceId)
                }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                mainHandler.post {
                    handleUtteranceDone(utteranceId)
                }
            }
        })

        val statusMsg = buildString {
            append("TTS ready • ")
            append(if (urduAvailable) "Urdu: OK" else "Urdu: missing (tap TTS Voices to install)")
            append(" • ")
            append(if (englishAvailable) "English: OK" else "English: default")
        }

        postAvailability(
            TtsAvailability(
                ready = true,
                urduAvailable = urduAvailable,
                englishAvailable = englishAvailable,
                statusMessage = statusMsg
            )
        )
    }

    fun getAvailability(): TtsAvailability {
        if (!initialized) {
            return TtsAvailability(
                ready = false,
                urduAvailable = false,
                englishAvailable = false,
                statusMessage = "TTS engine is initializing..."
            )
        }
        val msg = buildString {
            append("TTS ready • ")
            append(if (urduAvailable) "Urdu: OK" else "Urdu: missing (tap TTS Voices)")
            append(" • ")
            append(if (englishAvailable) "English: OK" else "English: default")
        }
        return TtsAvailability(true, urduAvailable, englishAvailable, msg)
    }

    /**
     * Reads text aloud in Urdu, English, or automatic per-paragraph Urdu/English detection.
     * Long books and web articles are split into safe chunks automatically.
     */
    fun speak(
        text: String,
        languageMode: String = Prefs.getTtsLanguage(appContext),
        speechRate: Float = Prefs.getTtsRate(appContext),
        onComplete: (() -> Unit)? = null
    ) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) {
            onComplete?.invoke()
            return
        }

        if (!initialized) {
            postStatus("TTS is still loading, please try again in a moment.")
            onComplete?.invoke()
            return
        }

        stopInternal(notifyStatus = false)

        val chunks = buildSpeechChunks(cleaned, languageMode)
        if (chunks.isEmpty()) {
            onComplete?.invoke()
            return
        }

        currentSessionId += 1
        queue = chunks
        queueIndex = 0
        onQueueFinished = onComplete
        isSpeaking = true
        tts?.setSpeechRate(speechRate.coerceIn(0.6f, 1.8f))

        speakCurrentChunk(currentSessionId)
    }

    fun stop() {
        stopInternal(notifyStatus = true)
    }

    fun shutdown() {
        stopInternal(notifyStatus = false)
        try {
            tts?.shutdown()
        } catch (_: Exception) {
            // Ignore shutdown errors
        }
        tts = null
        initialized = false
    }

    private fun stopInternal(notifyStatus: Boolean) {
        currentSessionId += 1
        queue = emptyList()
        queueIndex = 0
        onQueueFinished = null
        isSpeaking = false
        try {
            tts?.stop()
        } catch (_: Exception) {
            // Ignore
        }
        if (notifyStatus) {
            postStatus("Reading stopped.")
        }
    }

    private fun speakCurrentChunk(sessionId: Int) {
        if (sessionId != currentSessionId) return
        val engine = tts ?: return
        val currentQueue = queue
        if (queueIndex >= currentQueue.size) {
            val callback = onQueueFinished
            queue = emptyList()
            queueIndex = 0
            onQueueFinished = null
            isSpeaking = false
            callback?.invoke()
            return
        }

        val chunk = currentQueue[queueIndex]
        val langTag = applyLanguageForChunk(engine, chunk.isUrdu)
        val utteranceId = "${sessionId}_${queueIndex}_${UUID.randomUUID().toString().take(8)}"

        postStatus("Reading ($langTag ${queueIndex + 1}/${currentQueue.size})...")
        val res = engine.speak(chunk.text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (res != TextToSpeech.SUCCESS) {
            queueIndex += 1
            mainHandler.post { speakCurrentChunk(sessionId) }
        }
    }

    private fun handleUtteranceDone(utteranceId: String?) {
        if (utteranceId == null) return
        val prefix = "${currentSessionId}_"
        if (!utteranceId.startsWith(prefix)) return
        queueIndex += 1
        speakCurrentChunk(currentSessionId)
    }

    private fun applyLanguageForChunk(engine: TextToSpeech, preferUrdu: Boolean): String {
        if (preferUrdu) {
            val pkResult = engine.setLanguage(urduLocalePk)
            if (pkResult != TextToSpeech.LANG_MISSING_DATA && pkResult != TextToSpeech.LANG_NOT_SUPPORTED) {
                return "UR"
            }
            val urResult = engine.setLanguage(urduLocaleGeneric)
            if (urResult != TextToSpeech.LANG_MISSING_DATA && urResult != TextToSpeech.LANG_NOT_SUPPORTED) {
                return "UR"
            }
            // Fall back to default English if Urdu voice pack isn't installed
            engine.setLanguage(Locale.US)
            return "UR→EN"
        }

        val usResult = engine.setLanguage(Locale.US)
        if (usResult != TextToSpeech.LANG_MISSING_DATA && usResult != TextToSpeech.LANG_NOT_SUPPORTED) {
            return "EN"
        }
        engine.setLanguage(Locale.ENGLISH)
        return "EN"
    }

    private fun isLocaleSupported(engine: TextToSpeech, locale: Locale): Boolean {
        return try {
            val result = engine.isLanguageAvailable(locale)
            result == TextToSpeech.LANG_AVAILABLE ||
                result == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
                result == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
        } catch (_: Exception) {
            false
        }
    }

    private fun buildSpeechChunks(text: String, languageMode: String): List<SpeechChunk> {
        val maxLen = (try {
            TextToSpeech.getMaxSpeechInputLength()
        } catch (_: Exception) {
            3500
        } - 200).coerceIn(400, 3200)

        val paragraphs = text.split(Regex("\\n+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val result = mutableListOf<SpeechChunk>()
        val buffer = StringBuilder()
        var bufferIsUrdu: Boolean? = null

        fun flushBuffer() {
            val built = buffer.toString().trim()
            if (built.isNotEmpty()) {
                result.add(SpeechChunk(built, bufferIsUrdu ?: false))
            }
            buffer.clear()
            bufferIsUrdu = null
        }

        for (para in paragraphs) {
            val isUrdu = when (languageMode) {
                Prefs.LANG_URDU -> true
                Prefs.LANG_ENGLISH -> false
                else -> containsSignificantUrduOrArabic(para)
            }

            val pieces = splitLongParagraph(para, maxLen)
            for (piece in pieces) {
                if (bufferIsUrdu != null && bufferIsUrdu != isUrdu) {
                    flushBuffer()
                }
                if (buffer.isNotEmpty() && buffer.length + piece.length + 2 > maxLen) {
                    flushBuffer()
                }
                if (buffer.isNotEmpty()) buffer.append(". ")
                buffer.append(piece)
                bufferIsUrdu = isUrdu
            }
        }
        flushBuffer()
        return result
    }

    private fun splitLongParagraph(paragraph: String, maxLen: Int): List<String> {
        if (paragraph.length <= maxLen) return listOf(paragraph)

        val pieces = mutableListOf<String>()
        val sentences = paragraph.split(Regex("(?<=[.!?\\u06D4\\u061F])\\s+"))
        val current = StringBuilder()

        for (sentence in sentences) {
            val s = sentence.trim()
            if (s.isEmpty()) continue
            if (s.length > maxLen) {
                if (current.isNotEmpty()) {
                    pieces.add(current.toString().trim())
                    current.clear()
                }
                // Hard wrap very long run-on strings by whitespace
                var start = 0
                while (start < s.length) {
                    var end = (start + maxLen).coerceAtMost(s.length)
                    if (end < s.length) {
                        val lastSpace = s.lastIndexOf(' ', end)
                        if (lastSpace > start + maxLen / 2) end = lastSpace
                    }
                    pieces.add(s.substring(start, end).trim())
                    start = end
                }
                continue
            }

            if (current.isNotEmpty() && current.length + s.length + 1 > maxLen) {
                pieces.add(current.toString().trim())
                current.clear()
            }
            if (current.isNotEmpty()) current.append(' ')
            current.append(s)
        }
        if (current.isNotEmpty()) pieces.add(current.toString().trim())
        return pieces
    }

    private fun postStatus(msg: String) {
        mainHandler.post { onStatus?.invoke(msg) }
    }

    private fun postAvailability(info: TtsAvailability) {
        mainHandler.post { onAvailabilityChanged?.invoke(info) }
    }

    companion object {
        /**
         * Detects Urdu/Arabic Unicode script characters for automatic bilingual reading.
         */
        fun containsSignificantUrduOrArabic(text: String): Boolean {
            var arabicCount = 0
            var latinCount = 0
            for (ch in text) {
                when {
                    ch in '\u0600'..'\u06FF' ||
                        ch in '\u0750'..'\u077F' ||
                        ch in '\u08A0'..'\u08FF' ||
                        ch in '\uFB50'..'\uFDFF' ||
                        ch in '\uFE70'..'\uFEFF' -> arabicCount++
                    ch in 'A'..'Z' || ch in 'a'..'z' -> latinCount++
                }
            }
            return arabicCount > 0 && arabicCount >= latinCount / 3
        }
    }
}
