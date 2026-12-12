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

    fun openAnyAppByName(requestedName: String): Boolean {
        val query = requestedName.trim().lowercase()
        val apps = listInstalledApps()

        val bestMatch = apps.firstOrNull { it.label.lowercase() == query }
            ?: apps.firstOrNull { it.label.lowercase().contains(query) }
            ?: apps.firstOrNull { query.contains(it.label.lowercase()) }
            ?: return false

        val launchIntent = context.packageManager.getLaunchIntentForPackage(bestMatch.packageName)
            ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            ?: return false

        context.startActivity(launchIntent)
        return true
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
