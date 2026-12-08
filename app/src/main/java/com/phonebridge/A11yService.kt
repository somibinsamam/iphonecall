package com.phonebridge

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.view.accessibility.AccessibilityEvent

/**
 * Does nothing by itself. On many phones Android only lets an app record the microphone during a
 * mobile call when the app has an accessibility service turned on. This service reads no screen content.
 */
class A11yService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
}

/** Starts the gateway after the phone restarts. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            GatewayService.ensureRunning(ctx)
        }
    }
}
