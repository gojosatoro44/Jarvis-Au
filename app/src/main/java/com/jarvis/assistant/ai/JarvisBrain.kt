package com.jarvis.assistant.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.jarvis.assistant.BuildConfig
import com.jarvis.assistant.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.actions.PhoneActionExecutor
import com.jarvis.assistant.notifications.JarvisNotificationListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class JarvisActionStep(
    val action: String,
    val target: String,
    val value: String,
    val explanation: String
)

data class JarvisPlanResult(
    val spokenReply: String,
    val isOfflineHandled: Boolean,
    val requiresConfirmation: Boolean,
    val confirmationPrompt: String,
    val steps: List<JarvisActionStep>
)

class JarvisBrain(
    private val context: Context,
    private val executor: PhoneActionExecutor
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(40, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    private fun hasInternet(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    // ---------- Natural-language helpers ----------

    private val fillerPhrases = listOf(
        "hey jarvis", "ok jarvis", "okay jarvis", "hey", "hi", "hello", "ok", "okay", "please", "pls", "plz",
        "jarvis", "jarwis", "jarvish", "can you", "could you", "will you", "for me", "mere liye", "zara", "jara",
        "जार्विस", "जरा", "ज़रा", "कृपया", "मेरे लिए", "प्लीज"
    )
    private val openVerbs = listOf(
        "open", "launch", "start", "run", "kholo", "khol do", "khol", "kholna", "chalu karo", "chalu kar do",
        "chalao", "chala do", "shuru karo", "खोलो", "खोल दो", "खोल", "चालू करो", "चालू कर दो", "चलाओ", "चला दो", "शुरू करो"
    )
    private val trailingWords = listOf(
        "karo", "kar do", "kardo", "do", "app", "application", "ko", "को", "करो", "कर दो", "ऐप", "एप", "the", "my", "mera", "meri"
    )

    private fun removePhrases(text: String, phrases: List<String>): String {
        var padded = " ${text.trim()} "
        for (ph in phrases.sortedByDescending { it.length }) {
            val needle = " $ph "
            while (padded.contains(needle)) padded = padded.replace(needle, " ")
        }
        return padded.trim().replace(Regex("\\s+"), " ")
    }

    private fun hasPhrase(text: String, phrases: List<String>): Boolean {
        val padded = " ${text.trim()} "
        return phrases.any { padded.contains(" $it ") }
    }

    private fun isDevanagari(text: String) = text.any { it in '\u0900'..'\u097F' }

    private fun pick(vararg options: String): String = options.random()

    private fun greetingForNow(hindi: Boolean): String {
        val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return if (hindi) when {
            h < 12 -> "सुप्रभात सर"
            h < 17 -> "नमस्कार सर"
            else -> "शुभ संध्या सर"
        } else when {
            h < 12 -> "Good morning, sir"
            h < 17 -> "Good afternoon, sir"
            else -> "Good evening, sir"
        }
    }

    private fun reply(text: String) = JarvisPlanResult(text, true, false, "", emptyList())

    /** Small talk and quick facts, fully offline. Returns null when the text is not small talk. */
    private fun smallTalk(lower: String, hindi: Boolean): JarvisPlanResult? {
        val words = lower.split(" ").filter { it.isNotBlank() }
        if (words.size > 7) return null

        if (lower.contains("how are you") || lower.contains("kaise ho") || lower.contains("kya haal") ||
            lower.contains("कैसे हो") || lower.contains("क्या हाल")) {
            return reply(if (hindi) "मैं बिल्कुल ठीक हूँ सर। आप बताइए, कैसे हैं?"
            else pick("All systems running perfectly, sir. How are you?", "Fully operational, sir. And you?"))
        }
        if (lower.contains("your name") || lower.contains("who are you") || lower.contains("tum kaun") ||
            lower.contains("aap kaun") || lower.contains("तुम कौन") || lower.contains("आप कौन") || lower.contains("तुम्हारा नाम")) {
            return reply(if (hindi) "मैं जार्विस हूँ सर, आपका निजी असिस्टेंट।" else "I am Jarvis, your personal assistant, sir.")
        }
        if (hasPhrase(lower, listOf("time", "samay", "kitne baje", "टाइम", "समय", "कितने बजे", "टाइम क्या हुआ")) ||
            lower.contains("what time") || lower.contains("time kya")) {
            val t = java.text.SimpleDateFormat("h:mm a", java.util.Locale.ENGLISH).format(java.util.Date())
            return reply(if (hindi) "सर, अभी $t बजे हैं।" else "It is $t, sir.")
        }
        if (lower.contains("date") || lower.contains("today") || lower.contains("aaj") || lower.contains("tarikh") ||
            lower.contains("तारीख") || lower.contains("आज") || lower.contains("which day")) {
            val d = java.text.SimpleDateFormat("EEEE, d MMMM yyyy", java.util.Locale.ENGLISH).format(java.util.Date())
            return reply(if (hindi) "सर, आज $d है।" else "Today is $d, sir.")
        }
        if (lower.contains("battery") || lower.contains("बैटरी") || lower.contains("charge kitna")) {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
            val pct = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            return reply(if (hindi) "सर, बैटरी $pct प्रतिशत है।" else "Battery is at $pct percent, sir.")
        }
        if (lower.contains("thank") || lower.contains("shukriya") || lower.contains("dhanyavad") ||
            lower.contains("शुक्रिया") || lower.contains("धन्यवाद")) {
            return reply(if (hindi) "आपकी सेवा में हमेशा सर।" else pick("Always a pleasure, sir.", "Anytime, sir."))
        }
        if (lower.contains("good morning") || lower.contains("good evening") || lower.contains("good afternoon") ||
            lower.contains("suprabhat") || lower.contains("सुप्रभात")) {
            return reply("${greetingForNow(hindi)}. ${if (hindi) "मैं आपकी क्या मदद करूँ?" else "How may I help you?"}")
        }
        if (lower.contains("good night") || lower.contains("shubh ratri") || lower.contains("शुभ रात्रि")) {
            return reply(if (hindi) "शुभ रात्रि सर। आराम से सोइए।" else "Good night, sir. Rest well.")
        }
        if (lower.contains("joke") || lower.contains("चुटकुला") || lower.contains("jok")) {
            return reply(pick(
                "Why do programmers prefer dark mode, sir? Because light attracts bugs.",
                "I would tell you a UDP joke, sir, but you might not get it.",
                "There are only ten kinds of people, sir. Those who understand binary and those who do not."
            ))
        }
        if (words.size <= 2 && (lower in listOf("hello", "hi", "hey", "namaste", "hello jarvis", "hi jarvis", "hey jarvis", "नमस्ते", "हेलो", "हैलो") )) {
            return reply("${greetingForNow(hindi)}. ${if (hindi) "मैं आपकी क्या मदद करूँ?" else "How may I help you?"}")
        }
        return null
    }

    /**
     * Stage 1: Fast Offline Command Processing (Zero internet, 100% private).
     * Understands natural English + Hindi/Hinglish.
     */
    suspend fun processCommand(rawCommand: String): JarvisPlanResult {
        val cmd = rawCommand.trim()
        val lower = cmd.lowercase()
        val hindi = isDevanagari(cmd)

        // 1. Flashlight ON / OFF (Offline)
        if (lower.contains("flashlight") || lower.contains("torch") || lower.contains("टॉर्च") || lower.contains("फ्लैशलाइट")) {
            val turnOn = !(lower.contains("off") || lower.contains("band") || lower.contains("बंद"))
            executor.setFlashlight(turnOn)
            return reply(if (hindi) (if (turnOn) "टॉर्च चालू कर दी सर।" else "टॉर्च बंद कर दी सर।")
            else (if (turnOn) pick("Torch on, sir.", "Lights on, sir.") else "Torch off, sir."))
        }

        // 2. Navigation (Offline)
        if (lower == "go home" || lower.contains("home screen") || lower.contains("ghar jao") || lower.contains("होम स्क्रीन") || lower.contains("घर जाओ")) {
            JarvisAccessibilityService.instance?.goHome()
            return reply(if (hindi) "होम स्क्रीन पर जा रहा हूँ सर।" else "Going to the home screen, sir.")
        }
        if (lower == "go back" || lower.contains("peeche jao") || lower.contains("पीछे जाओ") || lower == "back") {
            JarvisAccessibilityService.instance?.goBack()
            return reply(if (hindi) "पीछे जा रहा हूँ सर।" else "Going back, sir.")
        }

        // 3. Read Notifications (Offline)
        if (lower.contains("notification") || lower.contains("sandesh") || lower.contains("unread") || lower.contains("नोटिफिकेशन") || lower.contains("सूचना")) {
            val items = JarvisNotificationListener.recentNotifications.take(3)
            val text = if (items.isEmpty()) {
                if (hindi) "सर, कोई नई नोटिफिकेशन नहीं है।" else "You have no new notifications, sir."
            } else {
                items.joinToString(". ") { "${it.appName} from ${it.title}: ${it.message}" }
            }
            return reply(text)
        }

        // 4. Open ANY installed app ("open Spotify", "Instagram kholo", "यूट्यूब खोलो")
        val cleaned = removePhrases(lower, fillerPhrases)
        if (hasPhrase(cleaned, openVerbs)) {
            val appName = removePhrases(removePhrases(cleaned, openVerbs), trailingWords)
            if (appName.isNotBlank() && !appName.contains(" and ") && !appName.contains(" aur ")) {
                val opened = executor.openAnyAppByName(appName)
                return reply(
                    if (opened) {
                        val label = executor.lastOpenedLabel
                        if (hindi) "ठीक है सर, $label खोल रहा हूँ।"
                        else pick("Opening $label, sir.", "Right away, sir. Opening $label.", "On it, sir. $label coming up.")
                    } else {
                        if (hindi) "माफ़ कीजिए सर, मुझे $appName नहीं मिला।" else "Sorry sir, I could not find $appName on this phone."
                    }
                )
            }
        }

        // 5. Small talk and quick facts (Offline)
        smallTalk(lower, hindi)?.let { return it }

        // 6. Call Request -> ALWAYS ask confirmation first (Offline)
        if (lower.startsWith("call ") || lower.contains("phone lagao") || lower.startsWith("कॉल ") || lower.contains("फोन लगाओ")) {
            val contact = lower.removePrefix("call ").replace("phone lagao", "").replace("फोन लगाओ", "").removePrefix("कॉल ").trim()
            return JarvisPlanResult(
                spokenReply = if (hindi) "सर, क्या मैं $contact को कॉल करूँ?" else "Shall I call $contact, sir?",
                isOfflineHandled = true,
                requiresConfirmation = true,
                confirmationPrompt = "Confirm phone call to $contact",
                steps = listOf(JarvisActionStep("CALL", contact, "", "Dial $contact"))
            )
        }

        // 7. Just an app name ("YouTube", "Instagram") -> open it (strict match only)
        if (cleaned.isNotBlank() && cleaned.split(" ").size <= 3) {
            if (executor.openAnyAppByName(cleaned, fuzzy = false)) {
                val label = executor.lastOpenedLabel
                return reply(if (hindi) "ठीक है सर, $label खोल रहा हूँ।" else "Opening $label, sir.")
            }
        }

        // 8. Online Multi-Step AI Planner (Complex / Any-App Automation / Q&A)
        if (!hasInternet() || BuildConfig.GEMINI_API_KEY.isBlank()) {
            return JarvisPlanResult(
                spokenReply = "Sorry sir, I did not understand that. I can open any app, control the torch, read notifications, make calls, tell time and battery. Add an API key for smarter tasks.",
                isOfflineHandled = true,
                requiresConfirmation = false,
                confirmationPrompt = "",
                steps = emptyList()
            )
        }

        return try {
            askCloudPlanner(cmd)
        } catch (e: Throwable) {
            JarvisPlanResult(
                "Sorry sir, I could not reach my online brain right now. I can still open apps and answer basic questions.",
                true, false, "", emptyList()
            )
        }
    }

    private suspend fun askCloudPlanner(command: String): JarvisPlanResult = withContext(Dispatchers.IO) {
        val screenContext = JarvisAccessibilityService.instance?.captureScreenTreeJson() ?: JSONObject()
        val appNames = executor.listInstalledApps().map { it.label }.take(50)
        val memories = executor.getAllMemories()

        val prompt = """
            You are JARVIS, an intelligent personal Android assistant fluent in English, Hindi, and Hinglish.
            Installed apps on user phone: $appNames
            Remembered preferences: $memories
            Current active screen UI tree: $screenContext
            User command: "$command"

            Respond ONLY with valid JSON:
            {
              "spokenReply": "Short natural response in user language",
              "requiresConfirmation": true/false (MUST be true for CALL, SEND_SMS, WHATSAPP),
              "confirmationPrompt": "Question if confirmation needed",
              "steps": [
                {"action": "OPEN_APP|CLICK|TYPE|SCROLL|CALL|SEND_SMS|WHATSAPP|SET_ALARM|SETTING|HOME|BACK|REMEMBER|REMIND", "target": "...", "value": "...", "explanation": "..."}
              ]
            }
        """.trimIndent()

        val requestJson = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            ))
            put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
        }

        // Try newest models first; fall back if a model is retired (404), over quota (429) or busy (503).
        val models = listOf("gemini-3.8-flash", "gemini-3.5-flash", "gemini-3.5-flash-lite", "gemini-2.5-flash")
        var lastError = "unknown error"
        var raw: String? = null
        for (model in models) {
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                .header("x-goog-api-key", BuildConfig.GEMINI_API_KEY)
                .post(requestJson.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val result = httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    body
                } else {
                    lastError = runCatching { JSONObject(body).getJSONObject("error").getString("message") }
                        .getOrDefault("HTTP ${resp.code}")
                    if (resp.code == 401 || resp.code == 403 || (resp.code == 400 && lastError.contains("API key", true))) {
                        // Key problem: other models will not help.
                        return@withContext JarvisPlanResult(
                            "Sorry sir, my online brain refused the request. ${lastError.take(90)}",
                            true, false, "", emptyList()
                        )
                    }
                    null
                }
            }
            if (result != null) { raw = result; break }
        }
        if (raw == null) {
            return@withContext JarvisPlanResult(
                "Sorry sir, my online brain refused the request. ${lastError.take(90)}",
                true, false, "", emptyList()
            )
        }
        run {
            val text = JSONObject(raw!!)
                .getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")

            val planJson = JSONObject(text)
            val stepsArr = planJson.optJSONArray("steps") ?: JSONArray()
            val steps = (0 until stepsArr.length()).map { idx ->
                val o = stepsArr.getJSONObject(idx)
                JarvisActionStep(
                    action = o.optString("action"),
                    target = o.optString("target"),
                    value = o.optString("value"),
                    explanation = o.optString("explanation")
                )
            }
            JarvisPlanResult(
                spokenReply = planJson.optString("spokenReply", "Task planned."),
                isOfflineHandled = false,
                requiresConfirmation = planJson.optBoolean("requiresConfirmation", false),
                confirmationPrompt = planJson.optString("confirmationPrompt", ""),
                steps = steps
            )
        }
    }

    suspend fun executeSteps(steps: List<JarvisActionStep>) {
        val acc = JarvisAccessibilityService.instance
        for (step in steps) {
            when (step.action.uppercase()) {
                "OPEN_APP" -> {
                    executor.openAnyAppByName(step.target)
                    delay(1500)
                }
                "CLICK" -> {
                    acc?.waitAndClick(step.target)
                    delay(900)
                }
                "TYPE" -> {
                    acc?.typeIntoField(step.value, step.target)
                    delay(600)
                }
                "SCROLL" -> {
                    acc?.scrollScreen(forward = step.value.lowercase() != "up")
                    delay(700)
                }
                "CALL" -> executor.placeCall(step.target)
                "SEND_SMS" -> executor.sendSms(step.target, step.value)
                "WHATSAPP" -> executor.sendWhatsAppMessage(step.target, step.value)
                "SET_ALARM" -> {
                    val parts = step.value.split(":")
                    val h = parts.getOrNull(0)?.toIntOrNull() ?: 7
                    val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
                    executor.setAlarm(h, m, step.target.ifBlank { "JARVIS Alarm" })
                }
                "SETTING" -> executor.openSystemSetting(step.target)
                "HOME" -> acc?.goHome()
                "BACK" -> acc?.goBack()
                "REMEMBER" -> executor.savePreference(step.target, step.value)
                "REMIND" -> executor.addReminder(step.target, step.value)
            }
        }
    }
}
