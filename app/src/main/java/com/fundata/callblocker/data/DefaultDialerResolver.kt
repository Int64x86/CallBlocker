package com.fundata.callblocker.data

import android.content.Context
import android.telecom.TelecomManager

object DefaultDialerResolver {
    fun packageName(context: Context): String? = try {
        (context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager)
            .defaultDialerPackage
            ?.takeIf { it.isNotBlank() }
    } catch (t: Throwable) {
        DiagnosticsStore.saveError("Resolve default dialer package", t)
        null
    }
}
