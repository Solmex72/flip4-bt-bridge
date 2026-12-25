package com.flip4bridge.flip4.host

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Bridges SMS, Contacts, and Call Logs on the rooted TCL Flip 4.
 */
@SuppressLint("MissingPermission")
class SmsAndContactsBridge(
    private val context: Context,
    private val onSmsSendResult: (requestId: String, ok: Boolean, error: String) -> Unit,
    private val onNewSmsObserved: (JSONObject) -> Unit
) {
    companion object {
        private const val TAG = "SmsContactsBridge"
        private const val ACTION_SMS_SENT = "com.flip4bridge.flip4.SMS_SENT"
    }

    private var lastObservedSmsId: Long = -1L

    private val smsSentReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val reqId = intent?.getStringExtra("requestId") ?: return
            val ok = resultCode == Activity.RESULT_OK
            val err = if (ok) "" else "SmsManager resultCode=$resultCode"
            onSmsSendResult(reqId, ok, err)
        }
    }

    private val smsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            checkLatestSms()
        }
    }

    fun start() {
        val filter = IntentFilter(ACTION_SMS_SENT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(smsSentReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(smsSentReceiver, filter)
        }
        lastObservedSmsId = queryHighestSmsId()
        try {
            context.contentResolver.registerContentObserver(
                Telephony.Sms.CONTENT_URI, true, smsObserver
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed registering SMS observer", t)
        }
    }

    fun stop() {
        try { context.unregisterReceiver(smsSentReceiver) } catch (_: Throwable) {}
        try { context.contentResolver.unregisterContentObserver(smsObserver) } catch (_: Throwable) {}
    }

    fun sendSms(requestId: String, address: String, body: String) {
        try {
            val smsManager = context.getSystemService(SmsManager::class.java)
            val sentIntent = Intent(ACTION_SMS_SENT).apply {
                setPackage(context.packageName)
                putExtra("requestId", requestId)
            }
            val pi = PendingIntent.getBroadcast(
                context,
                requestId.hashCode(),
                sentIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            val parts = smsManager.divideMessage(body)
            if (parts.size <= 1) {
                smsManager.sendTextMessage(address, null, body, pi, null)
            } else {
                val sentIntents = ArrayList<PendingIntent>(parts.size).apply {
                    repeat(parts.size) { add(pi) }
                }
                smsManager.sendMultipartTextMessage(address, null, parts, sentIntents, null)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "sendSms failed", t)
            onSmsSendResult(requestId, false, t.message ?: "sendSms exception")
        }
    }

    fun readRecentSmsJson(limit: Int): String {
        val arr = JSONArray()
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.THREAD_ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ
        )
        try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                null,
                null,
                "${Telephony.Sms.DATE} DESC"
            )?.use { c ->
                var count = 0
                while (c.moveToNext() && count < limit) {
                    val obj = JSONObject().apply {
                        put("id", c.getLong(0))
                        put("threadId", c.getLong(1))
                        put("address", c.getString(2) ?: "")
                        put("body", c.getString(3) ?: "")
                        put("date", c.getLong(4))
                        put("type", c.getInt(5)) // 1=inbox, 2=sent
                        put("read", c.getInt(6) == 1)
                    }
                    arr.put(obj)
                    count++
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "readRecentSmsJson failed", t)
        }
        return JSONObject().put("messages", arr).toString()
    }

    fun readContactsJson(): String {
        val arr = JSONArray()
        val seen = HashSet<String>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: ""
                    val num = c.getString(1) ?: ""
                    val key = "$name|$num"
                    if (num.isNotBlank() && seen.add(key)) {
                        arr.put(JSONObject().put("name", name).put("number", num))
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "readContactsJson failed", t)
        }
        return JSONObject().put("contacts", arr).toString()
    }

    fun readCallLogJson(limit: Int): String {
        val arr = JSONArray()
        val projection = arrayOf(
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION
        )
        try {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { c ->
                var count = 0
                while (c.moveToNext() && count < limit) {
                    arr.put(
                        JSONObject()
                            .put("number", c.getString(0) ?: "")
                            .put("name", c.getString(1) ?: "")
                            .put("type", c.getInt(2))
                            .put("date", c.getLong(3))
                            .put("duration", c.getLong(4))
                    )
                    count++
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "readCallLogJson failed", t)
        }
        return JSONObject().put("calls", arr).toString()
    }

    private fun queryHighestSmsId(): Long {
        return try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms._ID),
                null,
                null,
                "${Telephony.Sms._ID} DESC"
            )?.use { c ->
                if (c.moveToFirst()) c.getLong(0) else -1L
            } ?: -1L
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun checkLatestSms() {
        try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.THREAD_ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE,
                    Telephony.Sms.TYPE
                ),
                "${Telephony.Sms._ID} > ?",
                arrayOf(lastObservedSmsId.toString()),
                "${Telephony.Sms._ID} ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    lastObservedSmsId = maxOf(lastObservedSmsId, id)
                    val type = c.getInt(5)
                    if (type == Telephony.Sms.MESSAGE_TYPE_INBOX) {
                        val msg = JSONObject().apply {
                            put("id", id)
                            put("threadId", c.getLong(1))
                            put("address", c.getString(2) ?: "")
                            put("body", c.getString(3) ?: "")
                            put("date", c.getLong(4))
                            put("type", type)
                        }
                        onNewSmsObserved(msg)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "checkLatestSms failed", t)
        }
    }
}
