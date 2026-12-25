package com.flip4bridge.s26.phone

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.telecom.TelecomManager
import android.util.Log
import com.flip4bridge.shared.BridgeConstants
import com.flip4bridge.shared.ipc.BridgeServiceClient
import com.flip4bridge.shared.ipc.IFlip4Bridge
import com.flip4bridge.shared.ipc.IFlip4BridgeCallback
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service on Samsung S26+ managing full-duplex voice audio streaming
 * (S26+ microphone <-> :s26-link <-> Flip 4 cellular call) and call state notifications.
 */
@SuppressLint("MissingPermission")
class CallAudioSessionService : Service() {
    companion object {
        private const val TAG = "CallAudioSessionSvc"
        private const val CHANNEL_ID = "flip4_phone_call"
        private const val NOTIF_ID = 2602

        const val ACTION_CALL_EVENT = "com.flip4bridge.s26.phone.CALL_EVENT"
        const val ACTION_START_OUTGOING = "com.flip4bridge.s26.phone.START_OUTGOING"
        const val ACTION_ANSWER = "com.flip4bridge.s26.phone.ANSWER"
        const val ACTION_HANGUP = "com.flip4bridge.s26.phone.HANGUP"
        const val ACTION_SET_SPEAKER = "com.flip4bridge.s26.phone.SET_SPEAKER"
        const val ACTION_SET_MUTE = "com.flip4bridge.s26.phone.SET_MUTE"
        const val ACTION_SEND_DTMF = "com.flip4bridge.s26.phone.SEND_DTMF"
        const val ACTION_SET_AUDIO_DEVICE = "com.flip4bridge.s26.phone.SET_AUDIO_DEVICE"
        const val EXTRA_DTMF_DIGIT = "digit"
        const val EXTRA_DEVICE_ID = "device_id"

        @Volatile
        var currentCallId: String = ""
        @Volatile
        var currentNumber: String = ""
        @Volatile
        var currentState: String = "IDLE"
        @Volatile
        var isSpeakerOn: Boolean = false
        @Volatile
        var isMuted: Boolean = false

        // The communication device the user explicitly chose from the in-call audio picker
        // (AudioDeviceInfo.id), or -1 for the default built-in route. Lets the user move the
        // call's audio + mic to a Bluetooth headset (e.g. Meta glasses) mid-call.
        @Volatile
        var selectedCommDeviceId: Int = -1
        // Human-readable label of the route currently applied, for the in-call UI.
        @Volatile
        var activeRouteLabel: String = "Phone"
    }

    private lateinit var bridgeClient: BridgeServiceClient
    // A dial requested before the bridge finished binding; flushed in onServiceBound.
    private var pendingDial: Pair<String, String>? = null
    // An answer tapped before the bridge finished binding; flushed in onServiceBound.
    private var pendingAnswer: Boolean = false
    // A hangup/decline requested before the bridge finished binding; flushed in onServiceBound.
    // When set, onServiceBound sends the hangup frame to the Flip 4 and then stops the service.
    private var pendingHangup: Boolean = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioStreaming = AtomicBoolean(false)

    private var audioTrack: AudioTrack? = null
    private var micThread: Thread? = null
    private var toneGen: ToneGenerator? = null

    // Local ringback while an outgoing call is dialing (the Flip 4 downlink has no in-band
    // ringback on this network, so without this the dialing phase is silent).
    private var ringbackGen: ToneGenerator? = null
    private val ringbackActive = AtomicBoolean(false)
    private var ringbackLoudFrames = 0

    /** Short local click so the user hears each keypad press; the real DTMF is generated
     *  network-side on the Flip 4 after the CALL_DTMF frame. Best-effort — never fatal. */
    private fun playDtmfFeedback(digit: String) {
        val tone = when (digit) {
            "0" -> ToneGenerator.TONE_DTMF_0; "1" -> ToneGenerator.TONE_DTMF_1
            "2" -> ToneGenerator.TONE_DTMF_2; "3" -> ToneGenerator.TONE_DTMF_3
            "4" -> ToneGenerator.TONE_DTMF_4; "5" -> ToneGenerator.TONE_DTMF_5
            "6" -> ToneGenerator.TONE_DTMF_6; "7" -> ToneGenerator.TONE_DTMF_7
            "8" -> ToneGenerator.TONE_DTMF_8; "9" -> ToneGenerator.TONE_DTMF_9
            "*" -> ToneGenerator.TONE_DTMF_S; "#" -> ToneGenerator.TONE_DTMF_P
            else -> return
        }
        try {
            val gen = toneGen ?: ToneGenerator(AudioManager.STREAM_DTMF, 60).also { toneGen = it }
            gen.startTone(tone, 160)
        } catch (_: Throwable) {
        }
    }

    private val callback = object : IFlip4BridgeCallback.Stub() {
        override fun onConnectionStateChanged(connected: Boolean, deviceName: String?, deviceAddress: String?) = Unit
        override fun onStatusUpdated(statusJson: String?) = Unit
        override fun onSmsSync(smsListJson: String?) = Unit
        override fun onSmsIncoming(smsJson: String?) = Unit
        override fun onSmsSendResult(requestId: String?, success: Boolean, errorMessage: String?) = Unit
        override fun onContactsSync(contactsJson: String?) = Unit
        override fun onCallLogSync(callLogJson: String?) = Unit

        override fun onCallStateChanged(callStateJson: String?) {
            if (!callStateJson.isNullOrBlank()) {
                handleCallStateJson(callStateJson)
            }
        }

        override fun onDownlinkPcmAudio(pcmBytes: ByteArray?) {
            if (pcmBytes != null && pcmBytes.isNotEmpty()) {
                // Real connected audio means the far end answered — drop the local ringback.
                if (ringbackActive.get()) maybeEndRingback(pcmBytes)
                if (audioStreaming.get()) audioTrack?.write(pcmBytes, 0, pcmBytes.size)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // Register the self-managed Telecom account before any addNewIncomingCall (synchronous,
        // idempotent). Without it Telecom rejects the incoming call with a SecurityException.
        BtConnectionService.ensurePhoneAccountRegistered(this)
        startForeground(NOTIF_ID, buildNotification("Flip4 Phone Call Service"))

        bridgeClient = BridgeServiceClient(this, callback, object : BridgeServiceClient.Listener {
            override fun onServiceBound(service: IFlip4Bridge) {
                // The bind is async; a dial or answer requested before it completed is sent now.
                pendingDial?.let { (cid, num) ->
                    pendingDial = null
                    try { service.dialCall(cid, num) } catch (_: RemoteException) {}
                }
                if (pendingAnswer) {
                    pendingAnswer = false
                    try { service.answerCall(currentCallId) } catch (_: RemoteException) {}
                }
                if (pendingHangup) {
                    pendingHangup = false
                    try { service.hangupCall(currentCallId) } catch (_: RemoteException) {}
                    stopSelf()
                }
            }
            override fun onServiceDisconnected() = Unit
        })
        bridgeClient.bind()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CALL_EVENT -> {
                intent.getStringExtra("payload")?.let { handleCallStateJson(it) }
            }
            ACTION_START_OUTGOING -> {
                val num = intent.getStringExtra("number").orEmpty()
                val cid = intent.getStringExtra("callId").orEmpty()
                currentCallId = cid
                currentNumber = num
                currentState = "DIALING"
                startRingback()
                val svc = bridgeClient.service
                if (svc != null) {
                    try { svc.dialCall(cid, num) } catch (_: RemoteException) {}
                } else {
                    // Bridge not bound yet — queue; onServiceBound will send it.
                    pendingDial = cid to num
                }
                launchInCallUi()
            }
            ACTION_ANSWER -> {
                // Tell the Flip 4 to pick up. If the bridge isn't bound yet, queue it so the
                // tap is never silently lost (onServiceBound flushes it).
                val svc = bridgeClient.service
                if (svc != null) {
                    try { svc.answerCall(currentCallId) } catch (_: RemoteException) {}
                } else {
                    pendingAnswer = true
                }
                // Stop the native ring and cancel the incoming notification right away. Show a
                // "connecting…" screen but DON'T claim the call is active or start audio yet —
                // that only happens when the Flip 4 reports the call actually went ACTIVE (its
                // handleCallStateJson "ACTIVE" branch). Faking ACTIVE here made the UI look
                // connected while there was no call.
                BtConnectionService.onBridgeActive()
                cancelIncomingNotification()
                currentState = "CONNECTING"
                launchInCallUi()
                notifyUiUpdated()
            }
            ACTION_HANGUP -> {
                pendingDial = null   // cancel a dial that never got sent
                pendingAnswer = false
                // Tear down our side immediately so the ring stops and the UI/notification clear,
                // whether this is an in-call "End" or a Decline on a still-ringing call.
                BtConnectionService.onBridgeLocalHangup()
                cancelIncomingNotification()
                stopRingback()
                stopAudioSession()
                selectedCommDeviceId = -1
                isSpeakerOn = false
                currentState = "DISCONNECTED"
                notifyUiUpdated()
                val svc = bridgeClient.service
                if (svc != null) {
                    try { svc.hangupCall(currentCallId) } catch (_: RemoteException) {}
                    stopSelf()
                } else {
                    // Cold-start Decline: the bridge is still binding, so we can't send the hangup
                    // frame yet. Queue it (onServiceBound flushes + stops) and keep the service
                    // alive briefly; a safety timeout stops us if the bind never completes.
                    pendingHangup = true
                    mainHandler.postDelayed({ if (pendingHangup) { pendingHangup = false; stopSelf() } }, 4000L)
                }
            }
            ACTION_SET_SPEAKER -> {
                isSpeakerOn = intent.getBooleanExtra("enabled", false)
                // Speaker/earpiece override any explicit Bluetooth pick.
                selectedCommDeviceId = -1
                applyCommRoute()
                notifyUiUpdated()
            }
            ACTION_SET_AUDIO_DEVICE -> {
                selectedCommDeviceId = intent.getIntExtra(EXTRA_DEVICE_ID, -1)
                // isSpeakerOn is resolved from the chosen device's type inside applyCommRoute().
                restartAudioRoute()
                notifyUiUpdated()
            }
            ACTION_SET_MUTE -> {
                isMuted = intent.getBooleanExtra("muted", false)
                try {
                    bridgeClient.service?.setCallMuted(isMuted)
                } catch (_: RemoteException) {
                }
                notifyUiUpdated()
            }
            ACTION_SEND_DTMF -> {
                val digit = intent.getStringExtra(EXTRA_DTMF_DIGIT).orEmpty()
                if (digit.isNotEmpty()) {
                    try {
                        bridgeClient.service?.sendDtmf(currentCallId, digit)
                    } catch (_: RemoteException) {
                    }
                    playDtmfFeedback(digit)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        stopRingback()
        stopAudioSession()
        try { toneGen?.release() } catch (_: Throwable) {}
        toneGen = null
        bridgeClient.unbind()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun handleCallStateJson(json: String) {
        val obj = try { JSONObject(json) } catch (_: Throwable) { return }
        currentCallId = obj.optString("callId", currentCallId)
        val num = obj.optString("number", "")
        if (num.isNotBlank()) currentNumber = num
        currentState = obj.optString("state", "IDLE")
        Log.i(TAG, "RB callState=$currentState ringbackActive=${ringbackActive.get()}")

        when (currentState) {
            "RINGING" -> {
                updateNotification("Incoming call: ${currentNumber.ifBlank { "Unknown" }}")
                // The background receiver usually rings natively already; only place the call if
                // nothing is live yet, so we never register the same call with Telecom twice.
                if (BtConnectionService.liveConnection == null) placeNativeIncomingCall()
            }
            "ACTIVE" -> {
                cancelIncomingNotification()
                updateNotification("In call: ${currentNumber.ifBlank { "Cellular" }}")
                BtConnectionService.onBridgeActive()
                startAudioSession()
                launchInCallUi()
            }
            "DISCONNECTED", "IDLE" -> {
                BtConnectionService.onBridgeRemoteDisconnected()
                cancelIncomingNotification()
                stopRingback()
                stopAudioSession()
                selectedCommDeviceId = -1
                isSpeakerOn = false
                notifyUiUpdated()
                stopSelf()
                return
            }
        }
        notifyUiUpdated()
    }

    private fun startAudioSession() {
        if (audioStreaming.getAndSet(true)) return

        val am = getSystemService(AudioManager::class.java)
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        // Claim the communication route explicitly (input AND output). Without this the Samsung
        // self-managed VoIP path leaves the mic on AUDIO_DEVICE_NONE and captures digital silence.
        applyCommRoute()

        val rate = BridgeConstants.AUDIO_SAMPLE_RATE
        val minOut = AudioTrack.getMinBufferSize(
            rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minOut, BridgeConstants.AUDIO_PCM_FRAME_BYTES * 8))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().apply { play() }

        micThread = Thread({
            val minIn = AudioRecord.getMinBufferSize(
                rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            // Raw MIC, not VOICE_COMMUNICATION: on this Samsung self-managed VoIP call the
            // hardware voice pre-processor (AEC) gated the VOICE_COMMUNICATION capture to digital
            // silence (peak=0) regardless of which physical mic was patched in. Raw MIC bypasses
            // it; we add software echo-cancel + noise-suppress below instead.
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minIn, BridgeConstants.AUDIO_PCM_FRAME_BYTES * 8)
            )
            // Pin the built-in bottom mic; Samsung otherwise drifts the voice route to BACK_MIC
            // (far-field, used for noise reference) which is quiet for a phone held to the ear.
            if (selectedCommDeviceId == -1) {
                try {
                    val builtin = getSystemService(AudioManager::class.java)
                        .getDevices(AudioManager.GET_DEVICES_INPUTS)
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                    if (builtin != null) recorder.setPreferredDevice(builtin)
                } catch (_: Throwable) {}
            }
            // NOTE: software AcousticEchoCanceler + NoiseSuppressor were tried here and REMOVED —
            // on this self-managed call they gated the capture hard (choppy bursts then ~0) and
            // dropped the level. Raw MIC with no effects gives the true, continuous signal.
            val frame = ByteArray(BridgeConstants.AUDIO_PCM_FRAME_BYTES)
            var ulFrames = 0L
            try {
                recorder.startRecording()
                Log.i(TAG, "UL mic started state=${recorder.state} recState=${recorder.recordingState} source=MIC")
                while (audioStreaming.get() && !Thread.currentThread().isInterrupted) {
                    val read = recorder.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
                    if (read > 0 && !isMuted) {
                        val slice = if (read == frame.size) frame else frame.copyOf(read)
                        ulFrames++
                        if (ulFrames % 50L == 1L) {
                            var peak = 0
                            var i = 0
                            while (i + 1 < read) {
                                val s = (frame[i].toInt() and 0xFF) or (frame[i + 1].toInt() shl 8)
                                val a = if (s < 0) -s else s
                                if (a > peak) peak = a
                                i += 2
                            }
                            val bound = bridgeClient.service != null
                            Log.i(TAG, "UL mic frame n=$ulFrames read=$read peak=$peak muted=$isMuted bound=$bound")
                        }
                        try {
                            bridgeClient.service?.sendUplinkPcmAudio(slice)
                        } catch (_: RemoteException) {
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Mic capture ended: ${t.message}")
            } finally {
                Log.i(TAG, "UL mic loop exit framesSent=$ulFrames streaming=${audioStreaming.get()}")
                try { recorder.stop() } catch (_: Throwable) {}
                recorder.release()
            }
        }, "S26CallMic").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    /**
     * Local ringback supervisory tone, played from the moment an outgoing call is dialed so the
     * user hears "ringing…" instead of silence. The Flip 4's cellular downlink carries no in-band
     * ringback on this network, so we synthesize it here and cut it off as soon as real connected
     * audio arrives ({@link #maybeEndRingback}), on hang-up, or on disconnect.
     */
    private fun startRingback() {
        if (ringbackActive.getAndSet(true)) return
        Log.i(TAG, "RB start")
        ringbackLoudFrames = 0
        rbDbgFrames = 0
        try {
            val am = getSystemService(AudioManager::class.java)
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            applyCommRoute()
        } catch (_: Throwable) {
        }
        try {
            val gen = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 80)
            ringbackGen = gen
            // TONE_SUP_RINGTONE is the standard repeating ringback cadence; plays until stopped.
            gen.startTone(ToneGenerator.TONE_SUP_RINGTONE)
        } catch (_: Throwable) {
            ringbackActive.set(false)
        }
        // Safety cap: never let the tone run forever if a connected call stays silent.
        mainHandler.postDelayed({ stopRingback() }, 60_000L)
    }

    private fun stopRingback() {
        if (!ringbackActive.getAndSet(false)) return
        Log.i(TAG, "RB stop")
        try { ringbackGen?.stopTone() } catch (_: Throwable) {}
        try { ringbackGen?.release() } catch (_: Throwable) {}
        ringbackGen = null
    }

    private var rbDbgFrames = 0
    /** Stops the ringback once the far end produces real audio (i.e. the call was answered). */
    private fun maybeEndRingback(pcm: ByteArray) {
        var peak = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()      // sign-extended high byte
            val sample = (hi shl 8) or lo
            val a = if (sample < 0) -sample else sample
            if (a > peak) peak = a
            i += 2
        }
        if ((rbDbgFrames++ % 25) == 0) {
            Log.i(TAG, "RB downlink frame: bytes=${pcm.size} peak=$peak loud=$ringbackLoudFrames")
        }
        // Require a short run of audible frames so network comfort-noise can't end it early.
        if (peak > 1500) {
            if (++ringbackLoudFrames >= 8) { Log.i(TAG, "RB stopping on audio peak=$peak"); stopRingback() }
        } else {
            ringbackLoudFrames = 0
        }
    }

    /**
     * Own the communication audio route explicitly via setCommunicationDevice(), which claims
     * BOTH the input (mic) and output route. On Android 12+ Samsung self-managed calls,
     * MODE_IN_COMMUNICATION alone does not auto-select an input device and the deprecated
     * setSpeakerphoneOn only routes output — so the mic captured AUDIO_DEVICE_NONE (silence).
     * Honours a user pick from the in-call audio picker (selectedCommDeviceId), else defaults to
     * the built-in earpiece, or the speaker when the speaker toggle is on.
     */
    private fun applyCommRoute() {
        val am = getSystemService(AudioManager::class.java)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = isSpeakerOn
            activeRouteLabel = if (isSpeakerOn) "Speaker" else "Phone"
            return
        }
        val devices = am.availableCommunicationDevices
        var target: AudioDeviceInfo? = null
        if (selectedCommDeviceId != -1) {
            target = devices.firstOrNull { it.id == selectedCommDeviceId }
            if (target == null) selectedCommDeviceId = -1   // chosen device disconnected
        }
        if (target == null) {
            val wantType = if (isSpeakerOn) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                           else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            target = devices.firstOrNull { it.type == wantType }
                ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                ?: devices.firstOrNull()
        }
        if (target == null) {
            Log.w(TAG, "applyCommRoute: no communication devices available")
            return
        }
        val ok = try { am.setCommunicationDevice(target) } catch (t: Throwable) {
            Log.w(TAG, "setCommunicationDevice failed: ${t.message}"); false
        }
        // Keep the speaker toggle state honest with whatever we actually routed to.
        isSpeakerOn = target.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        activeRouteLabel = routeLabel(target)
        Log.i(TAG, "applyCommRoute -> id=${target.id} type=${target.type} name=${target.productName} ok=$ok")
    }

    private fun routeLabel(d: AudioDeviceInfo): String = when (d.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Phone"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET -> "Headphones"
        else -> d.productName?.toString()?.trim()?.takeUnless { it.isBlank() } ?: "Bluetooth"
    }

    /**
     * Re-seat the whole audio session on a newly chosen route. Recreating the AudioRecord/
     * AudioTrack after setCommunicationDevice guarantees the mic binds to the new input device
     * (important when switching to/from a Bluetooth headset whose SCO link brings up its own mic).
     */
    private fun restartAudioRoute() {
        if (!audioStreaming.get()) { applyCommRoute(); return }
        stopAudioSession()
        startAudioSession()
    }

    private fun stopAudioSession() {
        if (!audioStreaming.getAndSet(false)) return
        micThread?.interrupt()
        micThread = null
        try { audioTrack?.stop() } catch (_: Throwable) {}
        audioTrack?.release()
        audioTrack = null

        val am = getSystemService(AudioManager::class.java)
        am.mode = AudioManager.MODE_NORMAL
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try { am.clearCommunicationDevice() } catch (_: Throwable) {}
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
        }
    }

    /**
     * Hand the incoming call to Telecom so it rings as a native call (ringtone, full-screen
     * incoming UI, call-log entry) and acquires proper call audio focus. Android then calls
     * BtConnectionService.onCreateIncomingConnection -> setRinging(). If Telecom refuses
     * (e.g. a real cellular call is up, or the account isn't ready), fall back to our own UI.
     */
    private fun placeNativeIncomingCall() {
        val tm = getSystemService(TelecomManager::class.java)
        if (tm == null) { launchInCallUi(); return }
        BtConnectionService.ensurePhoneAccountRegistered(this)
        val handle = BtConnectionService.phoneAccountHandle(this)
        val extras = Bundle().apply {
            putParcelable(
                TelecomManager.EXTRA_INCOMING_CALL_ADDRESS,
                Uri.fromParts("tel", currentNumber.ifBlank { "Unknown" }, null)
            )
            putString("flip4_callId", currentCallId)
        }
        try {
            tm.addNewIncomingCall(handle, extras)
        } catch (t: Throwable) {
            Log.w(TAG, "addNewIncomingCall refused (${t.message}); showing in-app incoming UI")
            launchInCallUi()
        }
    }

    private fun launchInCallUi() {
        val ui = Intent(this, InCallActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(ui)
    }

    private fun notifyUiUpdated() {
        sendBroadcast(Intent("com.flip4bridge.s26.phone.UI_REFRESH").setPackage(packageName))
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Flip4 Calls", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, InCallActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Flip4 Phone")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    /** Dismiss the "Incoming call" notification the background receiver posted. */
    private fun cancelIncomingNotification() {
        BtConnectionService.cancelIncomingNotification(this)
    }
}
