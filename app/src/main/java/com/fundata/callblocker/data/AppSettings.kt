package com.fundata.callblocker.data

import android.content.Context
import android.net.Uri

object AppSettings {
    private const val PREF = "settings"
    private const val KEY_ENABLED = "protection_enabled"

    fun isProtectionEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setProtectionEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    fun ringtoneUri(context: Context, subscriptionId: Int): Uri? =
        preferences(context)
            .getString(simKey(subscriptionId, "ringtone"), null)
            ?.let(Uri::parse)

    fun setRingtoneUri(context: Context, subscriptionId: Int, uri: Uri?) {
        preferences(context)
            .edit()
            .putString(simKey(subscriptionId, "ringtone"), uri?.toString())
            .apply()
    }

    fun isVibrationEnabled(context: Context, subscriptionId: Int): Boolean =
        preferences(context).getBoolean(simKey(subscriptionId, "vibration"), true)

    fun setVibrationEnabled(
        context: Context,
        subscriptionId: Int,
        enabled: Boolean
    ) {
        preferences(context)
            .edit()
            .putBoolean(simKey(subscriptionId, "vibration"), enabled)
            .apply()
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun simKey(subscriptionId: Int, setting: String): String =
        "sim_${subscriptionId}_$setting"
}
