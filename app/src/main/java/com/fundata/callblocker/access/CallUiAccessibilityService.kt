package com.fundata.callblocker.access

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.fundata.callblocker.data.AppSettings
import com.fundata.callblocker.data.DefaultDialerResolver
import com.fundata.callblocker.data.DiagnosticsStore
import com.fundata.callblocker.phone.IncomingCallCoordinator

class CallUiAccessibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null ||
            !AppSettings.isProtectionEnabled(this) ||
            !IncomingCallCoordinator.isActive()
        ) return

        val packageName = event.packageName?.toString().orEmpty()
        if (!isTrustedCallPackage(packageName)) return

        val texts = LinkedHashSet<String>()
        event.text.mapTo(texts) { it.toString().trim() }
        event.contentDescription?.toString()?.trim()?.let(texts::add)

        val notification = event.parcelableData as? Notification
        if (notification?.category == Notification.CATEGORY_CALL) {
            listOf(
                Notification.EXTRA_TITLE,
                Notification.EXTRA_TEXT,
                Notification.EXTRA_SUB_TEXT,
                Notification.EXTRA_BIG_TEXT,
                Notification.EXTRA_VERIFICATION_TEXT
            ).mapNotNullTo(texts) { key ->
                notification.extras.getCharSequence(key)?.toString()?.trim()
            }
        }

        event.source?.let { source ->
            try {
                collectTexts(source, texts)
            } finally {
                source.recycle()
            }
        }
        texts.removeAll { it.isBlank() }
        if (texts.isEmpty()) return

        DiagnosticsStore.saveAccessibilityCapture(this, packageName, texts)
        IncomingCallCoordinator.evaluateTexts(this, texts, "Accessibility")
    }

    override fun onInterrupt() = Unit

    private fun isTrustedCallPackage(packageName: String): Boolean =
        packageName == DefaultDialerResolver.packageName(this) ||
            packageName.contains("incallui", ignoreCase = true) ||
            packageName == SYSTEM_UI_PACKAGE

    private fun collectTexts(node: AccessibilityNodeInfo, out: MutableSet<String>) {
        node.text?.toString()?.trim()?.let(out::add)
        node.contentDescription?.toString()?.trim()?.let(out::add)
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try {
                collectTexts(child, out)
            } finally {
                child.recycle()
            }
        }
    }

    companion object {
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    }
}
