package com.daftarna.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class WhatsAppAutoSendService : AccessibilityService() {
    override fun onServiceConnected() {
        serviceInfo = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            notificationTimeout = 250
            packageNames = arrayOf("com.whatsapp", "com.whatsapp.w4b")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg != "com.whatsapp" && pkg != "com.whatsapp.w4b") return
        val prefs = getSharedPreferences("whatsapp_auto", MODE_PRIVATE)
        if (!prefs.getBoolean("pending_send", false)) return
        val trialStartedAt = getSharedPreferences("subscription", MODE_PRIVATE).getLong("trial_started_at", 0L)
        val trialActive = trialStartedAt > 0L && System.currentTimeMillis() < trialStartedAt + 7L * 24L * 60L * 60L * 1000L
        val premiumActive = getSharedPreferences("subscription", MODE_PRIVATE).getBoolean("premium_active", false)
        if (!trialActive && !premiumActive) {
            prefs.edit().putBoolean("pending_send", false).apply()
            return
        }
        val marker = prefs.getString("pending_message_marker", "إجمالي دينك الحالي") ?: return
        val root = rootInActiveWindow ?: return
        if (!containsText(root, marker)) return
        val send = findSendButton(root) ?: return
        if (send.isEnabled && send.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            prefs.edit().putBoolean("pending_send", false).apply()
        }
    }

    private fun containsText(node: AccessibilityNodeInfo, marker: String): Boolean {
        if (node.text?.toString()?.contains(marker) == true) return true
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = containsText(child, marker)
            child.recycle()
            if (found) return true
        }
        return false
    }

    private fun findSendButton(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
        val text = node.text?.toString()?.lowercase().orEmpty()
        val isSend = desc == "send" || desc == "إرسال" || desc.contains("send") || desc.contains("إرسال") ||
            text == "send" || text == "إرسال"
        if (isSend && node.isClickable && node.isEnabled) return AccessibilityNodeInfo.obtain(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findSendButton(child)
            child.recycle()
            if (found != null) return found
        }
        return null
    }

    override fun onInterrupt() {}
}
