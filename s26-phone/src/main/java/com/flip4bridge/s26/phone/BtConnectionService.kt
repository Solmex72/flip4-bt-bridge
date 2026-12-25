package com.flip4bridge.s26.phone

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import org.json.JSONObject

/**
 * Self-managed Telecom ConnectionService so calls on Samsung S26+ properly acquire
 * Android call audio focus, Bluetooth headset routing, native ring/call-log, and system
 * integration without root. The actual cellular call lives on the Flip 4; this connection
 * is a local proxy bridged to CallAudioSessionService (which owns the BT link + audio).
 */
class BtConnectionService : ConnectionService() {
    companion object {
        private const val ACCOUNT_ID = "flip4_bt_phone"

        /** A ringing call that is never answered becomes a missed call after this long. */
        private const val RING_TIMEOUT_MS = 40_000L

        /** The single live bridged call. Only one call at a time, so a volatile ref is enough. */
        @Volatile
        var liveConnection: Connection? = null
        @Volatile
        var liveCallId: String? = null

        private val timeoutHandler = Handler(Looper.getMainLooper())
        @Volatile
        private var timeoutRunnable: Runnable? = null

        private fun cancelRingTimeout() {
            timeoutRunnable?.let { timeoutHandler.removeCallbacks(it) }
            timeoutRunnable = null
        }

        // --- Ringtone ---------------------------------------------------------------------------
        // Self-managed Telecom calls do NOT get the system ringtone on this Samsung build (Telecom's
        // Ringer logs "Ending early -- isSelfManaged=true"): Android expects a self-managed app to
        // play its own, like WhatsApp. So we loop the phone's configured ringtone ourselves while
        // the call is ringing, honouring the ringer mode (silent = nothing, vibrate = buzz only).
        @Volatile
        private var ringtone: Ringtone? = null
        @Volatile
        private var vibrator: Vibrator? = null

        private fun startRinging(context: Context) {
            stopRinging()
            val am = context.getSystemService(AudioManager::class.java) ?: return
            when (am.ringerMode) {
                AudioManager.RINGER_MODE_SILENT -> return
                AudioManager.RINGER_MODE_VIBRATE -> startVibrate(context)
                else -> {
                    startVibrate(context)
                    try {
                        val uri = RingtoneManager.getActualDefaultRingtoneUri(
                            context, RingtoneManager.TYPE_RINGTONE
                        ) ?: Settings.System.DEFAULT_RINGTONE_URI
                        val rt = RingtoneManager.getRingtone(context, uri) ?: return
                        rt.audioAttributes = AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                        rt.isLooping = true           // API 28+; minSdk 29
                        rt.play()
                        ringtone = rt
                    } catch (_: Throwable) {}
                }
            }
        }

        private fun startVibrate(context: Context) {
            try {
                val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    context.getSystemService(VibratorManager::class.java)?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Vibrator::class.java)
                } ?: return
                if (!vib.hasVibrator()) return
                // Classic phone cadence: ~1s buzz, ~1s pause, repeating from index 0.
                val pattern = longArrayOf(0, 1000, 1000)
                vib.vibrate(
                    VibrationEffect.createWaveform(pattern, 0),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .build()
                )
                vibrator = vib
            } catch (_: Throwable) {}
        }

        private fun stopRinging() {
            try { ringtone?.stop() } catch (_: Throwable) {}
            ringtone = null
            try { vibrator?.cancel() } catch (_: Throwable) {}
            vibrator = null
        }

        /** Dismiss the "Incoming call" heads-up/full-screen notification, if it's up. */
        fun cancelIncomingNotification(context: Context) {
            try {
                context.getSystemService(NotificationManager::class.java)
                    ?.cancel(IncomingCallReceiver.NOTIF_ID)
            } catch (_: Throwable) {}
        }

        /**
         * Ring an inbound Flip 4 call as a native self-managed Telecom call straight from the
         * background broadcast receiver — so the S26+ rings immediately (system ringtone + the
         * full-screen incoming UI) instead of staying silent until the user taps a notification.
         * Returns true if Telecom accepted the call. No-ops if a call is already live.
         */
        fun placeIncomingCall(context: Context, callId: String, number: String): Boolean {
            val tm = context.getSystemService(TelecomManager::class.java) ?: return false
            if (liveConnection != null) return true
            ensurePhoneAccountRegistered(context)
            val extras = Bundle().apply {
                putParcelable(
                    TelecomManager.EXTRA_INCOMING_CALL_ADDRESS,
                    Uri.fromParts("tel", number.ifBlank { "Unknown" }, null)
                )
                putString("flip4_callId", callId)
            }
            return try {
                tm.addNewIncomingCall(phoneAccountHandle(context), extras)
                true
            } catch (_: Throwable) {
                false
            }
        }

        fun phoneAccountHandle(context: Context): PhoneAccountHandle {
            return PhoneAccountHandle(
                ComponentName(context, BtConnectionService::class.java),
                ACCOUNT_ID
            )
        }

        fun ensurePhoneAccountRegistered(context: Context) {
            val tm = context.getSystemService(TelecomManager::class.java) ?: return
            val handle = phoneAccountHandle(context)
            val account = PhoneAccount.builder(handle, "Flip4 Cellular")
                .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                .addSupportedUriScheme(PhoneAccount.SCHEME_TEL)
                .build()
            try {
                tm.registerPhoneAccount(account)
            } catch (_: Throwable) {
            }
        }

        /** Flip 4 reports the call went ACTIVE (remote answered, or we answered an incoming). */
        fun onBridgeActive() {
            cancelRingTimeout()
            stopRinging()
            try { liveConnection?.setActive() } catch (_: Throwable) {}
        }

        /** Local in-call UI (or ACTION_HANGUP) ended the call: tear the Telecom connection down too. */
        fun onBridgeLocalHangup() {
            cancelRingTimeout()
            stopRinging()
            val c = liveConnection ?: return
            liveConnection = null
            liveCallId = null
            try {
                c.setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
                c.destroy()
            } catch (_: Throwable) {}
        }

        /** Flip 4 reported the call ended from the far side. */
        fun onBridgeRemoteDisconnected() {
            cancelRingTimeout()
            stopRinging()
            val c = liveConnection ?: return
            liveConnection = null
            liveCallId = null
            try {
                c.setDisconnected(DisconnectCause(DisconnectCause.REMOTE))
                c.destroy()
            } catch (_: Throwable) {}
        }
    }

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest
    ): Connection {
        val conn = Flip4CallConnection(request.address)
        liveConnection = conn
        conn.setDialing()
        return conn
    }

    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest
    ): Connection {
        val conn = Flip4CallConnection(request.address)
        liveCallId = request.extras?.getString("flip4_callId")
        liveConnection = conn
        conn.setRinging()

        // Play the phone's own ringtone (self-managed calls get none from the system here).
        val appCtx = applicationContext
        startRinging(appCtx)

        // Backstop so a call nobody answers can't ring forever: after the timeout, if it's still
        // ringing, end it as a missed call and clear the incoming notification. (Normally the
        // Flip 4's own DISCONNECTED event — carrier voicemail / caller hang-up — gets here first.)
        cancelRingTimeout()
        val r = Runnable {
            val c = liveConnection
            if (c === conn && c.state == Connection.STATE_RINGING) {
                liveConnection = null
                liveCallId = null
                stopRinging()
                try {
                    c.setDisconnected(DisconnectCause(DisconnectCause.MISSED))
                    c.destroy()
                } catch (_: Throwable) {}
                cancelIncomingNotification(appCtx)
            }
        }
        timeoutRunnable = r
        timeoutHandler.postDelayed(r, RING_TIMEOUT_MS)
        return conn
    }

    private inner class Flip4CallConnection(address: Uri?) : Connection() {
        init {
            setAddress(address, TelecomManager.PRESENTATION_ALLOWED)
            setConnectionProperties(PROPERTY_SELF_MANAGED)
            setAudioModeIsVoip(true)
        }

        private fun hangupBridge() {
            // startForegroundService (not startService): these callbacks fire from Telecom while our
            // app may be in the background (answered/ended from the lock screen, a Bluetooth headset
            // or the system call UI), and a background startService throws on Android 8+.
            startForegroundService(
                Intent(this@BtConnectionService, CallAudioSessionService::class.java)
                    .setAction(CallAudioSessionService.ACTION_HANGUP)
            )
        }

        private fun clearLive() {
            cancelRingTimeout()
            stopRinging()
            cancelIncomingNotification(this@BtConnectionService)
            if (liveConnection === this) {
                liveConnection = null
                liveCallId = null
            }
        }

        override fun onShowIncomingCallUi() {
            // Self-managed calls get a one-shot background-activity-start grant during this
            // callback, so we can bring up our own full-screen incoming UI even while the phone is
            // unlocked and in use. (A plain full-screen-intent notification only auto-launches on
            // the lock screen; otherwise Android demotes it to a heads-up banner — which is why
            // the ringing screen looked like "just a notification".)
            val number = address?.schemeSpecificPart.orEmpty()
            val payload = JSONObject()
                .put("callId", liveCallId ?: "")
                .put("number", number)
                .put("state", "RINGING")
                .toString()
            val ui = Intent(this@BtConnectionService, InCallActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("payload", payload)
            }
            try { startActivity(ui) } catch (_: Throwable) {}
        }

        override fun onAnswer() {
            // User accepted from the native incoming UI (e.g. a Bluetooth headset, the lock screen,
            // or Samsung's own call surface) -> tell the Flip 4 to answer and tear down the ringing
            // affordances. startForegroundService (not startService) because this callback fires
            // while our app is in the background, where a plain startService throws on Android 8+.
            cancelRingTimeout()
            stopRinging()
            cancelIncomingNotification(this@BtConnectionService)
            startForegroundService(
                Intent(this@BtConnectionService, CallAudioSessionService::class.java)
                    .setAction(CallAudioSessionService.ACTION_ANSWER)
            )
            setActive()
        }

        override fun onReject() {
            clearLive()
            setDisconnected(DisconnectCause(DisconnectCause.REJECTED))
            destroy()
            hangupBridge()
        }

        override fun onDisconnect() {
            clearLive()
            setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
            destroy()
            hangupBridge()
        }

        override fun onAbort() {
            clearLive()
            setDisconnected(DisconnectCause(DisconnectCause.CANCELED))
            destroy()
            hangupBridge()
        }
    }
}
