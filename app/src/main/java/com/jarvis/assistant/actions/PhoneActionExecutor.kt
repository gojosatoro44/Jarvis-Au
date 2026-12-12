package com.jarvis.assistant.actions

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import com.jarvis.assistant.accessibility.JarvisAccessibilityService
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

data class InstalledApp(val label: String, val packageName: String)

class PhoneActionExecutor(private val context: Context) {

    private val prefs = context.getSharedPreferences("jarvis_private_store", Context.MODE_PRIVATE)

    /**
     * Discovers ALL launchable applications installed on the user's Android phone.
     */
    fun listInstalledApps(): List<InstalledApp> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolved = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        return resolved.map {
            InstalledApp(
                label = it.loadLabel(pm).toString(),
                packageName = it.activityInfo.packageName
            )
        }.distinctBy { it.packageName }.sortedBy { it.label }
    }

    /** Label of the app opened by the last successful openAnyAppByName call. */
    var lastOpenedLabel: String = ""

    private fun norm(s: String): String =
        s.lowercase().filter { !it.isWhitespace() && it !in ".,!?-_'\"()" }

    // Common spoken names (English, Hinglish, Hindi script) -> text found in app labels
    private val aliasMap: Map<String, String> = mapOf(
        "yt" to "youtube", "utube" to "youtube", "youtub" to "youtube", "यूट्यूब" to "youtube", "यूटयूब" to "youtube",
        "insta" to "instagram", "इंस्टाग्राम" to "instagram", "इन्स्टाग्राम" to "instagram",
        "whatsap" to "whatsapp", "whatsup" to "whatsapp", "व्हाट्सएप" to "whatsapp", "व्हाट्सऐप" to "whatsapp",
        "वॉट्सएप" to "whatsapp", "वाट्सएप" to "whatsapp", "वाट्सऐप" to "whatsapp",
        "fb" to "facebook", "फेसबुक" to "facebook", "फ़ेसबुक" to "facebook",
        "क्रोम" to "chrome", "गूगल" to "google", "गूगलक्रोम" to "chrome", "browser" to "chrome", "ब्राउज़र" to "chrome",
        "कैमरा" to "camera", "गैलरी" to "gallery", "फोटो" to "photos", "फोटोज" to "photos",
        "सेटिंग" to "settings", "सेटिंग्स" to "settings", "setting" to "settings",
        "कैलकुलेटर" to "calculator", "calc" to "calculator", "घड़ी" to "clock", "अलार्म" to "clock",
        "मैप" to "maps", "मैप्स" to "maps", "map" to "maps", "gmail" to "gmail", "जीमेल" to "gmail",
        "प्लेस्टोर" to "playstore", "playstore" to "play store", "प्ले स्टोर" to "play store",
        "gpay" to "googlepay", "जीपे" to "googlepay", "phonepe" to "phonepe", "फोनपे" to "phonepe", "paytm" to "paytm", "पेटीएम" to "paytm",
        "टेलीग्राम" to "telegram", "स्नैपचैट" to "snapchat", "स्पॉटिफाई" to "spotify", "नेटफ्लिक्स" to "netflix",
        "ट्विटर" to "twitter", "एक्स" to "x", "फोन" to "phone", "डायलर" to "phone", "मैसेज" to "messages", "संदेश" to "messages"
    )

    private fun levenshtein(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val tmp = dp[j]
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return dp[b.length]
    }

    /** Finds the installed app that best matches a spoken or typed name. fuzzy=false is strict. */
    fun resolveApp(requestedName: String, fuzzy: Boolean = true): InstalledApp? {
        var q = norm(requestedName)
        if (q.isEmpty()) return null
        q = norm(aliasMap[q] ?: q)
        val apps = listInstalledApps()

        apps.firstOrNull { norm(it.label) == q }?.let { return it }

        if (q.length >= 3) {
            apps.filter { val l = norm(it.label); l.contains(q) }
                .minByOrNull { it.label.length }?.let { return it }
            apps.filter { val l = norm(it.label); l.length >= 3 && q.contains(l) }
                .maxByOrNull { it.label.length }?.let { return it }
        }

        if (!fuzzy || q.length < 3) return null
        val maxDist = maxOf(1, q.length / 4)
        return apps
            .map { it to levenshtein(q, norm(it.label)) }
            .filter { it.second <= maxDist }
            .minByOrNull { it.second }
            ?.first
    }

    fun openAnyAppByName(requestedName: String, fuzzy: Boolean = true): Boolean {
        val app = resolveApp(requestedName, fuzzy) ?: return false
        val launchIntent = context.packageManager.getLaunchIntentForPackage(app.packageName)
            ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            ?: return false
        return try {
            // The accessibility service context can start apps even when JARVIS is in the background
            val launcher: Context = JarvisAccessibilityService.instance ?: context
            launcher.startActivity(launchIntent)
            lastOpenedLabel = app.label
            true
        } catch (e: Exception) {
            false
        }
    }

    fun resolveContactNumber(nameOrNumber: String): String {
        val cleaned = nameOrNumber.trim()
        if (cleaned.all { it.isDigit() || it == '+' || it == ' ' || it == '-' } && cleaned.any { it.isDigit() }) {
            return cleaned.replace(" ", "")
        }
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return ""
        }
        val cursor = context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            ),
            null,
            null,
            null
        ) ?: return ""

        cursor.use {
            val nameIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (it.moveToNext()) {
                val displayName = it.getString(nameIdx)?.lowercase().orEmpty()
                if (displayName.contains(cleaned.lowercase())) {
                    return it.getString(numIdx).orEmpty().replace(" ", "")
                }
            }
        }
        return ""
    }

    fun placeCall(contactOrNumber: String): Boolean {
        val number = resolveContactNumber(contactOrNumber)
        if (number.isBlank()) return false
        val hasCallPerm = ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED

        val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:$number")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return true
    }

    fun sendSms(contactOrNumber: String, message: String): Boolean {
        val number = resolveContactNumber(contactOrNumber)
        if (number.isBlank()) return false
        val hasSmsPerm = ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED

        return if (hasSmsPerm) {
            val smsManager = context.getSystemService(SmsManager::class.java)
            smsManager.sendTextMessage(number, null, message, null, null)
            true
        } else {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number")).apply {
                putExtra("sms_body", message)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }
    }

    suspend fun sendWhatsAppMessage(contactOrNumber: String, message: String): Boolean {
        val rawNumber = resolveContactNumber(contactOrNumber).filter { it.isDigit() }
        val encodedMsg = URLEncoder.encode(message, "UTF-8")
        val uri = if (rawNumber.isNotEmpty()) {
            Uri.parse("https://api.whatsapp.com/send?phone=$rawNumber&text=$encodedMsg")
        } else {
            Uri.parse("whatsapp://send?text=$encodedMsg")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.whatsapp")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)

        // If AccessibilityService is active, tap WhatsApp's Send button automatically
        delay(1600)
        val acc = JarvisAccessibilityService.instance
        return acc?.waitAndClick("Send", retries = 4, delayMs = 600) ?: true
    }

    fun setAlarm(hour24: Int, minute: Int, label: String): Boolean {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour24)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return true
    }

    fun setFlashlight(turnOn: Boolean): Boolean {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = cameraManager.cameraIdList.firstOrNull() ?: return false
        cameraManager.setTorchMode(cameraId, turnOn)
        return true
    }

    fun openSystemSetting(settingName: String): Boolean {
        val action = when (settingName.lowercase()) {
            "wifi", "wi-fi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "sound", "volume" -> Settings.ACTION_SOUND_SETTINGS
            "display", "brightness" -> Settings.ACTION_DISPLAY_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "location", "gps" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val intent = Intent(action).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        context.startActivity(intent)
        return true
    }

    // --- Private On-Device Memory & Reminders ---

    fun savePreference(key: String, value: String) {
        val current = JSONObject(prefs.getString("memories", "{}") ?: "{}")
        current.put(key, value)
        prefs.edit().putString("memories", current.toString()).apply()
    }

    fun getAllMemories(): Map<String, String> {
        val obj = JSONObject(prefs.getString("memories", "{}") ?: "{}")
        val map = mutableMapOf<String, String>()
        obj.keys().forEach { k -> map[k] = obj.getString(k) }
        return map
    }

    fun addReminder(title: String, timeLabel: String) {
        val arr = JSONArray(prefs.getString("reminders", "[]") ?: "[]")
        arr.put(JSONObject().put("title", title).put("time", timeLabel))
        prefs.edit().putString("reminders", arr.toString()).apply()
    }

    fun getReminders(): List<Pair<String, String>> {
        val arr = JSONArray(prefs.getString("reminders", "[]") ?: "[]")
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            o.getString("title") to o.getString("time")
        }
    }
}
