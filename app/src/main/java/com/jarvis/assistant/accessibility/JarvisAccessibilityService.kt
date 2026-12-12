package com.jarvis.assistant.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

class JarvisAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Live window events keep rootInActiveWindow fresh for on-demand inspection
    }

    override fun onInterrupt() {}

    /**
     * Captures a compact JSON map of all visible interactive elements in ANY active app.
     * The AI Planner uses this to decide exactly which button or text box to interact with.
     */
    fun captureScreenTreeJson(maxNodes: Int = 80): JSONObject {
        val root = rootInActiveWindow ?: return JSONObject().put("error", "No active window")
        val nodesArray = JSONArray()
        val packageName = root.packageName?.toString() ?: "unknown"

        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || nodesArray.length() >= maxNodes || depth > 14) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.substringAfterLast("/")?.trim().orEmpty()
            val className = node.className?.toString()?.substringAfterLast(".") ?: ""

            val isInteractive = node.isClickable || node.isEditable || node.isScrollable
            if (isInteractive || text.isNotEmpty() || desc.isNotEmpty()) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (!rect.isEmpty) {
                    val obj = JSONObject().apply {
                        if (text.isNotEmpty()) put("text", text.take(80))
                        if (desc.isNotEmpty()) put("desc", desc.take(80))
                        if (viewId.isNotEmpty()) put("id", viewId)
                        put("type", className)
                        if (node.isClickable) put("clickable", true)
                        if (node.isEditable) put("editable", true)
                        if (node.isScrollable) put("scrollable", true)
                        put("center", "${rect.centerX()},${rect.centerY()}")
                    }
                    nodesArray.put(obj)
                }
            }
            for (i in 0 until node.childCount) {
                traverse(node.getChild(i), depth + 1)
            }
        }

        traverse(root, 0)
        return JSONObject().apply {
            put("activePackage", packageName)
            put("elements", nodesArray)
        }
    }

    /**
     * Finds any visible UI element matching text, contentDescription, or viewId and clicks it.
     * Walks upward to the nearest clickable parent if the text node itself is not clickable.
     */
    fun clickByTextOrDescription(query: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val normalized = query.trim().lowercase()

        fun findMatchingNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            val text = node.text?.toString()?.lowercase().orEmpty()
            val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
            val viewId = node.viewIdResourceName?.lowercase().orEmpty()

            if (text.contains(normalized) || desc.contains(normalized) || viewId.endsWith(normalized)) {
                return node
            }
            for (i in 0 until node.childCount) {
                val found = findMatchingNode(node.getChild(i))
                if (found != null) return found
            }
            return null
        }

        val target = findMatchingNode(root) ?: return false
        var clickableNode: AccessibilityNodeInfo? = target
        while (clickableNode != null && !clickableNode.isClickable) {
            clickableNode = clickableNode.parent
        }

        if (clickableNode != null && clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }

        // Fallback: tap exact screen coordinates using GestureDescription
        val bounds = Rect()
        target.getBoundsInScreen(bounds)
        if (!bounds.isEmpty) {
            return tapAt(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        }
        return false
    }

    /**
     * Types text into an EditText matching an optional hint, or the first visible EditText.
     */
    fun typeIntoField(textToType: String, fieldHint: String = ""): Boolean {
        val root = rootInActiveWindow ?: return false
        val hintLower = fieldHint.trim().lowercase()
        var fallbackEditable: AccessibilityNodeInfo? = null

        fun findEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isEditable) {
                if (fallbackEditable == null) fallbackEditable = node
                val hint = node.hintText?.toString()?.lowercase().orEmpty()
                val text = node.text?.toString()?.lowercase().orEmpty()
                val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
                if (hintLower.isEmpty() || hint.contains(hintLower) || text.contains(hintLower) || desc.contains(hintLower)) {
                    return node
                }
            }
            for (i in 0 until node.childCount) {
                val match = findEditable(node.getChild(i))
                if (match != null) return match
            }
            return null
        }

        val editNode = findEditable(root) ?: fallbackEditable ?: return false
        editNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToType)
        }
        return editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun scrollScreen(forward: Boolean = true): Boolean {
        val root = rootInActiveWindow ?: return false
        fun findScrollable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isScrollable) return node
            for (i in 0 until node.childCount) {
                val found = findScrollable(node.getChild(i))
                if (found != null) return found
            }
            return null
        }
        val scrollable = findScrollable(root) ?: return false
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        return scrollable.performAction(action)
    }

    fun tapAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 80)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    suspend fun waitAndClick(query: String, retries: Int = 5, delayMs: Long = 700): Boolean {
        repeat(retries) {
            if (clickByTextOrDescription(query)) return true
            delay(delayMs)
        }
        return false
    }

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun openRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun openNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    fun openQuickSettings(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
}
