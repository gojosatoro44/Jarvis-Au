package com.jarvis.assistant.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.jarvis.assistant.MainActivity
import com.jarvis.assistant.actions.PhoneActionExecutor
import com.jarvis.assistant.ai.JarvisBrain
import com.jarvis.assistant.ai.JarvisPlanResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.util.Locale

/**
 * The always-running JARVIS core. It owns listening (offline Vosk or online Google),
 * the brain, speech output and command execution, so it keeps working in the background.
 */
class JarvisVoiceService : Service(), TextToSpeech.OnInitListener, RecognitionListener {

    inner class LocalBinder : Binder() {
        fun getService(): JarvisVoiceService = this@JarvisVoiceService
    }

    companion object {
        const val ACTION_STOP = "com.jarvis.assistant.STOP"
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var executor: PhoneActionExecutor
    private lateinit var brain: JarvisBrain

    private var tts: TextToSpeech? = null
    private var voskModel: Model? = null
    private var speechService: SpeechService? = null
    private var voskIsHindi = false

    // Online (Google) recognizer state
    private var recognizer: SpeechRecognizer? = null
    private var onlineActive = false
    private var listening = false
    @Volatile private var suspended = false   // true while JARVIS itself is speaking

    // Things the screen watches
    val logsFlow = MutableStateFlow(listOf("JARVIS ready. Turn on Online listening, or type a command."))
    val pendingFlow = MutableStateFlow<JarvisPlanResult?>(null)
    val transcriptFlow = MutableStateFlow("")
    val statusFlow = MutableStateFlow("Starting...")
    val onlineFlow = MutableStateFlow(false)
    val hindiFlow = MutableStateFlow(false)

    /** false = every sentence is a command; true = only sentences containing "Jarvis". */
    @Volatile var wakeWordRequired: Boolean = false

    private val voicePrefs by lazy { getSharedPreferences("jarvis_voice", MODE_PRIVATE) }
    private var greeted = false

    private val wakeNames = listOf("hey jarvis", "jarvis", "jarvish", "jarwis", "जार्विस", "जारविस", "जर्विस")
    private val wakeHeardAs = wakeNames + listOf("service", "jarves", "jar vis", "garvis", "चार्विस")

    private val yesWords = listOf("yes", "yeah", "yep", "sure", "confirm", "do it", "go ahead", "ok", "okay",
        "haan", "han", "ha", "kar do", "karo", "हाँ", "हां", "कर दो", "करो", "ठीक है", "जी")
    private val noWords = listOf("no", "nope", "cancel", "stop", "nahi", "nahin", "mat", "नहीं", "रुको", "मत", "रहने दो")

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate() {
        super.onCreate()
        executor = PhoneActionExecutor(this)
        brain = JarvisBrain(this, executor)
        startForegroundNotification()
        tts = TextToSpeech(this, this)
        loadOfflineVoskModel("model-en-in")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
        }
        // Never auto-restart in the background: Android blocks mic start there and it would crash.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        onlineActive = false
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { recognizer?.destroy() }
        runCatching { speechService?.stop() }
        runCatching { speechService?.shutdown() }
        runCatching { voskModel?.close() }
        runCatching { tts?.shutdown() }
        serviceScope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- text to speech

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        tts?.setPitch(0.80f)          // deeper, more masculine tone
        tts?.setSpeechRate(0.96f)     // calm, natural pace
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) { mainHandler.post { setSuspended(true) } }
            override fun onDone(utteranceId: String?) { mainHandler.post { setSuspended(false) } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { mainHandler.post { setSuspended(false) } }
        })
        applyVoice(false)
    }

    /** Stops the microphone while JARVIS talks so it never hears itself. */
    private fun setSuspended(value: Boolean) {
        suspended = value
        if (value) {
            if (onlineActive) {
                runCatching { recognizer?.cancel() }
                listening = false
            }
            applyPauseState()
        } else {
            applyPauseState()
            if (onlineActive) scheduleRestart(250)
        }
    }

    private fun applyPauseState() {
        runCatching { speechService?.setPause(onlineActive || suspended) }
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
        val hindi = useHindi || text.any { it in 'ऀ'..'ॿ' }
        applyVoice(hindi)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis_utt_${System.currentTimeMillis()}")
    }

    // ---------------------------------------------------------------- commands

    private fun addLog(line: String) {
        logsFlow.value = (listOf(line) + logsFlow.value).take(60)
    }

    fun handleCommand(raw: String) {
        val cmd = raw.trim()
        if (cmd.isEmpty()) return
        serviceScope.launch {
            addLog("You: $cmd")
            val lower = cmd.lowercase()

            // A spoken yes/no answers a pending confirmation (call, SMS...)
            val pending = pendingFlow.value
            if (pending != null) {
                val words = lower.split(" ", ",", ".", "!").filter { it.isNotBlank() }
                val isNo = noWords.any { w -> words.contains(w) || lower == w }
                val isYes = !isNo && yesWords.any { w -> words.contains(w) || lower == w }
                if (isYes) { confirmPending(true); return@launch }
                if (isNo) { confirmPending(false); return@launch }
            }

            val plan = try {
                brain.processCommand(cmd)
            } catch (e: Throwable) {
                JarvisPlanResult("Sorry sir, something went wrong with that command.", true, false, "", emptyList())
            }
            addLog("JARVIS: ${plan.spokenReply}")
            speak(plan.spokenReply, hindiFlow.value)
            if (plan.requiresConfirmation) {
                pendingFlow.value = plan
            } else if (plan.steps.isNotEmpty()) {
                runSteps(plan)
            }
        }
    }

    fun confirmPending(approve: Boolean) {
        val plan = pendingFlow.value ?: return
        pendingFlow.value = null
        if (!approve) {
            addLog("JARVIS: Cancelled.")
            speak("Cancelled, sir.", hindiFlow.value)
            return
        }
        serviceScope.launch {
            speak("Right away, sir.", hindiFlow.value)
            runSteps(plan)
        }
    }

    private suspend fun runSteps(plan: JarvisPlanResult) {
        try {
            brain.executeSteps(plan.steps)
        } catch (e: Throwable) {
            addLog("JARVIS: Could not finish that (${e.javaClass.simpleName}).")
            speak("Sorry sir, I could not finish that.", hindiFlow.value)
        }
    }

    /** Called with every sentence heard (offline or online). Applies the wake-word rule. */
    private fun dispatchHeard(text: String) {
        val lower = text.lowercase().trim()
        if (lower.isBlank()) return
        transcriptFlow.value = text

        if (pendingFlow.value == null && wakeWordRequired && wakeHeardAs.none { lower.contains(it) }) return

        var cleaned = " $lower "
        for (name in wakeNames.sortedByDescending { it.length }) cleaned = cleaned.replace(name, " ")
        cleaned = cleaned.trim().replace(Regex("\\s+"), " ")

        if (cleaned.isNotEmpty()) {
            handleCommand(cleaned)
        } else {
            speak("Yes sir, I am listening.")
        }
    }

    // ---------------------------------------------------------------- language

    fun setHindi(hindi: Boolean) {
        hindiFlow.value = hindi
        mainHandler.post {
            if (onlineActive) {
                runCatching { recognizer?.cancel() }
                listening = false
                scheduleRestart(200)
            } else {
                switchLanguageModel(hindi)
            }
        }
    }

    // ---------------------------------------------------------------- online listening (Google)

    /** One tap: uses the internet and keeps listening in the background until switched off. */
    fun setOnlineMode(enable: Boolean) {
        mainHandler.post {
            if (enable) {
                if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                    statusFlow.value = "Google speech recognition is not available on this phone"
                    addLog("JARVIS: Online listening needs the Google app / Speech Services installed.")
                    return@post
                }
                onlineActive = true
                onlineFlow.value = true
                statusFlow.value = "Online listening (Google) - works in background"
                applyPauseState()
                speak("Online mode on, sir. I am listening.")
                scheduleRestart(600)
            } else {
                onlineActive = false
                onlineFlow.value = false
                mainHandler.removeCallbacks(restartRunnable)
                destroyRecognizer()
                statusFlow.value = "Offline listening"
                if (voskIsHindi != hindiFlow.value) switchLanguageModel(hindiFlow.value) else applyPauseState()
                speak("Online mode off, sir.")
            }
        }
    }

    private val restartRunnable = Runnable { startOnline() }

    private fun scheduleRestart(delayMs: Long) {
        mainHandler.removeCallbacks(restartRunnable)
        if (onlineActive) mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun destroyRecognizer() {
        listening = false
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun startOnline() {
        if (!onlineActive || suspended || listening) return
        try {
            if (recognizer == null) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(this).also {
                    it.setRecognitionListener(onlineListener)
                }
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (hindiFlow.value) "hi-IN" else "en-IN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            }
            listening = true
            recognizer?.startListening(intent)
        } catch (e: Throwable) {
            listening = false
            destroyRecognizer()
            scheduleRestart(2000)
        }
    }

    private val onlineListener = object : android.speech.RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!t.isNullOrBlank()) transcriptFlow.value = t
        }

        override fun onResults(results: Bundle?) {
            listening = false
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!text.isNullOrBlank()) dispatchHeard(text)
            scheduleRestart(300)
        }

        override fun onError(error: Int) {
            listening = false
            if (!onlineActive) return
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> scheduleRestart(150)

                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                SpeechRecognizer.ERROR_SERVER -> {
                    statusFlow.value = "No internet - retrying..."
                    destroyRecognizer()
                    scheduleRestart(3000)
                }

                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    statusFlow.value = "Microphone permission missing"
                    setOnlineMode(false)
                }

                else -> {
                    destroyRecognizer()
                    scheduleRestart(1200)
                }
            }
        }
    }

    // ---------------------------------------------------------------- offline listening (Vosk)

    fun switchLanguageModel(useHindi: Boolean) {
        runCatching { speechService?.stop() }
        runCatching { speechService?.shutdown() }
        speechService = null
        runCatching { voskModel?.close() }
        voskModel = null
        loadOfflineVoskModel(if (useHindi) "model-hi" else "model-en-in")
    }

    private fun loadOfflineVoskModel(assetFolderName: String) {
        StorageService.unpack(
            this,
            assetFolderName,
            assetFolderName,
            { model ->
                voskModel = model
                voskIsHindi = assetFolderName == "model-hi"
                startListening()
                if (!onlineActive) statusFlow.value = "Offline listening ($assetFolderName)"
                if (!greeted) {
                    greeted = true
                    speak("Jarvis online, sir. How may I help you?")
                }
            },
            { error ->
                statusFlow.value = "Offline speech model missing: ${error.message}"
            }
        )
    }

    private fun startListening() {
        val model = voskModel ?: return
        try {
            val recognizer = Recognizer(model, 16000.0f)
            speechService = SpeechService(recognizer, 16000.0f).apply {
                startListening(this@JarvisVoiceService)
            }
            applyPauseState()
        } catch (e: Throwable) {
            statusFlow.value = "Offline speech error: ${e.message}"
        }
    }

    override fun onPartialResult(hypothesis: String?) {
        val partial = extractVoskText(hypothesis)
        if (partial.isNotEmpty()) transcriptFlow.value = partial
    }

    override fun onResult(hypothesis: String?) {
        val text = extractVoskText(hypothesis)
        if (text.isBlank()) return
        dispatchHeard(text)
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

    // ---------------------------------------------------------------- notification

    private fun startForegroundNotification() {
        val channelId = "jarvis_voice_channel"
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(channelId, "JARVIS Voice Core", NotificationManager.IMPORTANCE_LOW)
        )
        val openIntent = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, JarvisVoiceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "Stop JARVIS", stopIntent
        ).build()

        val notification = Notification.Builder(this, channelId)
            .setContentTitle("JARVIS is active")
            .setContentText("Listening for your commands")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .addAction(stopAction)
            .setOngoing(true)
            .build()
        startForeground(101, notification)
    }
}
