package com.fundata.callblocker.phone

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import com.fundata.callblocker.data.AppSettings
import com.fundata.callblocker.data.DiagnosticsStore

object CallAlertController {
    private const val CALL_WAITING_TONE_MS = 1_000

    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private var waitingTone: ToneGenerator? = null

    @Synchronized
    fun start(context: Context, callWaiting: Boolean, subscriptionId: Int) {
        if (ringtone != null || vibrator != null || waitingTone != null) return

        val appContext = context.applicationContext
        val audio = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (audio.ringerMode == AudioManager.RINGER_MODE_SILENT) return

        if (callWaiting) {
            startCallWaitingTone()
            return
        }

        val customRingtoneUri = AppSettings.ringtoneUri(appContext, subscriptionId)
        val soundEnabled = audio.ringerMode == AudioManager.RINGER_MODE_NORMAL &&
            audio.getStreamVolume(AudioManager.STREAM_RING) > 0
        val vibrationEnabled = AppSettings.isVibrationEnabled(appContext, subscriptionId) &&
            systemAllowsVibration(audio)

        if (soundEnabled) startRingtone(appContext, customRingtoneUri)
        if (vibrationEnabled) startVibration(appContext)
    }

    @Synchronized
    fun stop() {
        try {
            ringtone?.stop()
        } catch (t: Throwable) {
            DiagnosticsStore.saveError("Alert: stop ringtone", t)
        }
        ringtone = null

        try {
            vibrator?.cancel()
        } catch (t: Throwable) {
            DiagnosticsStore.saveError("Alert: stop vibration", t)
        }
        vibrator = null

        try {
            waitingTone?.stopTone()
            waitingTone?.release()
        } catch (t: Throwable) {
            DiagnosticsStore.saveError("Alert: stop call waiting tone", t)
        }
        waitingTone = null
    }

    private fun startRingtone(
        context: Context,
        customUri: Uri?
    ) {
        val uri = customUri
            ?: RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE)
            ?: return

        try {
            val currentRingtone = RingtoneManager.getRingtone(context, uri) ?: return
            currentRingtone.apply {
                audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                isLooping = true
                play()
            }
            ringtone = currentRingtone
        } catch (t: Throwable) {
            ringtone = null
            DiagnosticsStore.saveError("Alert: start ringtone $uri", t)
        }
    }

    private fun startVibration(context: Context) {
        val currentVibrator = context.getSystemService(Vibrator::class.java) ?: return
        if (!currentVibrator.hasVibrator()) return

        val effect = VibrationEffect.createWaveform(longArrayOf(0L, 1_000L, 1_000L), 0)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                currentVibrator.vibrate(
                    effect,
                    VibrationAttributes.createForUsage(VibrationAttributes.USAGE_RINGTONE)
                )
            } else {
                currentVibrator.vibrate(
                    effect,
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .build()
                )
            }
            vibrator = currentVibrator
        } catch (t: Throwable) {
            DiagnosticsStore.saveError("Alert: start vibration", t)
        }
    }

    private fun startCallWaitingTone() {
        try {
            waitingTone = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 80).apply {
                startTone(ToneGenerator.TONE_SUP_CALL_WAITING, CALL_WAITING_TONE_MS)
            }
        } catch (t: Throwable) {
            waitingTone = null
            DiagnosticsStore.saveError("Alert: start call waiting tone", t)
        }
    }

    @Suppress("DEPRECATION")
    private fun systemAllowsVibration(audio: AudioManager): Boolean =
        audio.ringerMode == AudioManager.RINGER_MODE_VIBRATE ||
            audio.shouldVibrate(AudioManager.VIBRATE_TYPE_RINGER)
}
