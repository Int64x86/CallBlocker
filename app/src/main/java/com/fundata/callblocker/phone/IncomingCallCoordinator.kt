package com.fundata.callblocker.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import com.fundata.callblocker.data.DbHelper
import com.fundata.callblocker.data.DiagnosticsStore
import com.fundata.callblocker.data.RuleMatcher

object IncomingCallCoordinator {
    private const val TEXT_SETTLE_MS = 250L
    private const val ALERT_FALLBACK_MS = 1_200L

    private val handler = Handler(Looper.getMainLooper())
    private var sessionId = 0L
    private var active = false
    private var blocked = false
    private var alertStarted = false
    private var callWaiting = false
    private var subscriptionId = android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID
    private var settleAlert: Runnable? = null
    private var fallbackAlert: Runnable? = null

    @Synchronized
    fun begin(
        context: Context,
        phoneNumber: String,
        isCallWaiting: Boolean,
        incomingSubscriptionId: Int
    ) {
        cancelTimers()
        CallAlertController.stop()

        sessionId++
        active = true
        blocked = false
        alertStarted = false
        callWaiting = isCallWaiting
        subscriptionId = incomingSubscriptionId
        DiagnosticsStore.beginIncomingCall(context, phoneNumber)
        DiagnosticsStore.saveDecision(
            context,
            if (callWaiting) "Ожидание подписи второго звонка" else "Ожидание подписи"
        )

        val expectedSession = sessionId
        fallbackAlert = Runnable {
            allowIfCurrent(context.applicationContext, expectedSession, "тайм-аут подписи")
        }.also { handler.postDelayed(it, ALERT_FALLBACK_MS) }
    }

    @Synchronized
    fun isActive(): Boolean = active

    fun evaluateTexts(context: Context, texts: Collection<String>, source: String) {
        if (texts.isEmpty()) return

        val normalizedTexts = texts
            .map(RuleMatcher::normalizeText)
            .filter(String::isNotEmpty)
            .toSet()
        val blockedText = DbHelper(context)
            .valuesByType(DbHelper.TYPE_TEXT)
            .firstOrNull { blockedRule ->
                val pattern = RuleMatcher.normalizeText(blockedRule)
                normalizedTexts.any { value -> RuleMatcher.wildcardMatches(pattern, value) }
            }

        if (blockedText != null) {
            rejectCurrentCall(context, "Заблокирован по $source: $blockedText")
            return
        }

        scheduleAllowedAlert(context, source)
    }

    @Synchronized
    fun onCallStateFinished(context: Context) {
        if (!active && !alertStarted) {
            DiagnosticsStore.finishIncomingCall(context)
            return
        }

        active = false
        blocked = false
        alertStarted = false
        cancelTimers()
        CallAlertController.stop()
        DiagnosticsStore.finishIncomingCall(context)
    }

    @Synchronized
    fun rejectBeforeRinging(context: Context, decision: String) {
        active = false
        blocked = true
        alertStarted = false
        cancelTimers()
        CallAlertController.stop()
        DiagnosticsStore.saveDecision(context, decision)
        DiagnosticsStore.finishIncomingCall(context)
    }

    @Synchronized
    private fun scheduleAllowedAlert(context: Context, source: String) {
        if (!active || blocked || alertStarted) return

        settleAlert?.let(handler::removeCallbacks)
        val expectedSession = sessionId
        settleAlert = Runnable {
            allowIfCurrent(context.applicationContext, expectedSession, source)
        }.also { handler.postDelayed(it, TEXT_SETTLE_MS) }
    }

    @Synchronized
    private fun allowIfCurrent(context: Context, expectedSession: Long, source: String) {
        if (!active || blocked || alertStarted || expectedSession != sessionId) return

        alertStarted = true
        cancelTimers()
        DiagnosticsStore.saveDecision(
            context,
            if (callWaiting) "Разрешён второй звонок: $source" else "Разрешён: $source"
        )
        CallAlertController.start(context, callWaiting, subscriptionId)
    }

    @Synchronized
    private fun rejectCurrentCall(context: Context, decision: String) {
        if (!active || blocked) return

        blocked = true
        active = false
        alertStarted = false
        cancelTimers()
        CallAlertController.stop()
        DiagnosticsStore.saveDecision(context, decision)
        endCall(context)
    }

    @Suppress("DEPRECATION")
    private fun endCall(context: Context) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) !=
            PackageManager.PERMISSION_GRANTED
        ) return

        try {
            val ended = (context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager).endCall()
            if (!ended) {
                DiagnosticsStore.saveError(
                    "Coordinator: TelecomManager.endCall",
                    IllegalStateException("TelecomManager.endCall() returned false")
                )
            }
        } catch (t: Throwable) {
            DiagnosticsStore.saveError("Coordinator: TelecomManager.endCall", t)
        }
    }

    private fun cancelTimers() {
        settleAlert?.let(handler::removeCallbacks)
        fallbackAlert?.let(handler::removeCallbacks)
        settleAlert = null
        fallbackAlert = null
    }
}
