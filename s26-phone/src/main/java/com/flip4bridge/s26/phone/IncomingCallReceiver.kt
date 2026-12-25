package com.flip4bridge.s26.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.flip4bridge.shared.BridgeConstants
import com.flip4bridge.shared.contacts.AndroidContacts
import org.json.JSONObject

/**
 * Receives the Flip 4 "incoming call" broadcast from the bridge while this app is in the
 * background.
 *
 * Android 12+ forbids starting a foreground service from a background broadcast
 * (ForegroundServiceStartNotAllowedException) — which is exactly what used to crash the Phone
 * app on every inbound call. So instead of launching CallAudioSessionService here, we:
 *   1. ring immediately as a native self-managed Telecom call (TelecomManager.addNewIncomingCall
 *      is allowed from the background and makes Samsung play the real system ringtone), and
 *   2. post a CallStyle notification with Answer/Decline buttons and a full-screen intent. The
 *      buttons let the user accept/reject straight from the heads-up (the full-screen call screen
 *      only auto-launches on the lock screen; while the phone is unlocked Android shows a heads-up,
 *      so the WhatsApp-style Answer/Decline buttons are what the user acts on there).
 */
class IncomingCallReceiver : BroadcastReceiver() {
    companion object {
        // v2: a silent channel. We play the phone's ringtone ourselves from BtConnectionService, so
        // the notification must NOT also chime. Channels are immutable once created, hence the bump.
        private const val CHANNEL_ID = "flip4_incoming_call_v2"
        const val NOTIF_ID = 2601
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BridgeConstants.ACTION_INCOMING_CALL) return
        val payload = intent.getStringExtra("payload") ?: return

        // Defensive: only an actual inbound RINGING event should raise the incoming UI. The link
        // service already filters to RINGING, but never let an ACTIVE/DISCONNECTED event (e.g. an
        // outbound call) drive the Answer/Decline screen.
        val obj = try { JSONObject(payload) } catch (_: Throwable) { JSONObject() }
        if (obj.optString("state") != "RINGING") return

        // Seed shared call state so InCallActivity renders the ringing screen immediately.
        // Without this the activity would observe IDLE on launch and finish itself.
        val callId = obj.optString("callId", CallAudioSessionService.currentCallId)
        CallAudioSessionService.currentCallId = callId
        val number = obj.optString("number").takeIf { it.isNotBlank() }
        number?.let { CallAudioSessionService.currentNumber = it }
        CallAudioSessionService.currentState = "RINGING"

        // Ring now, natively, without waiting for a tap.
        BtConnectionService.placeIncomingCall(
            context, callId, CallAudioSessionService.currentNumber
        )

        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Flip4 Incoming Calls", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)   // no chime — we loop the ringtone ourselves
                enableVibration(false) // no buzz from the notification — we vibrate ourselves
            }
        )

        val who = CallAudioSessionService.currentNumber.let { n ->
            if (n.isBlank()) "Unknown" else AndroidContacts.displayName(context, n)
        }

        // Tapping the notification body (or the lock-screen full-screen intent) opens the call UI.
        val openUi = Intent(context, InCallActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("payload", payload)
        }
        val openPi = PendingIntent.getActivity(
            context, 1, openUi,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Answer: open the call screen AND tell it to answer. An activity PendingIntent always
        // launches (unlike a background startService), so this is reliable from the heads-up.
        val answerUi = Intent(context, InCallActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("payload", payload)
            putExtra("notif_action", "answer")
        }
        val answerPi = PendingIntent.getActivity(
            context, 2, answerUi,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Decline: start the call service to hang up (disconnects the Telecom call so the ring
        // stops, cancels this notification, and tells the Flip 4 to drop the call). A notification
        // action is allowed to start a foreground service, so this works from the background.
        val declinePi = PendingIntent.getForegroundService(
            context, 3,
            Intent(context, CallAudioSessionService::class.java)
                .setAction(CallAudioSessionService.ACTION_HANGUP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val caller = Person.Builder().setName(who).setImportant(true).build()
        val notif = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentIntent(openPi)
            .setFullScreenIntent(openPi, true)
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setStyle(Notification.CallStyle.forIncomingCall(caller, declinePi, answerPi))
            .build()
        nm.notify(NOTIF_ID, notif)
    }
}
