package com.jarvis.agent

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

class VoiceManager(
    private val context: Context,
    private val onCommandRecognized: (String) -> Unit,
    private val onListeningChanged: (Boolean) -> Unit,
    private val onErrorMessage: (String) -> Unit
) : TextToSpeech.OnInitListener {

    companion object {
        const val TTS_MODEL = "gemini-3.8-flash-lite-tts"
        const val TTS_VOICE = "Charon"
        private const val INTERACTIONS_ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/interactions"
        private const val JSON_MEDIA_TYPE = "application/json; charset=utf-8"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ttsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private var speechRecognizer: SpeechRecognizer? = null
    private var fallbackTts: TextToSpeech? = null
    private var fallbackTtsReady: Boolean = false
    private var isListening: Boolean = false

    private val playerLock = Any()
    private var activeMediaPlayer: MediaPlayer? = null
    private var activeSpeakJob: Job? = null
    private val ttsCacheDir: File by lazy {
        File(context.cacheDir, "jarvis_tts_wav").apply { mkdirs() }
    }

    init {
        fallbackTts = TextToSpeech(context.applicationContext, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val turkishLocale = Locale("tr", "TR")
            val result = fallbackTts?.setLanguage(turkishLocale)
            fallbackTtsReady = result != TextToSpeech.LANG_MISSING_DATA &&
                result != TextToSpeech.LANG_NOT_SUPPORTED
            fallbackTts?.setSpeechRate(1.04f)
            fallbackTts?.setPitch(0.95f)
        }
    }

    fun startListening() {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onErrorMessage("Ses tanıma servisi bulunamadı")
                return@post
            }

            stopSpeaking()
            destroyRecognizer()

            val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListening = true
                    onListeningChanged(true)
                }

                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    isListening = false
                    onListeningChanged(false)
                }

                override fun onError(error: Int) {
                    isListening = false
                    onListeningChanged(false)
                    val message = when (error) {
                        SpeechRecognizer.ERROR_AUDIO -> "Mikrofon hatası"
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mikrofon izni gerekli"
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Ağ hatası"
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Komut algılanamadı"
                        else -> "Ses hatası ($error)"
                    }
                    onErrorMessage(message)
                }

                override fun onResults(results: Bundle?) {
                    isListening = false
                    onListeningChanged(false)
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val command = matches?.firstOrNull()?.trim().orEmpty()
                    if (command.isNotEmpty()) {
                        onCommandRecognized(command)
                    } else {
                        onErrorMessage("Komut algılanamadı")
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "tr-TR")
                putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }

            speechRecognizer = recognizer
            recognizer.startListening(intent)
        }
    }

    fun stopListening() {
        mainHandler.post {
            if (isListening) {
                speechRecognizer?.stopListening()
                isListening = false
                onListeningChanged(false)
            }
        }
    }

    /**
     * Tek kanallı konuşma: Önceki sesi anında iptal eder (seslerin birbirine girmesini engeller),
     * ardından Gemini 3.8 Flash Lite TTS (v1beta Interactions API) ile WAV ses üretip oynatır.
     * Ağ/API erişimi yoksa yerleşik tr-TR TTS yedeğine düşer.
     */
    fun speak(rawText: String) {
        val cleanText = sanitizeSpeechText(rawText)
        if (cleanText.isEmpty()) return

        stopSpeaking()

        val apiKey = GeminiAgentClient.loadApiKey(context)
        if (apiKey.isEmpty()) {
            speakFallback(cleanText)
            return
        }

        activeSpeakJob = ttsScope.launch {
            val cacheFile = getCachedWavFile(cleanText)
            if (cacheFile.exists() && cacheFile.length() > 44L) {
                playWavFile(cacheFile)
                return@launch
            }

            val wavBytes = runCatching {
                synthesizeGeminiFlashLiteTts(apiKey, cleanText)
            }.getOrNull()

            if (wavBytes != null && wavBytes.size > 44) {
                runCatching { cacheFile.writeBytes(wavBytes) }
                playWavFile(cacheFile)
            } else {
                withContext(Dispatchers.Main) {
                    speakFallback(cleanText)
                }
            }
        }
    }

    private fun getCachedWavFile(text: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$TTS_MODEL|$TTS_VOICE|$text".toByteArray(Charsets.UTF_8))
        val hash = digest.take(12).joinToString("") { "%02x".format(it) }
        return File(ttsCacheDir, "tts_$hash.wav")
    }

    private fun synthesizeGeminiFlashLiteTts(apiKey: String, text: String): ByteArray? {
        val payload = JSONObject().apply {
            put("model", TTS_MODEL)
            put(
                "input",
                JSONArray().put(
                    JSONObject().apply {
                        put("type", "text")
                        put("text", text)
                        put(
                            "annotations",
                            JSONArray().put(
                                JSONObject().apply {
                                    put("type", "speech_metadata")
                                    put("style", "Sakin, tok, net ve profesyonel J.A.R.V.I.S. sesi")
                                }
                            )
                        )
                    }
                )
            )
            put("response_format", JSONObject().put("type", "audio"))
            put(
                "generation_config",
                JSONObject().put(
                    "speech_config",
                    JSONArray().put(
                        JSONObject().apply {
                            put("language", "tr-TR")
                            put("voice", TTS_VOICE)
                        }
                    )
                )
            )
            put("store", false)
        }

        val request = Request.Builder()
            .url(INTERACTIONS_ENDPOINT)
            .header("x-goog-api-key", apiKey)
            .header("User-Agent", "aistudio-build")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val rawBody = response.body?.string().orEmpty()
            if (rawBody.isBlank()) return null

            val root = JSONObject(rawBody)
            val base64Audio = extractAudioBase64(root) ?: return null
            return Base64.decode(base64Audio, Base64.DEFAULT)
        }
    }

    private fun extractAudioBase64(root: JSONObject): String? {
        root.optJSONObject("output_audio")?.optString("data")
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        val outputs = root.optJSONArray("outputs")
        if (outputs != null) {
            for (i in outputs.length() - 1 downTo 0) {
                val item = outputs.optJSONObject(i) ?: continue
                if (item.optString("type") == "audio") {
                    item.optString("data").takeIf { it.isNotBlank() }?.let { return it }
                }
            }
        }

        val steps = root.optJSONArray("steps")
        if (steps != null) {
            for (i in steps.length() - 1 downTo 0) {
                val step = steps.optJSONObject(i) ?: continue
                val content = step.optJSONArray("content") ?: continue
                for (j in content.length() - 1 downTo 0) {
                    val block = content.optJSONObject(j) ?: continue
                    if (block.optString("type") == "audio") {
                        block.optString("data").takeIf { it.isNotBlank() }?.let { return it }
                    }
                }
            }
        }
        return null
    }

    private fun playWavFile(wavFile: File) {
        synchronized(playerLock) {
            releaseActivePlayerLocked()
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(wavFile.absolutePath)
                setOnCompletionListener {
                    synchronized(playerLock) {
                        releaseActivePlayerLocked()
                    }
                }
                setOnErrorListener { _, _, _ ->
                    synchronized(playerLock) {
                        releaseActivePlayerLocked()
                    }
                    true
                }
                prepare()
                start()
            }
            activeMediaPlayer = player
        }
    }

    private fun speakFallback(cleanText: String) {
        if (!fallbackTtsReady) return
        mainHandler.post {
            fallbackTts?.speak(
                cleanText,
                TextToSpeech.QUEUE_FLUSH,
                null,
                "jarvis_${System.currentTimeMillis()}"
            )
        }
    }

    fun stopSpeaking() {
        activeSpeakJob?.cancel()
        activeSpeakJob = null
        synchronized(playerLock) {
            releaseActivePlayerLocked()
        }
        mainHandler.post {
            fallbackTts?.stop()
        }
    }

    private fun releaseActivePlayerLocked() {
        runCatching {
            activeMediaPlayer?.stop()
        }
        runCatching {
            activeMediaPlayer?.release()
        }
        activeMediaPlayer = null
    }

    fun release() {
        stopSpeaking()
        ttsScope.cancel()
        mainHandler.post {
            destroyRecognizer()
            fallbackTts?.stop()
            fallbackTts?.shutdown()
            fallbackTts = null
            fallbackTtsReady = false
        }
    }

    private fun destroyRecognizer() {
        speechRecognizer?.cancel()
        speechRecognizer?.destroy()
        speechRecognizer = null
        isListening = false
    }

    private fun sanitizeSpeechText(text: String): String {
        return text
            .replace(Regex("[*_`#~>]"), "")
            .replace(Regex("[\\p{So}\\p{Cn}]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
