package com.fundata.callblocker.notification

import android.app.Notification
import android.app.Person
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.fundata.callblocker.data.AppSettings
import com.fundata.callblocker.data.DefaultDialerResolver
import com.fundata.callblocker.data.DiagnosticsStore
import com.fundata.callblocker.phone.IncomingCallCoordinator

class CallNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        try {
            activeNotifications?.forEach(::handleNotification)
        } catch (t: Throwable) {
            DiagnosticsStore.saveError("Notification: read active notifications", t)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null) handleNotification(sbn)
    }

    private fun handleNotification(sbn: StatusBarNotification) {
        if (!AppSettings.isProtectionEnabled(this) || !IncomingCallCoordinator.isActive()) return
        val notification = sbn.notification ?: return

        val ownerPackage = sbn.packageName.orEmpty()
        val postingPackage = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            sbn.opPkg.orEmpty()
        } else {
            ownerPackage
        }
        if (!isTrustedCallPackage(ownerPackage, postingPackage)) return

        val texts = extractTexts(notification)
        DiagnosticsStore.saveNotificationCapture(
            this,
            ownerPackage,
            postingPackage,
            notification.category.orEmpty(),
            texts
        )
        IncomingCallCoordinator.evaluateTexts(this, texts, "уведомлению")
    }

    private fun isTrustedCallPackage(ownerPackage: String, postingPackage: String): Boolean {
        val defaultDialer = DefaultDialerResolver.packageName(this).orEmpty()
        return sequenceOf(ownerPackage, postingPackage).any { packageName ->
            packageName == defaultDialer ||
                packageName.contains("incallui", ignoreCase = true) ||
                packageName == SYSTEM_UI_PACKAGE
        }
    }

    private fun extractTexts(notification: Notification): Set<String> {
        val result = LinkedHashSet<String>()
        val extras = notification.extras
        listOf(
            Notification.EXTRA_TITLE,
            Notification.EXTRA_TITLE_BIG,
            Notification.EXTRA_TEXT,
            Notification.EXTRA_SUB_TEXT,
            Notification.EXTRA_BIG_TEXT,
            Notification.EXTRA_SUMMARY_TEXT,
            Notification.EXTRA_VERIFICATION_TEXT
        ).forEach { key ->
            extras.getCharSequence(key)?.toString()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?.let(result::add)
        }
        extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotBlank) }
            ?.let(result::addAll)
        notification.tickerText?.toString()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let(result::add)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            (extras.getParcelable(Notification.EXTRA_CALL_PERSON) as? Person)
                ?.name
                ?.toString()
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?.let(result::add)
        }
        return result
    }

    companion object {
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    }
}
