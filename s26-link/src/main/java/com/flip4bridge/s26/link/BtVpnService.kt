package com.flip4bridge.s26.link

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import com.flip4bridge.shared.BridgeConstants
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unrooted VpnService on Samsung S26+ that tunnels IPv4 TCP/UDP/DNS traffic over
 * Bluetooth RFCOMM (UUID_DATA) to Flip 4's PacketProxyEngine when native BT PAN is unavailable.
 */
class BtVpnService : VpnService() {
    companion object {
        private const val TAG = "BtVpnService"
        const val ACTION_START = "com.flip4bridge.s26.link.VPN_START"
        const val ACTION_STOP = "com.flip4bridge.s26.link.VPN_STOP"

        @Volatile
        var instance: BtVpnService? = null
            private set
    }

    private val running = AtomicBoolean(false)
    private var tunInterface: ParcelFileDescriptor? = null
    private var tunOut: FileOutputStream? = null
    private var readerThread: Thread? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopTunnel()
            ACTION_START -> startTunnel()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }

    override fun onRevoke() {
        stopTunnel()
        super.onRevoke()
    }

    fun writeInboundPacket(pkt: ByteArray) {
        val out = tunOut ?: return
        try {
            synchronized(out) {
                out.write(pkt)
            }
        } catch (e: IOException) {
            Log.w(TAG, "writeInboundPacket failed: ${e.message}")
        }
    }

    private fun startTunnel() {
        if (running.get()) return
        val builder = Builder()
            .setSession("Flip4 Bluetooth Data")
            .addAddress(BridgeConstants.VPN_LOCAL_IPV4, 24)
            .addRoute("0.0.0.0", 0)
            .addDnsServer(BridgeConstants.VPN_DNS_IPV4)
            .setMtu(BridgeConstants.VPN_MTU)

        val pfd = builder.establish() ?: run {
            Log.e(TAG, "VpnService.Builder.establish() returned null (permission missing?)")
            BtLinkService.instance?.vpnTunnelEnabled = false
            return
        }

        tunInterface = pfd
        tunOut = FileOutputStream(pfd.fileDescriptor)
        instance = this
        running.set(true)
        BtLinkService.instance?.vpnTunnelEnabled = true

        readerThread = Thread({
            val input = FileInputStream(pfd.fileDescriptor)
            val buf = ByteArray(4096)
            try {
                while (running.get()) {
                    val len = input.read(buf)
                    if (len > 0) {
                        BtLinkService.instance?.sendTunnelIpPacket(buf, len)
                    } else if (len < 0) {
                        break
                    }
                }
            } catch (t: Throwable) {
                Log.i(TAG, "TUN reader stopped: ${t.message}")
            }
        }, "S26TunReader").apply { start() }
    }

    private fun stopTunnel() {
        running.set(false)
        instance = null
        BtLinkService.instance?.vpnTunnelEnabled = false
        readerThread?.interrupt()
        readerThread = null
        tunOut = null
        try { tunInterface?.close() } catch (_: IOException) {}
        tunInterface = null
        stopSelf()
    }
}
