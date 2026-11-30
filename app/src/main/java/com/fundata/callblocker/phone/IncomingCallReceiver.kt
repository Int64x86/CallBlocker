package com.fundata.callblocker.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager

class IncomingCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getStringExtra(TelephonyManager.EXTRA_STATE)) {
            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                CallStateTracker.setActive(context, true)
                IncomingCallCoordinator.onCallStateFinished(context)
            }
            TelephonyManager.EXTRA_STATE_IDLE -> {
                CallStateTracker.setActive(context, false)
                IncomingCallCoordinator.onCallStateFinished(context)
            }
        }
    }
}
