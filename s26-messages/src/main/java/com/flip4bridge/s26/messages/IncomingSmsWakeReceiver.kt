package com.flip4bridge.s26.messages

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.flip4bridge.shared.BridgeConstants
import org.json.JSONObject

class IncomingSmsWakeReceiver : BroadcastReceiver() {
    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BridgeConstants.ACTION_INCOMING_SMS) return
        val payload = intent.getStringExtra("payload") ?: return
        val o = try { JSONObject(payload) } catch (_: Throwable) { return }
        val address = o.optString("address")
        val body = o.optString("body")
        val date = o.optLong("date", System.currentTimeMillis())
        val id = o.optLong("id", date)

        val repo = LocalMessageRepository(context)
        repo.appendMessage(SmsEntry(id, address, body, date, 1))

        val nm = context.getSystemService(NotificationManager::class.java)
        val channelId = "flip4_sms_incoming"
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Flip4 Incoming Messages", NotificationManager.IMPORTANCE_HIGH)
        )
        val tapIntent = Intent(context, ChatThreadActivity::class.java).putExtra("address", address)
        val pi = PendingIntent.getActivity(
            context,
            address.hashCode(),
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = Notification.Builder(context, channelId)
            .setContentTitle(repo.resolveName(address))
            .setContentText(body)
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(address.hashCode(), notif)
    }
}
