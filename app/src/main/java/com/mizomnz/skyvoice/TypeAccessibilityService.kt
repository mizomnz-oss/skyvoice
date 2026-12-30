package com.mizomnz.skyvoice

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Lets SkyVoice interact with the active app on screen:
 * - Read visible screen text (skipping password fields)
 * - Type into the focused input field
 * - Click buttons/items by label
 * - Scroll or trigger Back / Home / Recents
 */
class TypeAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: TypeAccessibilityService? = null
    }

    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand screen reading and actions only
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    /** Sets [text] on the currently focused (or first editable) input field. */
    fun setTextOnFocused(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** Collects a compact text summary of the current screen, skipping password fields and SkyVoice itself. */
    fun readScreenSummary(maxChars: Int = 1400): String? {
        val root = rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString().orEmpty()
        if (pkg == packageName) return null

        val lines = LinkedHashSet<String>()
        collectText(root, lines, maxItems = 40)
        if (lines.isEmpty()) return null

        val sb = StringBuilder("App: ").append(pkg).append('\n')
        for (line in lines) {
            if (sb.length + line.length + 1 > maxChars) break
            sb.append(line).append('\n')
        }
        return sb.toString().trim()
    }

    /** Finds a visible element matching [query] and clicks it (or its clickable ancestor). */
    fun clickByText(query: String): Boolean {
        if (query.isBlank()) return false
        val root = rootInActiveWindow ?: return false
        val match = findNodeByText(root, query.trim()) ?: return false
        var current: AccessibilityNodeInfo? = match
        while (current != null) {
            if (current.isClickable) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent
        }
        return match.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    /** Scrolls the first scrollable container on screen. */
    fun scrollScreen(down: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val scrollable = findFirstScrollable(root) ?: return false
        val action = if (down) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        return scrollable.performAction(action)
    }

    /** Performs Back, Home, or Recents global navigation. */
    fun navigate(target: String): Boolean {
        return when (target.lowercase().trim()) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents", "recent" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            else -> false
        }
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstEditable(child)
            if (found != null) return found
        }
        return null
    }

    private fun findFirstScrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstScrollable(child)
            if (found != null) return found
        }
        return null
    }

    private fun findNodeByText(node: AccessibilityNodeInfo, query: String): AccessibilityNodeInfo? {
        if (node.isVisibleToUser) {
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            if (text.contains(query, ignoreCase = true) || desc.contains(query, ignoreCase = true)) {
                return node
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByText(child, query)
            if (found != null) return found
        }
        return null
    }

    private fun collectText(
        node: AccessibilityNodeInfo,
        out: MutableSet<String>,
        maxItems: Int
    ) {
        if (out.size >= maxItems) return
        if (!node.isVisibleToUser || node.isPassword) return

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (text.isNotEmpty() && text.length <= 200) {
            out.add(text)
        } else if (desc.isNotEmpty() && desc.length <= 200) {
            out.add(desc)
        }

        for (i in 0 until node.childCount) {
            if (out.size >= maxItems) break
            val child = node.getChild(i) ?: continue
            collectText(child, out, maxItems)
        }
    }
}
