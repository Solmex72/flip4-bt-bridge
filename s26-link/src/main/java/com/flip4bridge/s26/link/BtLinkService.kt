package com.flip4bridge.s26.link

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.RemoteCallbackList
import android.util.Log
import com.flip4bridge.shared.BridgeConstants
import com.flip4bridge.shared.ipc.IFlip4Bridge
import com.flip4bridge.shared.ipc.IFlip4BridgeCallback
import com.flip4bridge.shared.protocol.ImaAdpcmCodec
import com.flip4bridge.shared.protocol.PacketFrame
import com.flip4bridge.shared.protocol.PacketType
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unrooted Samsung S26+ foreground hub service that owns the 3 Bluetooth Classic RFCOMM links
 * to the rooted TCL Flip 4 and exposes IFlip4Bridge over AIDL to :s26-phone and :s26-messages.
 */
@SuppressLint("MissingPermission")
class BtLinkService : Service() {
    companion object {
        private const val TAG = "BtLinkService"
        private const val CHANNEL_ID = "s26_bt_link"
        private const val NOTIF_ID = 2601

        const val ACTION_CONNECT = "com.flip4bridge.s26.link.CONNECT"
        const val ACTION_DISCONNECT = "com.flip4bridge.s26.link.DISCONNECT"
        const val ACTION_WIFI_CONNECT = "com.flip4bridge.s26.link.WIFI_CONNECT"
        const val EXTRA_DEVICE_ADDRESS = "device_address"
        const val PREFS_NAME = "flip4_link_prefs"
        const val KEY_LAST_DEVICE = "last_device_address"

        @Volatile
        var instance: BtLinkService? = null
            private set
    }

    private val exec = Executors.newCachedThreadPool()
    // Uplink must stay strictly ordered: IMA-ADPCM is stateful and concurrent writes to one
    // socket interleave, so all encode+send happens on a single thread, not the shared pool.
    private val audioUplinkExec = Executors.newSingleThreadExecutor()
    private val seqGen = AtomicInteger(1)
    private val ulRecvFrames = java.util.concurrent.atomic.AtomicLong(0)
    private val shouldConnect = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)

    private val callbacks = RemoteCallbackList<IFlip4BridgeCallback>()
    private val adpcmEncoder = ImaAdpcmCodec()

    @Volatile
    private var targetAddress: String? = null
    @Volatile
    private var targetName: String = ""
    @Volatile
    private var lastStatusJson: String = "{}"
    @Volatile
    var vpnTunnelEnabled: Boolean = false

    @Volatile
    private var controlSocket: BluetoothSocket? = null
    @Volatile
    private var controlOut: OutputStream? = null
    @Volatile
    private var audioSocket: BluetoothSocket? = null
    @Volatile
    private var audioOut: OutputStream? = null
    @Volatile
    private var dataSocket: BluetoothSocket? = null
    @Volatile
    private var dataOut: OutputStream? = null

    private var connectionLoopThread: Thread? = null
    private var wifiFastPath: WifiFastPath? = null

    private val binder = object : IFlip4Bridge.Stub() {
        override fun isConnected(): Boolean = connected.get()
        override fun getConnectedDeviceName(): String = targetName
        override fun getConnectedDeviceAddress(): String = targetAddress ?: ""
        override fun getLastStatusJson(): String = this@BtLinkService.lastStatusJson

        override fun registerCallback(callback: IFlip4BridgeCallback?) {
            if (callback != null) callbacks.register(callback)
        }

        override fun unregisterCallback(callback: IFlip4BridgeCallback?) {
            if (callback != null) callbacks.unregister(callback)
        }

        override fun requestSmsSync(limit: Int) {
            sendControl(PacketType.SMS_SYNC_REQ, JSONObject().put("limit", limit).toString())
        }

        override fun sendSms(requestId: String, address: String, body: String) {
            val payload = JSONObject()
                .put("requestId", requestId)
                .put("address", address)
                .put("body", body)
            sendControl(PacketType.SMS_SEND, payload.toString())
        }

        override fun markThreadRead(threadId: Long, address: String) {
            val payload = JSONObject()
                .put("threadId", threadId)
                .put("address", address)
            sendControl(PacketType.SMS_MARK_READ, payload.toString())
        }

        override fun requestContactsSync() {
            sendControl(PacketType.CONTACTS_SYNC_REQ, "{}")
        }

        override fun requestCallLogSync(limit: Int) {
            sendControl(PacketType.CALL_LOG_SYNC_REQ, JSONObject().put("limit", limit).toString())
        }

        override fun dialCall(callId: String, number: String) {
            val payload = JSONObject().put("callId", callId).put("number", number)
            sendControl(PacketType.CALL_DIAL, payload.toString())
        }

        override fun answerCall(callId: String) {
            sendControl(PacketType.CALL_ANSWER, JSONObject().put("callId", callId).toString())
        }

        override fun hangupCall(callId: String) {
            sendControl(PacketType.CALL_HANGUP, JSONObject().put("callId", callId).toString())
        }

        override fun sendDtmf(callId: String, digit: String) {
            sendControl(PacketType.CALL_DTMF, JSONObject().put("callId", callId).put("digit", digit).toString())
        }

        override fun setCallMuted(muted: Boolean) {
            sendControl(PacketType.CALL_MUTE, JSONObject().put("muted", muted).toString())
        }

        override fun sendUplinkPcmAudio(pcmBytes: ByteArray?) {
            if (pcmBytes == null || pcmBytes.isEmpty()) return
            audioUplinkExec.submit {
                val n = ulRecvFrames.incrementAndGet()
                // Resolve the stream inside the serial task so it tracks audio reconnects.
                val out = audioOut
                if (out == null) {
                    if (n % 50L == 1L) Log.w(TAG, "UL recv frame n=$n DROPPED audioOut=null")
                    return@submit
                }
                try {
                    val adpcm = adpcmEncoder.encodePcm16(pcmBytes, 0, pcmBytes.size)
                    PacketFrame.writeTo(
                        out,
                        PacketFrame(PacketType.AUDIO_ADPCM_FRAME, seqGen.getAndIncrement(), adpcm)
                    )
                    if (n % 50L == 1L) Log.i(TAG, "UL recv+tx frame n=$n pcm=${pcmBytes.size} adpcm=${adpcm.size}")
                } catch (t: Throwable) {
                    Log.w(TAG, "UL tx write failed n=$n: ${t.message}")
                }
            }
        }

        override fun setPanTetheringEnabled(enabled: Boolean) {
            sendControl(if (enabled) PacketType.PAN_ENABLE else PacketType.PAN_DISABLE, "{}")
        }

        override fun setVpnTunnelEnabled(enabled: Boolean) {
            vpnTunnelEnabled = enabled
            val vpnIntent = Intent(this@BtLinkService, BtVpnService::class.java).apply {
                action = if (enabled) BtVpnService.ACTION_START else BtVpnService.ACTION_STOP
            }
            startService(vpnIntent)
        }

        override fun isVpnTunnelEnabled(): Boolean = vpnTunnelEnabled
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        wifiFastPath = WifiFastPath(this)
        createNotificationChannel()

        val savedAddr = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_LAST_DEVICE, null)
        if (!savedAddr.isNullOrBlank()) {
            targetAddress = savedAddr
            promoteToForeground("Connecting to Flip 4")
            startConnectLoop()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val addr = intent.getStringExtra(EXTRA_DEVICE_ADDRESS)
                if (!addr.isNullOrBlank()) {
                    targetAddress = addr
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .edit().putString(KEY_LAST_DEVICE, addr).apply()
                    promoteToForeground("Connecting to Flip 4")
                    startConnectLoop()
                }
            }
            ACTION_DISCONNECT -> {
                shouldConnect.set(false)
                disconnectAll()
            }
            ACTION_WIFI_CONNECT -> {
                // User tapped "Connect to Wi-Fi": ask the Flip 4 to (re)provision a fresh AP+PSK.
                // Its WIFI_PROVISION reply drives exactly one WifiNetworkSpecifier request.
                if (connected.get()) {
                    sendControl(
                        PacketType.WIFI_REQUEST,
                        JSONObject().put("sta_mac", localWlan0Mac()).toString()
                    )
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun promoteToForeground(text: String) {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(NOTIF_ID, notif)
    }

    override fun onDestroy() {
        instance = null
        shouldConnect.set(false)
        disconnectAll()
        callbacks.kill()
        wifiFastPath?.stop()
        exec.shutdownNow()
        audioUplinkExec.shutdownNow()
        super.onDestroy()
    }

    fun sendTunnelIpPacket(pkt: ByteArray, length: Int) {
        // Prefer the Wi-Fi fast-path when it's up; otherwise tunnel over the BT data channel.
        val wifi = wifiFastPath
        if (wifi != null && wifi.isActive()) {
            wifi.sendPacket(pkt, length)
            return
        }
        val out = dataOut ?: return
        val copy = pkt.copyOf(length)
        exec.submit {
            try {
                PacketFrame.writeTo(out, PacketFrame(PacketType.TUN_IP_PACKET, seqGen.getAndIncrement(), copy))
            } catch (_: Throwable) {
            }
        }
    }

    /** Best-effort local Wi-Fi MAC. Unrooted Android hides/randomizes it, so this is usually the
     *  02:00:00:00:00:00 placeholder; the Flip 4 treats sta_mac as advisory. */
    private fun localWlan0Mac(): String {
        return try {
            java.net.NetworkInterface.getByName("wlan0")?.hardwareAddress
                ?.joinToString(":") { "%02x".format(it) }
                ?: "02:00:00:00:00:00"
        } catch (_: Throwable) {
            "02:00:00:00:00:00"
        }
    }

    private fun startConnectLoop() {
        shouldConnect.set(true)
        if (connectionLoopThread?.isAlive == true) return
        connectionLoopThread = Thread({
            while (shouldConnect.get()) {
                val addr = targetAddress
                if (addr.isNullOrBlank()) {
                    try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
                    continue
                }
                if (!connected.get()) {
                    connectOnce(addr)
                }
                try {
                    Thread.sleep(3500)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "Flip4BtReconnect").apply { start() }
    }

    private fun connectOnce(address: String) {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return
        val device: BluetoothDevice = try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Invalid BT address $address", e)
            return
        }

        targetName = device.name ?: address
        updateNotification("Connecting to $targetName...")

        try {
            val ctrl = connectRfcomm(device, BridgeConstants.UUID_CONTROL)
            controlSocket = ctrl
            controlOut = ctrl.outputStream
            connected.set(true)
            updateNotification("Connected to $targetName")
            notifyConnectionChanged(true)

            sendControl(PacketType.HELLO, JSONObject().put("client", "S26+").toString())
            // NOTE: the Wi-Fi fast-path is NOT auto-requested on connect. Each join is user-initiated
            // via the dashboard's "Connect to Wi-Fi" button (ACTION_WIFI_CONNECT), so exactly one
            // WifiNetworkSpecifier request fires per tap — avoiding Android's rapid-request throttle
            // and guaranteeing the PSK we join with matches the AP the Flip 4 just provisioned.

            // Connect auxiliary audio & data RFCOMM channels in parallel
            exec.submit { runAudioClient(device) }
            exec.submit { runDataClient(device) }

            val input = ctrl.inputStream
            while (shouldConnect.get() && ctrl.isConnected) {
                val frame = PacketFrame.readFrom(input)
                handleControlFrame(frame)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Control connection ended: ${t.message}")
        } finally {
            disconnectAll()
        }
    }

    /**
     * Keeps the Audio RFCOMM channel up for the whole control session. The Flip 4 streams
     * downlink the instant this channel connects and can restart its audio listener mid-call,
     * so a single connect is not enough: re-dial UUID_AUDIO whenever the socket drops, as long
     * as the control link is still up. (Downlink is read-only here; uplink rides audioOut.)
     */
    private fun runAudioClient(device: BluetoothDevice) {
        var backoffMs = 400L
        while (shouldConnect.get() && connected.get()) {
            var sock: BluetoothSocket? = null
            try {
                sock = connectRfcomm(device, BridgeConstants.UUID_AUDIO)
                audioSocket = sock
                audioOut = sock.outputStream
                backoffMs = 400L   // reset after a clean connect
                Log.i(TAG, "Audio RFCOMM connected")
                val input = sock.inputStream
                while (shouldConnect.get() && connected.get() && sock.isConnected) {
                    val frame = PacketFrame.readFrom(input)
                    if (frame.type == PacketType.AUDIO_ADPCM_FRAME) {
                        val pcm = ImaAdpcmCodec.decodeToPcm16(frame.payload, BridgeConstants.AUDIO_FRAME_SAMPLES)
                        dispatchCallbacks { it.onDownlinkPcmAudio(pcm) }
                    } else if (frame.type == PacketType.AUDIO_PCM_FRAME) {
                        dispatchCallbacks { it.onDownlinkPcmAudio(frame.payload) }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Audio RFCOMM dropped: ${t.message}")
            } finally {
                audioOut = null
                closeQuiet(sock)
                if (audioSocket === sock) audioSocket = null
            }
            if (!shouldConnect.get() || !connected.get()) break
            try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
            backoffMs = (backoffMs * 2).coerceAtMost(3000L)   // back off if the listener isn't ready yet
        }
        Log.i(TAG, "Audio RFCOMM loop ended")
    }

    /**
     * Keeps the Data RFCOMM channel (BT TUN transport) up for the whole control session with the
     * same reconnect loop as the audio channel. This matters doubly now: it's the fallback the
     * Wi-Fi fast-path reverts to, so it must not stay dead after a single drop.
     */
    private fun runDataClient(device: BluetoothDevice) {
        var backoffMs = 400L
        while (shouldConnect.get() && connected.get()) {
            var sock: BluetoothSocket? = null
            try {
                sock = connectRfcomm(device, BridgeConstants.UUID_DATA)
                dataSocket = sock
                dataOut = sock.outputStream
                backoffMs = 400L
                Log.i(TAG, "Data RFCOMM connected")
                val input = sock.inputStream
                while (shouldConnect.get() && connected.get() && sock.isConnected) {
                    val frame = PacketFrame.readFrom(input)
                    if (frame.type == PacketType.TUN_IP_PACKET && frame.payload.isNotEmpty()) {
                        BtVpnService.instance?.writeInboundPacket(frame.payload)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Data RFCOMM dropped: ${t.message}")
            } finally {
                dataOut = null
                closeQuiet(sock)
                if (dataSocket === sock) dataSocket = null
            }
            if (!shouldConnect.get() || !connected.get()) break
            try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
            backoffMs = (backoffMs * 2).coerceAtMost(3000L)
        }
        Log.i(TAG, "Data RFCOMM loop ended")
    }

    private fun handleControlFrame(frame: PacketFrame) {
        val text = frame.payloadUtf8()
        Log.i(TAG, "RX ${frame.type} (${text.length}b): ${if (text.length > 500) text.substring(0, 500) + "…" else text}")
        when (frame.type) {
            PacketType.HELLO_ACK, PacketType.STATUS_RESP -> {
                lastStatusJson = text
                dispatchCallbacks { it.onStatusUpdated(text) }
            }
            PacketType.SMS_SYNC_RESP -> dispatchCallbacks { it.onSmsSync(text) }
            PacketType.SMS_INCOMING -> {
                dispatchCallbacks { it.onSmsIncoming(text) }
                sendWakeBroadcast(BridgeConstants.PKG_S26_MESSAGES, BridgeConstants.ACTION_INCOMING_SMS, text)
            }
            PacketType.SMS_SEND_RESULT -> {
                val obj = JSONObject(text)
                val reqId = obj.optString("requestId")
                val ok = obj.optBoolean("success", false)
                val err = obj.optString("error")
                dispatchCallbacks { it.onSmsSendResult(reqId, ok, err) }
            }
            PacketType.CONTACTS_SYNC_RESP -> dispatchCallbacks { it.onContactsSync(text) }
            PacketType.CALL_LOG_SYNC_RESP -> dispatchCallbacks { it.onCallLogSync(text) }
            PacketType.CALL_STATE_EVENT -> {
                dispatchCallbacks { it.onCallStateChanged(text) }
                // Only wake the Phone app with the incoming-call broadcast for a genuine inbound
                // RINGING event. Firing it on ACTIVE/DISCONNECTED (which also happen during an
                // OUTBOUND call) made the Answer/Decline screen pop up over outgoing calls.
                val isRinging = try {
                    JSONObject(text).optString("state") == "RINGING"
                } catch (_: Throwable) { false }
                if (isRinging) {
                    sendWakeBroadcast(BridgeConstants.PKG_S26_PHONE, BridgeConstants.ACTION_INCOMING_CALL, text)
                }
            }
            PacketType.WIFI_PROVISION -> wifiFastPath?.onProvision(text)
            PacketType.WIFI_TEARDOWN -> wifiFastPath?.stop()
            else -> Unit
        }
    }

    private fun sendWakeBroadcast(targetPkg: String, action: String, payloadJson: String) {
        val i = Intent(action).apply {
            setPackage(targetPkg)
            // Deliver even if the target app is in the "stopped" state (fresh install, or after a
            // reboot before it's been opened) — otherwise an incoming call would never wake it.
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            putExtra("payload", payloadJson)
        }
        sendBroadcast(i)
    }

    private fun sendControl(type: PacketType, json: String) {
        val out = controlOut ?: return
        exec.submit {
            try {
                PacketFrame.writeTo(out, PacketFrame.utf8(type, seqGen.getAndIncrement(), json))
                Log.i(TAG, "TX $type (${json.length}b): ${if (json.length > 200) json.substring(0, 200) + "…" else json}")
            } catch (t: Throwable) {
                Log.w(TAG, "sendControl($type) failed: ${t.message}")
            }
        }
    }

    private fun connectRfcomm(device: BluetoothDevice, uuid: UUID): BluetoothSocket {
        val sock = device.createRfcommSocketToServiceRecord(uuid)
        sock.connect()
        return sock
    }

    private fun disconnectAll() {
        val wasConnected = connected.getAndSet(false)
        wifiFastPath?.stop()   // BT link down -> drop Wi-Fi fast-path, revert to BT TUN
        controlOut = null
        audioOut = null
        dataOut = null
        closeQuiet(controlSocket)
        closeQuiet(audioSocket)
        closeQuiet(dataSocket)
        controlSocket = null
        audioSocket = null
        dataSocket = null
        updateNotification("Disconnected from Flip 4")
        if (wasConnected) {
            notifyConnectionChanged(false)
        }
    }

    private fun notifyConnectionChanged(isConn: Boolean) {
        dispatchCallbacks { it.onConnectionStateChanged(isConn, targetName, targetAddress ?: "") }
        val stateIntent = Intent(BridgeConstants.ACTION_LINK_STATE).apply {
            putExtra("connected", isConn)
            putExtra("deviceName", targetName)
        }
        sendBroadcast(stateIntent)
    }

    private inline fun dispatchCallbacks(crossinline block: (IFlip4BridgeCallback) -> Unit) {
        synchronized(callbacks) {
            val n = callbacks.beginBroadcast()
            try {
                for (i in 0 until n) {
                    try {
                        block(callbacks.getBroadcastItem(i))
                    } catch (_: Throwable) {
                    }
                }
            } finally {
                callbacks.finishBroadcast()
            }
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Flip4 Bluetooth Link", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(text: String): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Flip4 Link")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    private fun closeQuiet(sock: BluetoothSocket?) {
        if (sock != null) {
            try { sock.close() } catch (_: IOException) {}
        }
    }
}
