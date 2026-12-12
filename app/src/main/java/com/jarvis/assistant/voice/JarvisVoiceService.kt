package com.jarvis.assistant.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.speech.tts.TextToSpeech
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

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        tts = TextToSpeech(this, this)
        loadOfflineVoskModel("model-en-in")
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("en", "IN")
            tts?.setSpeechRate(1.04f)
        }
    }

    fun speak(text: String, useHindi: Boolean = false) {
        tts?.language = if (useHindi) Locale("hi", "IN") else Locale("en", "IN")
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

        val lower = text.lowercase()
        if (lower.contains("jarvis") || lower.contains("जार्विस")) {
            val cleaned = lower.replace("hey jarvis", "").replace("jarvis", "").trim()
            if (cleaned.isNotEmpty()) {
                serviceScope.launch { onCommandRecognized?.invoke(cleaned) }
            } else {
                speak("Yes, I am listening.")
            }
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
