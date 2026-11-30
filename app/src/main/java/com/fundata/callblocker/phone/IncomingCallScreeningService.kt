package com.fundata.callblocker.phone

import android.telecom.Call
import com.fundata.callblocker.data.AppSettings
import com.fundata.callblocker.data.DbHelper
import com.fundata.callblocker.data.DiagnosticsStore
import com.fundata.callblocker.data.RuleMatcher

class IncomingCallScreeningService : android.telecom.CallScreeningService() {

    override fun onScreenCall(callDetails: Call.Details) {
        if (callDetails.callDirection != Call.Details.DIRECTION_INCOMING) return

        val phoneNumber = callDetails.handle?.schemeSpecificPart.orEmpty()
        DiagnosticsStore.beginIncomingCall(this, phoneNumber)

        if (!AppSettings.isProtectionEnabled(this)) {
            respondToCall(callDetails, CallResponse.Builder().build())
            return
        }

        val normalizedPhone = RuleMatcher.normalizePhone(phoneNumber)
        val blockedPhone = DbHelper(this)
            .valuesByType(DbHelper.TYPE_PHONE)
            .firstOrNull { blocked ->
                val pattern = RuleMatcher.normalizePhonePattern(blocked)
                pattern.isNotEmpty() && RuleMatcher.wildcardMatches(pattern, normalizedPhone)
            }

        if (blockedPhone != null) {
            IncomingCallCoordinator.rejectBeforeRinging(
                this,
                "Заблокирован по телефону: $blockedPhone"
            )
            respondToCall(
                callDetails,
                CallResponse.Builder()
                    .setDisallowCall(true)
                    .setRejectCall(true)
                    .build()
            )
            return
        }

        IncomingCallCoordinator.begin(
            this,
            phoneNumber,
            CallStateTracker.hasActiveCall(this),
            SimResolver.subscriptionId(this, callDetails.accountHandle)
        )
        respondToCall(
            callDetails,
            CallResponse.Builder()
                .setSilenceCall(true)
                .build()
        )
    }
}
