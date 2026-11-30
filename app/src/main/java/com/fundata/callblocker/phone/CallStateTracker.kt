package com.fundata.callblocker.phone

import android.content.Context
import android.os.SystemClock

object CallStateTracker {
    private const val PREF = "call_state"
    private const val KEY_ACTIVE_SINCE = "active_since"

    fun setActive(context: Context, active: Boolean) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .apply {
                if (active) {
                    putLong(KEY_ACTIVE_SINCE, SystemClock.elapsedRealtime())
                } else {
                    remove(KEY_ACTIVE_SINCE)
                }
            }
            .apply()
    }

    fun hasActiveCall(context: Context): Boolean {
        val activeSince = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getLong(KEY_ACTIVE_SINCE, 0L)
        return activeSince in 1..SystemClock.elapsedRealtime()
    }
}
