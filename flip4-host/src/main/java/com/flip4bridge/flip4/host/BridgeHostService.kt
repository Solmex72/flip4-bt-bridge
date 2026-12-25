package com.flip4bridge.flip4.host

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.IBinder
import android.telephony.TelephonyManager
import android.util.Log
import com.flip4bridge.shared.BridgeConstants
import com.flip4bridge.shared.protocol.ImaAdpcmCodec
import com.flip4bridge.shared.protocol.PacketFrame
import com.flip4bridge.shared.protocol.PacketType
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service on TCL Flip 4 hosting the 3 Bluetooth Classic RFCOMM listeners
 * (Control, Voice Audio, Data Tunnel) for Samsung S26+.
 */
@SuppressLint("MissingPermission")
class BridgeHostService : Service() {
    companion object {
        private const val TAG = "BridgeHostService"
        private const val CHANNEL_ID = "flip4_bridge_host"
        private const val NOTIF_ID = 4001

        @Volatile
        var instance: BridgeHostService? = null
            private set
    }

    private val exec = Executors.newCachedThreadPool()
    private val running = AtomicBoolean(false)
    private val seqGen = AtomicInteger(1)

    private lateinit var rootClient: RootDaemonClient
    private lateinit var telephonyBridge: TelephonyBridge
    private lateinit var smsBridge: SmsAndContactsBridge

    @Volatile
    private var controlSocket: BluetoothSocket? = null
    @Volatile
    private var controlOut: OutputStream? = null

    @Volatile
    private var audioBtSocket: BluetoothSocket? = null
    @Volatile
    private var dataBtSocket: BluetoothSocket? = null

    private val recentSmsKeys = LinkedHashSet<String>()

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("Waiting for Samsung S26+ over Bluetooth..."))

        rootClient = RootDaemonClient()
        telephonyBridge = TelephonyBridge(this, rootClient) { callEvent ->
            sendControl(PacketType.CALL_STATE_EVENT, callEvent.toString())
        }
        smsBridge = SmsAndContactsBridge(
            this,
            onSmsSendResult = { reqId, ok, err ->
                val obj = JSONObject()
                    .put("requestId", reqId)
                    .put("success", ok)
                    .put("error", err)
                sendControl(PacketType.SMS_SEND_RESULT, obj.toString())
            },
            onNewSmsObserved = { msg ->
                emitIncomingSmsUnique(msg)
            }
        )

        telephonyBridge.start(exec)
        smsBridge.start()

        if (running.compareAndSet(false, true)) {
            exec.submit { acceptLoop(BridgeConstants.SDP_NAME_CONTROL, BridgeConstants.UUID_CONTROL, ::handleControlSocket) }
            exec.submit { acceptLoop(BridgeConstants.SDP_NAME_AUDIO, BridgeConstants.UUID_AUDIO, ::handleAudioSocket) }
            exec.submit { acceptLoop(BridgeConstants.SDP_NAME_DATA, BridgeConstants.UUID_DATA, ::handleDataSocket) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        running.set(false)
        telephonyBridge.stop()
        smsBridge.stop()
        closeQuiet(controlSocket)
        closeQuiet(audioBtSocket)
        closeQuiet(dataBtSocket)
        exec.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun notifySmsFromReceiver(address: String, body: String, timestamp: Long) {
        val obj = JSONObject()
            .put("id", timestamp)
            .put("threadId", address.hashCode().toLong())
            .put("address", address)
            .put("body", body)
            .put("date", timestamp)
            .put("type", 1)
        emitIncomingSmsUnique(obj)
    }

    @Synchronized
    private fun emitIncomingSmsUnique(msg: JSONObject) {
        val key = "${msg.optString("address")}|${msg.optString("body")}|${msg.optLong("date") / 5000L}"
        if (!recentSmsKeys.add(key)) return
        if (recentSmsKeys.size > 64) {
            val it = recentSmsKeys.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            }
        }
        sendControl(PacketType.SMS_INCOMING, msg.toString())
    }

    private fun acceptLoop(
        sdpName: String,
        uuid: UUID,
        handler: (BluetoothSocket) -> Unit
    ) {
        val btAdapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (btAdapter == null) {
            Log.e(TAG, "No BluetoothAdapter available")
            return
        }
        while (running.get()) {
            var serverSocket: BluetoothServerSocket? = null
            try {
                serverSocket = btAdapter.listenUsingRfcommWithServiceRecord(sdpName, uuid)
                Log.i(TAG, "Listening RFCOMM $sdpName ($uuid)")
                while (running.get()) {
                    val client = serverSocket.accept()
                    exec.submit { handler(client) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "RFCOMM accept loop $sdpName interrupted: ${t.message}")
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
            } finally {
                try { serverSocket?.close() } catch (_: IOException) {}
            }
        }
    }

    private fun handleControlSocket(sock: BluetoothSocket) {
        closeQuiet(controlSocket)
        controlSocket = sock
        val deviceName = sock.remoteDevice?.name ?: sock.remoteDevice?.address ?: "S26+"
        updateNotification("Connected to $deviceName")
        Log.i(TAG, "Control connected from $deviceName")

        try {
            val input = sock.inputStream
            val output = sock.outputStream
            controlOut = output

            // Send initial HELLO_ACK + Status
            sendControl(PacketType.HELLO_ACK, buildStatusJson().toString())

            while (running.get()) {
                val frame = PacketFrame.readFrom(input)
                handleControlFrame(frame)
            }
        } catch (t: Throwable) {
            Log.i(TAG, "Control socket closed: ${t.message}")
        } finally {
            controlOut = null
            closeQuiet(sock)
            updateNotification("Waiting for Samsung S26+ over Bluetooth...")
        }
    }

    private fun handleControlFrame(frame: PacketFrame) {
        when (frame.type) {
            PacketType.HELLO -> sendControl(PacketType.HELLO_ACK, buildStatusJson().toString())
            PacketType.PING -> sendControl(PacketType.PONG, "")
            PacketType.STATUS_REQ -> sendControl(PacketType.STATUS_RESP, buildStatusJson().toString())

            PacketType.PAN_ENABLE -> {
                val res = rootClient.setBluetoothPan(true)
                sendControl(PacketType.PAN_STATUS, res.toString())
            }
            PacketType.PAN_DISABLE -> {
                val res = rootClient.setBluetoothPan(false)
                sendControl(PacketType.PAN_STATUS, res.toString())
            }

            PacketType.SMS_SYNC_REQ -> {
                val req = safeJson(frame.payloadUtf8())
                val limit = req.optInt("limit", 100)
                val data = smsBridge.readRecentSmsJson(limit)
                sendControl(PacketType.SMS_SYNC_RESP, data)
            }
            PacketType.SMS_SEND -> {
                val req = safeJson(frame.payloadUtf8())
                val reqId = req.optString("requestId", UUID.randomUUID().toString())
                val address = req.optString("address")
                val body = req.optString("body")
                if (address.isNotBlank() && body.isNotEmpty()) {
                    smsBridge.sendSms(reqId, address, body)
                } else {
                    sendControl(
                        PacketType.SMS_SEND_RESULT,
                        JSONObject().put("requestId", reqId).put("success", false).put("error", "Empty address/body").toString()
                    )
                }
            }
            PacketType.CONTACTS_SYNC_REQ -> {
                sendControl(PacketType.CONTACTS_SYNC_RESP, smsBridge.readContactsJson())
            }
            PacketType.CALL_LOG_SYNC_REQ -> {
                val limit = safeJson(frame.payloadUtf8()).optInt("limit", 60)
                sendControl(PacketType.CALL_LOG_SYNC_RESP, smsBridge.readCallLogJson(limit))
            }

            PacketType.CALL_DIAL -> {
                val req = safeJson(frame.payloadUtf8())
                telephonyBridge.dial(req.optString("callId"), req.optString("number"))
            }
            PacketType.CALL_ANSWER -> {
                val req = safeJson(frame.payloadUtf8())
                telephonyBridge.answer(req.optString("callId"))
            }
            PacketType.CALL_HANGUP -> {
                val req = safeJson(frame.payloadUtf8())
                telephonyBridge.hangup(req.optString("callId"))
            }
            PacketType.CALL_DTMF -> {
                val req = safeJson(frame.payloadUtf8())
                telephonyBridge.sendDtmf(req.optString("digit"))
            }
            PacketType.CALL_MUTE -> {
                val req = safeJson(frame.payloadUtf8())
                telephonyBridge.setMuted(req.optBoolean("muted", false))
            }
            else -> Unit
        }
    }

    /**
     * Bridges full-duplex voice audio between Bluetooth RFCOMM (ADPCM frames) and
     * :flip4-root-daemon (@flip4_root_bridge_audio PCM frames).
     */
    private fun handleAudioSocket(btSock: BluetoothSocket) {
        closeQuiet(audioBtSocket)
        audioBtSocket = btSock
        Log.i(TAG, "Audio RFCOMM channel connected")

        try {
            val localAudio = rootClient.connectAudioSocket()
            val localIn = DataInputStream(localAudio.inputStream)
            val localOut = DataOutputStream(localAudio.outputStream)
            val btIn: InputStream = btSock.inputStream
            val btOut: OutputStream = btSock.outputStream

            val encoder = ImaAdpcmCodec()
            val seq = AtomicInteger(1)

            // Thread 1: Flip 4 cellular downlink PCM -> ADPCM -> Bluetooth S26+
            val downlinkTask = exec.submit {
                try {
                    while (running.get() && btSock.isConnected) {
                        val len = localIn.readInt()
                        if (len <= 0 || len > 16384) break
                        val pcm = ByteArray(len)
                        localIn.readFully(pcm)
                        val adpcm = encoder.encodePcm16(pcm, 0, len)
                        PacketFrame.writeTo(btOut, PacketFrame(PacketType.AUDIO_ADPCM_FRAME, seq.getAndIncrement(), adpcm))
                    }
                } catch (_: Throwable) {
                }
            }

            // Thread 2: S26+ mic ADPCM -> PCM -> Flip 4 cellular uplink
            try {
                while (running.get() && btSock.isConnected) {
                    val frame = PacketFrame.readFrom(btIn)
                    if (frame.type == PacketType.AUDIO_ADPCM_FRAME) {
                        val pcm = ImaAdpcmCodec.decodeToPcm16(frame.payload, BridgeConstants.AUDIO_FRAME_SAMPLES)
                        synchronized(localOut) {
                            localOut.writeInt(pcm.size)
                            localOut.write(pcm)
                            localOut.flush()
                        }
                    } else if (frame.type == PacketType.AUDIO_PCM_FRAME) {
                        synchronized(localOut) {
                            localOut.writeInt(frame.payload.size)
                            localOut.write(frame.payload)
                            localOut.flush()
                        }
                    }
                }
            } finally {
                downlinkTask.cancel(true)
                try { localAudio.close() } catch (_: IOException) {}
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Audio bridge ended: ${t.message}")
        } finally {
            closeQuiet(btSock)
        }
    }

    /**
     * Bridges IPv4 tunnel packets between S26+ VpnService RFCOMM Data channel and
     * :flip4-root-daemon (@flip4_root_bridge_data PacketProxyEngine).
     */
    private fun handleDataSocket(btSock: BluetoothSocket) {
        closeQuiet(dataBtSocket)
        dataBtSocket = btSock
        Log.i(TAG, "Data RFCOMM tunnel connected")

        try {
            val localData = rootClient.connectDataSocket()
            val localIn = DataInputStream(localData.inputStream)
            val localOut = DataOutputStream(localData.outputStream)
            val btIn = btSock.inputStream
            val btOut = btSock.outputStream
            val seq = AtomicInteger(1)

            val returnTask = exec.submit {
                try {
                    while (running.get() && btSock.isConnected) {
                        val len = localIn.readInt()
                        if (len <= 0 || len > 65535) break
                        val pkt = ByteArray(len)
                        localIn.readFully(pkt)
                        PacketFrame.writeTo(btOut, PacketFrame(PacketType.TUN_IP_PACKET, seq.getAndIncrement(), pkt))
                    }
                } catch (_: Throwable) {
                }
            }

            try {
                while (running.get() && btSock.isConnected) {
                    val frame = PacketFrame.readFrom(btIn)
                    if (frame.type == PacketType.TUN_IP_PACKET && frame.payload.isNotEmpty()) {
                        synchronized(localOut) {
                            localOut.writeInt(frame.payload.size)
                            localOut.write(frame.payload)
                            localOut.flush()
                        }
                    } else if (frame.type == PacketType.TUN_KEEPALIVE) {
                        PacketFrame.writeTo(btOut, PacketFrame(PacketType.TUN_KEEPALIVE, seq.getAndIncrement(), ByteArray(0)))
                    }
                }
            } finally {
                returnTask.cancel(true)
                try { localData.close() } catch (_: IOException) {}
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Data tunnel ended: ${t.message}")
        } finally {
            closeQuiet(btSock)
        }
    }

    private fun sendControl(type: PacketType, jsonText: String) {
        val out = controlOut ?: return
        exec.submit {
            try {
                PacketFrame.writeTo(out, PacketFrame.utf8(type, seqGen.getAndIncrement(), jsonText))
            } catch (t: Throwable) {
                Log.w(TAG, "sendControl($type) failed: ${t.message}")
            }
        }
    }

    private fun buildStatusJson(): JSONObject {
        val tm = getSystemService(TelephonyManager::class.java)
        val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else -1

        return JSONObject().apply {
            put("protocolVersion", BridgeConstants.PROTOCOL_VERSION)
            put("operator", tm?.networkOperatorName ?: "Unknown")
            put("simOperator", tm?.simOperatorName ?: "")
            put("batteryPct", batteryPct)
            put("rootDaemonAlive", rootClient.ping())
            put("timestamp", System.currentTimeMillis())
        }
    }

    private fun safeJson(s: String): JSONObject = try {
        if (s.isBlank()) JSONObject() else JSONObject(s)
    } catch (_: Throwable) {
        JSONObject()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Flip4 Bridge Host", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(text: String): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Flip4 Cellular Bridge")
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
