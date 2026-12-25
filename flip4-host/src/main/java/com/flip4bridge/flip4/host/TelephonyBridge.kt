package com.flip4bridge.flip4.host

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.TelecomManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executor

/**
 * Handles cellular voice calls on the Flip 4 and mirrors call state to S26+.
 */
@SuppressLint("MissingPermission")
class TelephonyBridge(
    private val context: Context,
    private val rootClient: RootDaemonClient,
    private val onCallStateChanged: (JSONObject) -> Unit
) {
    companion object {
        private const val TAG = "TelephonyBridge"
    }

    private val telecom = context.getSystemService(TelecomManager::class.java)
    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private val audioManager = context.getSystemService(AudioManager::class.java)

    private var activeCallId: String = ""
    private var lastKnownNumber: String = ""
    private var lastState: Int = TelephonyManager.CALL_STATE_IDLE
    private var callbackRegistered = false

    private val callStateCallback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(state: Int) {
            handleStateTransition(state, lastKnownNumber)
        }
    }

    fun start(executor: Executor) {
        if (!callbackRegistered && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                telephony.registerTelephonyCallback(executor, callStateCallback)
                callbackRegistered = true
            } catch (t: Throwable) {
                Log.w(TAG, "Failed registering TelephonyCallback", t)
            }
        }
    }

    fun stop() {
        if (callbackRegistered && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                telephony.unregisterTelephonyCallback(callStateCallback)
            } catch (ignored: Throwable) {
            }
            callbackRegistered = false
        }
    }

    fun dial(callId: String, number: String) {
        activeCallId = callId.ifBlank { UUID.randomUUID().toString() }
        lastKnownNumber = number
        try {
            val uri = Uri.fromParts("tel", number, null)
            telecom.placeCall(uri, Bundle())
        } catch (t: Throwable) {
            Log.w(TAG, "TelecomManager.placeCall failed, trying root fallback", t)
            rootClient.telecomCall("DIAL", number)
        }
    }

    @Suppress("DEPRECATION")
    fun answer(callId: String) {
        if (callId.isNotBlank()) activeCallId = callId
        try {
            telecom.acceptRingingCall()
        } catch (t: Throwable) {
            Log.w(TAG, "acceptRingingCall failed, trying root fallback", t)
            rootClient.telecomCall("ANSWER")
        }
    }

    @Suppress("DEPRECATION")
    fun hangup(callId: String) {
        try {
            telecom.endCall()
        } catch (t: Throwable) {
            Log.w(TAG, "endCall failed, trying root fallback", t)
            rootClient.telecomCall("HANGUP")
        }
    }

    fun setMuted(muted: Boolean) {
        try {
            audioManager.isMicrophoneMute = muted
        } catch (t: Throwable) {
            Log.w(TAG, "setMicrophoneMute failed", t)
        }
    }

    fun sendDtmf(digit: String) {
        // Basic DTMF fallback via root keyevent if needed
        if (digit.isNotEmpty()) {
            val ch = digit[0]
            val key = when (ch) {
                in '0'..'9' -> "KEYCODE_${ch}"
                '*' -> "KEYCODE_STAR"
                '#' -> "KEYCODE_POUND"
                else -> return
            }
            rootClient.sendCommand("SHELL", mapOf("shell" to "input keyevent $key"))
        }
    }

    private fun handleStateTransition(state: Int, number: String) {
        if (state == lastState && state != TelephonyManager.CALL_STATE_RINGING) return
        lastState = state

        val stateName = when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                if (activeCallId.isBlank()) activeCallId = UUID.randomUUID().toString()
                "RINGING"
            }
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                if (activeCallId.isBlank()) activeCallId = UUID.randomUUID().toString()
                rootClient.muteLocalCall(true)
                rootClient.startAudio()
                "ACTIVE"
            }
            else -> {
                rootClient.stopAudio()
                rootClient.muteLocalCall(false)
                "DISCONNECTED"
            }
        }

        val event = JSONObject().apply {
            put("callId", activeCallId)
            put("state", stateName)
            put("number", number)
            put("timestamp", System.currentTimeMillis())
        }
        onCallStateChanged(event)

        if (state == TelephonyManager.CALL_STATE_IDLE) {
            activeCallId = ""
            lastKnownNumber = ""
        }
    }
}
