package com.flip4bridge.flip4.host

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import com.flip4bridge.shared.BridgeConstants
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets

/**
 * Client for :flip4-root-daemon running as uid=0 over localabstract sockets.
 */
class RootDaemonClient {
    companion object {
        private const val TAG = "RootDaemonClient"
        const val AUDIO_SOCKET = "${BridgeConstants.ROOT_SOCKET_NAME}_audio"
        const val DATA_SOCKET = "${BridgeConstants.ROOT_SOCKET_NAME}_data"
    }

    fun sendCommand(cmd: String, extras: Map<String, Any?> = emptyMap()): JSONObject {
        return try {
            LocalSocket().use { sock ->
                sock.connect(
                    LocalSocketAddress(
                        BridgeConstants.ROOT_SOCKET_NAME,
                        LocalSocketAddress.Namespace.ABSTRACT
                    )
                )
                sock.soTimeout = 5000
                val writer = BufferedWriter(
                    OutputStreamWriter(sock.outputStream, StandardCharsets.UTF_8)
                )
                val reader = BufferedReader(
                    InputStreamReader(sock.inputStream, StandardCharsets.UTF_8)
                )
                val payload = JSONObject().apply {
                    put("cmd", cmd)
                    extras.forEach { (k, v) -> put(k, v) }
                }
                writer.write(payload.toString())
                writer.write('\n'.code)
                writer.flush()
                val respLine = reader.readLine() ?: "{\"ok\":false,\"error\":\"EOF\"}"
                JSONObject(respLine)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Root daemon command $cmd failed: ${t.message}")
            JSONObject().put("ok", false).put("error", t.message ?: "connect failed")
        }
    }

    fun ping(): Boolean = sendCommand("PING").optBoolean("ok", false)

    fun setBluetoothPan(enabled: Boolean): JSONObject =
        sendCommand("SET_BT_PAN", mapOf("enabled" to enabled))

    fun startAudio(): JSONObject = sendCommand("AUDIO_START")

    fun stopAudio(): JSONObject = sendCommand("AUDIO_STOP")

    fun muteLocalCall(muted: Boolean): JSONObject =
        sendCommand("MUTE_LOCAL_CALL", mapOf("muted" to muted))

    fun telecomCall(action: String, arg: String = ""): JSONObject =
        sendCommand("TELECOM_CALL", mapOf("action" to action, "arg" to arg))

    fun connectAudioSocket(): LocalSocket {
        return LocalSocket().apply {
            connect(LocalSocketAddress(AUDIO_SOCKET, LocalSocketAddress.Namespace.ABSTRACT))
        }
    }

    fun connectDataSocket(): LocalSocket {
        return LocalSocket().apply {
            connect(LocalSocketAddress(DATA_SOCKET, LocalSocketAddress.Namespace.ABSTRACT))
        }
    }
}
