package com.manish.dost

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * Lets voice commands do system navigation: "Hey दोस्त, back करो",
 * "Hey दोस्त, home जाओ", "Hey दोस्त, recent apps दिखाओ".
 * Manish must enable it once in Settings > Accessibility > दोस्त Assistant.
 */
class DostAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Navigation only; we do not read screen content.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun showRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    companion object {
        @Volatile var instance: DostAccessibilityService? = null
    }
}
