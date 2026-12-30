package com.mizomnz.skyvoice

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Lets SkyVoice insert text into whatever text field is currently focused
 * in any app (WhatsApp, Messages, browser, ...). The user must enable this
 * service once in Android Settings → Accessibility.
 */
class TypeAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: TypeAccessibilityService? = null
    }

    override fun onServiceConnected() {
        // settings (event types, feedback, timeouts) come from
        // res/xml/accessibility_service_config.xml declared in the manifest
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // nothing to observe; we only act on demand
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    /** Sets [text] on the currently focused input field. Returns true on success. */
    fun setTextOnFocused(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }
}
