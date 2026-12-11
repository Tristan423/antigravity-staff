package com.simcity.agent.gesture

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * Phase 1 manifest placeholder for the gesture accessibility service.
 * Gesture dispatch and global actions will be implemented in Phase 2.
 */
class AgentAccessibilityService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit
}
