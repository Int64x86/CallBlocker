package com.fundata.callblocker.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telecom.PhoneAccountHandle
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

object SimResolver {
    data class ActiveSim(
        val subscriptionId: Int,
        val slotIndex: Int,
        val displayName: String
    )

    fun activeSims(context: Context): List<ActiveSim> {
        if (!hasPhonePermission(context)) return emptyList()

        val manager = context.getSystemService(SubscriptionManager::class.java)
        return manager.activeSubscriptionInfoList.orEmpty().map { info ->
            ActiveSim(
                subscriptionId = info.subscriptionId,
                slotIndex = info.simSlotIndex,
                displayName = info.displayName?.toString().orEmpty()
            )
        }
    }

    fun subscriptionId(context: Context, handle: PhoneAccountHandle?): Int {
        if (handle == null || !hasPhonePermission(context)) {
            return SubscriptionManager.INVALID_SUBSCRIPTION_ID
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return context.getSystemService(TelephonyManager::class.java)
                .getSubscriptionId(handle)
        }

        val parsedId = handle.id.toIntOrNull()
            ?: return SubscriptionManager.INVALID_SUBSCRIPTION_ID
        return parsedId.takeIf { id -> activeSims(context).any { it.subscriptionId == id } }
            ?: SubscriptionManager.INVALID_SUBSCRIPTION_ID
    }

    private fun hasPhonePermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED
}
