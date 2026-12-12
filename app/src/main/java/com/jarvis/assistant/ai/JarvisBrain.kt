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
    private val httpClient = OkHttpClient()

    private fun hasInternet(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * Stage 1: Fast Offline Command Processing (Zero internet, 100% private).
     * Understands natural English + Hindi/Hinglish keywords.
     */
    suspend fun processCommand(rawCommand: String): JarvisPlanResult {
        val cmd = rawCommand.trim()
        val lower = cmd.lowercase()

        // 1. Flashlight ON / OFF (Offline)
        if (lower.contains("flashlight") || lower.contains("torch")) {
            val turnOn = !lower.contains("off") && !lower.contains("band")
            executor.setFlashlight(turnOn)
            val reply = if (turnOn) "Flashlight turned on." else "Flashlight turned off."
            return JarvisPlanResult(reply, true, false, "", emptyList())
        }

        // 2. Navigation (Offline)
        if (lower == "go home" || lower.contains("home screen") || lower.contains("ghar jao")) {
            JarvisAccessibilityService.instance?.goHome()
            return JarvisPlanResult("Returning to the home screen.", true, false, "", emptyList())
        }
        if (lower == "go back" || lower.contains("peeche jao")) {
            JarvisAccessibilityService.instance?.goBack()
            return JarvisPlanResult("Going back.", true, false, "", emptyList())
        }

        // 3. Read Notifications (Offline)
        if (lower.contains("notification") || lower.contains("sandesh") || lower.contains("unread")) {
            val items = JarvisNotificationListener.recentNotifications.take(3)
            val reply = if (items.isEmpty()) {
                "You have no new notifications right now."
            } else {
                items.joinToString(". ") { "${it.appName} from ${it.title}: ${it.message}" }
            }
            return JarvisPlanResult(reply, true, false, "", emptyList())
        }

        // 4. Open ANY installed app offline ("open Spotify", "Instagram kholo")
        val openPrefixes = listOf("open ", "launch ", "start ", "kholo ", "chalu karo ")
        val matchedOpen = openPrefixes.firstOrNull { lower.startsWith(it) }
        if (matchedOpen != null && !lower.contains(" and ") && !lower.contains(" aur ")) {
            val appName = lower.removePrefix(matchedOpen).trim()
            val opened = executor.openAnyAppByName(appName)
            val reply = if (opened) "Opening $appName." else "I could not find $appName installed."
            return JarvisPlanResult(reply, true, false, "", emptyList())
        }

        // 5. Call Request -> ALWAYS ask confirmation first (Offline)
        if (lower.startsWith("call ") || lower.contains("phone lagao")) {
            val contact = lower.removePrefix("call ").replace("phone lagao", "").trim()
            return JarvisPlanResult(
                spokenReply = "Should I place a call to $contact?",
                isOfflineHandled = true,
                requiresConfirmation = true,
                confirmationPrompt = "Confirm phone call to $contact",
                steps = listOf(JarvisActionStep("CALL", contact, "", "Dial $contact"))
            )
        }

        // 6. Online Multi-Step AI Planner (Complex / Any-App Automation / Q&A)
        if (!hasInternet() || BuildConfig.GEMINI_API_KEY.isBlank()) {
            return JarvisPlanResult(
                spokenReply = "Offline mode active. I can open apps, control flashlight, read notifications, or place calls. Connect to internet with an API key for complex multi-step AI tasks.",
                isOfflineHandled = true,
                requiresConfirmation = false,
                confirmationPrompt = "",
                steps = emptyList()
            )
        }

        return askCloudPlanner(cmd)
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

        val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=${BuildConfig.GEMINI_API_KEY}"
        val req = Request.Builder()
            .url(url)
            .post(requestJson.toString().toRequestBody("application/json".toMediaType()))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val text = JSONObject(raw)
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
