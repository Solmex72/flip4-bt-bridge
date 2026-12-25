package com.flip4bridge.flip4.host

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

/**
 * Captures incoming SMS immediately via SMS_RECEIVED broadcast so S26+ gets instant alerts.
 */
class IncomingSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (msgs.isEmpty()) return

        val grouped = LinkedHashMap<String, StringBuilder>()
        var timestamp = System.currentTimeMillis()
        for (sms in msgs) {
            val addr = sms.originatingAddress ?: continue
            timestamp = sms.timestampMillis
            grouped.getOrPut(addr) { StringBuilder() }.append(sms.messageBody ?: "")
        }
        val service = BridgeHostService.instance ?: return
        grouped.forEach { (addr, body) ->
            service.notifySmsFromReceiver(addr, body.toString(), timestamp)
        }
    }
}
