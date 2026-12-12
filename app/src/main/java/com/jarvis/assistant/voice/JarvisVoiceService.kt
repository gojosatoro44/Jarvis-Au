package com.jarvis.assistant.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.jarvis.assistant.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.util.Locale

class JarvisVoiceService : Service(), TextToSpeech.OnInitListener, RecognitionListener {

    inner class LocalBinder : Binder() {
        fun getService(): JarvisVoiceService = this@JarvisVoiceService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var tts: TextToSpeech? = null
    private var voskModel: Model? = null
    private var speechService: SpeechService? = null

    val transcriptFlow = MutableStateFlow("")
    val statusFlow = MutableStateFlow("Initializing offline speech...")
    var onCommandRecognized: ((String) -> Unit)? = null

    /** false = every sentence is treated as a command; true = only sentences containing "Jarvis". */
    @Volatile var wakeWordRequired: Boolean = false

    private val voicePrefs by lazy { getSharedPreferences("jarvis_voice", MODE_PRIVATE) }
    private var greeted = false

    private val wakeNames = listOf("hey jarvis", "jarvis", "jarvish", "jarwis", "जार्विस", "जारविस", "जर्विस")
    private val wakeHeardAs = wakeNames + listOf("service", "jarves", "jar vis", "garvis", "चार्विस")

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        tts = TextToSpeech(this, this)
        loadOfflineVoskModel("model-en-in")
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        tts?.setPitch(0.80f)          // deeper, more masculine tone
        tts?.setSpeechRate(0.96f)     // calm, natural pace
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) { speechService?.setPause(true) }
            override fun onDone(utteranceId: String?) { speechService?.setPause(false) }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { speechService?.setPause(false) }
        })
        applyVoice(false)
    }

    private fun voicesFor(hindi: Boolean): List<Voice> {
        val lang = if (hindi) "hi" else "en"
        return try {
            tts?.voices
                ?.filter { it.locale.language == lang && !it.features.contains("notInstalled") }
                ?.sortedBy { it.name }
                ?: emptyList()
        } catch (e: Exception) { emptyList() }
    }

    private fun applyVoice(hindi: Boolean) {
        val list = voicesFor(hindi)
        val idx = voicePrefs.getInt(if (hindi) "voice_hi" else "voice_en", -1)
        if (idx in list.indices) {
            tts?.voice = list[idx]
        } else {
            tts?.language = if (hindi) Locale("hi", "IN") else Locale("en", "IN")
        }
    }

    /** Switches to the next installed voice and says a sample line with it. */
    fun cycleVoice(hindi: Boolean): String {
        val list = voicesFor(hindi)
        if (list.isEmpty()) return "No other voices installed"
        val key = if (hindi) "voice_hi" else "voice_en"
        val next = (voicePrefs.getInt(key, -1) + 1) % list.size
        voicePrefs.edit().putInt(key, next).apply()
        tts?.voice = list[next]
        tts?.speak(
            if (hindi) "नमस्ते सर, यह मेरी आवाज़ है।" else "Hello sir, this is my voice. Shall I keep it?",
            TextToSpeech.QUEUE_FLUSH, null, "jarvis_sample"
        )
        return "Voice ${next + 1} of ${list.size}"
    }

    fun speak(text: String, useHindi: Boolean = false) {
        val hindi = useHindi || text.any { it in '\u0900'..'\u097F' }
        applyVoice(hindi)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis_utt_${System.currentTimeMillis()}")
    }

    fun switchLanguageModel(useHindi: Boolean) {
        speechService?.stop()
        speechService?.shutdown()
        voskModel?.close()
        loadOfflineVoskModel(if (useHindi) "model-hi" else "model-en-in")
    }

    private fun loadOfflineVoskModel(assetFolderName: String) {
        StorageService.unpack(
            this,
            assetFolderName,
            assetFolderName,
            { model ->
                voskModel = model
                startListening()
                statusFlow.value = "Listening offline ($assetFolderName)"
                if (!greeted) {
                    greeted = true
                    speak("Jarvis online, sir. How may I help you?")
                }
            },
            { error ->
                statusFlow.value = "Add Vosk model in assets/$assetFolderName: ${error.message}"
            }
        )
    }

    private fun startListening() {
        val model = voskModel ?: return
        val recognizer = Recognizer(model, 16000.0f)
        speechService = SpeechService(recognizer, 16000.0f).apply {
            startListening(this@JarvisVoiceService)
        }
    }

    override fun onPartialResult(hypothesis: String?) {
        val partial = extractVoskText(hypothesis)
        if (partial.isNotEmpty()) transcriptFlow.value = partial
    }

    override fun onResult(hypothesis: String?) {
        val text = extractVoskText(hypothesis)
        if (text.isBlank()) return
        transcriptFlow.value = text

        val lower = text.lowercase().trim()
        if (wakeWordRequired && wakeHeardAs.none { lower.contains(it) }) return

        var cleaned = " $lower "
        for (name in wakeNames.sortedByDescending { it.length }) cleaned = cleaned.replace(name, " ")
        cleaned = cleaned.trim().replace(Regex("\\s+"), " ")

        if (cleaned.isNotEmpty()) {
            serviceScope.launch { onCommandRecognized?.invoke(cleaned) }
        } else {
            speak("Yes sir, I am listening.")
        }
    }

    override fun onFinalResult(hypothesis: String?) {}
    override fun onError(exception: Exception?) {
        statusFlow.value = "Speech error: ${exception?.message}"
    }
    override fun onTimeout() {}

    private fun extractVoskText(jsonStr: String?): String {
        if (jsonStr.isNullOrBlank()) return ""
        return runCatching {
            val obj = JSONObject(jsonStr)
            obj.optString("text", obj.optString("partial", "")).trim()
        }.getOrDefault("")
    }

    private fun startForegroundNotification() {
        val channelId = "jarvis_voice_channel"
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(channelId, "JARVIS Voice Core", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("JARVIS Active")
            .setContentText("Offline wake-word listening ready")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        startForeground(101, notification)
    }

    override fun onDestroy() {
        speechService?.stop()
        speechService?.shutdown()
        voskModel?.close()
        tts?.shutdown()
        super.onDestroy()
    }
}
