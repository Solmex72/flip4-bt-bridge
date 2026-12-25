package com.flip4bridge.s26.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wi-Fi data fast-path. When the Flip 4 provisions a hidden SoftAP (WIFI_PROVISION), this joins it
 * with a WifiNetworkSpecifier — one system "connect?" tap per session, because the S26 is unrooted
 * and cannot silently auto-join a hidden AP — then relays the VPN TUN's raw IPv4 packets over UDP to
 * the Flip 4 relay (gw:relayPort), one IP packet per datagram (no PacketFrame wrapper; UDP already
 * frames + checksums). Return datagrams are written straight back into the VPN TUN.
 *
 * The specifier network is bound to this app only and is not the device default, so it can't carry
 * other apps' traffic on its own; the VpnService owns all traffic and we just swap its transport from
 * the BT RFCOMM TUN to this Wi-Fi socket. On WIFI_TEARDOWN, association loss, or BT drop we revert to
 * the BT TUN automatically (BtLinkService.sendTunnelIpPacket falls back when [isActive] is false).
 */
class WifiFastPath(context: Context) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val active = AtomicBoolean(false)
    private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var udp: DatagramSocket? = null
    @Volatile private var relay: InetSocketAddress? = null
    private var rxThread: Thread? = null
    private var kaThread: Thread? = null

    /** True once the Wi-Fi network is up and the relay socket is bound — data should ride Wi-Fi. */
    fun isActive(): Boolean = active.get()

    /** Handle a WIFI_PROVISION frame: join the hidden AP and bring the relay socket up. */
    fun onProvision(json: String) {
        val o = try { JSONObject(json) } catch (t: Throwable) {
            Log.w(TAG, "bad WIFI_PROVISION: ${t.message}"); return
        }
        val ssid = o.optString("ssid")
        val psk = o.optString("psk")
        val gw = o.optString("gw", "192.168.49.1")
        val relayPort = o.optInt("relayPort", 8114)
        if (ssid.isBlank() || psk.isBlank()) {
            Log.w(TAG, "WIFI_PROVISION missing ssid/psk — ignoring"); return
        }
        stop() // fresh PSK each session: drop any prior request/socket first
        relay = InetSocketAddress(gw, relayPort)
        Log.i(TAG, "WIFI_PROVISION: joining hidden SSID, relay $gw:$relayPort")

        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(ssid)
            .setWpa2Passphrase(psk)
            .setIsHiddenSsid(true)
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            // Pure transport to the relay; the AP need not advertise validated internet.
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(net: Network) {
                Log.i(TAG, "Wi-Fi fast-path network available")
                bringUp(net)
            }
            override fun onLost(net: Network) {
                Log.w(TAG, "Wi-Fi fast-path network lost -> fall back to BT TUN")
                teardownSocket()
            }
            override fun onUnavailable() {
                Log.w(TAG, "Wi-Fi fast-path unavailable (declined / no AP) -> stay on BT TUN")
                teardownSocket()
            }
        }
        callback = cb
        try {
            cm?.requestNetwork(request, cb)
        } catch (t: Throwable) {
            Log.w(TAG, "requestNetwork failed: ${t.message}")
        }
    }

    private fun bringUp(net: Network) {
        try {
            val sock = DatagramSocket()
            net.bindSocket(sock)          // egress over the Flip 4 Wi-Fi, not the default network
            sock.connect(relay)
            udp = sock
            active.set(true)
            startReceiver(sock)
            startKeepalive(sock)
            Log.i(TAG, "Wi-Fi relay up -> data now rides Wi-Fi")
        } catch (t: Throwable) {
            Log.w(TAG, "Wi-Fi relay socket setup failed: ${t.message}")
            teardownSocket()
        }
    }

    private fun startReceiver(sock: DatagramSocket) {
        rxThread = Thread({
            val buf = ByteArray(2048)
            try {
                while (active.get()) {
                    val dp = DatagramPacket(buf, buf.size)
                    sock.receive(dp)
                    if (dp.length > 0) {
                        BtVpnService.instance?.writeInboundPacket(buf.copyOf(dp.length))
                    }
                }
            } catch (t: Throwable) {
                Log.i(TAG, "Wi-Fi relay receiver stopped: ${t.message}")
            }
        }, "Flip4WifiRelayRx").apply { start() }
    }

    /**
     * Empty UDP datagram every ~4s so the Flip 4's reply-router keeps our Wi-Fi peer "fresh" and
     * routes downlink over Wi-Fi rather than falling back to the BT splice during idle gaps. Purely
     * an optimization — downlink is still delivered over BT if a keepalive is ever missed.
     */
    private fun startKeepalive(sock: DatagramSocket) {
        kaThread = Thread({
            try {
                while (active.get()) {
                    try { sock.send(DatagramPacket(ByteArray(0), 0)) } catch (_: Throwable) {}
                    Thread.sleep(KEEPALIVE_MS)
                }
            } catch (_: InterruptedException) {
            }
        }, "Flip4WifiRelayKa").apply { start() }
    }

    /** Send one raw IPv4 packet over the Wi-Fi relay. Called on the single VPN TUN-reader thread. */
    fun sendPacket(pkt: ByteArray, length: Int) {
        val sock = udp ?: return
        try {
            sock.send(DatagramPacket(pkt, length))
        } catch (t: Throwable) {
            Log.w(TAG, "Wi-Fi relay send failed: ${t.message}")
        }
    }

    /** WIFI_TEARDOWN or BT drop: close the relay, drop the network request, revert to BT TUN. */
    fun stop() {
        teardownSocket()
        callback?.let { try { cm?.unregisterNetworkCallback(it) } catch (_: Throwable) {} }
        callback = null
        relay = null
    }

    private fun teardownSocket() {
        active.set(false)
        rxThread?.interrupt(); rxThread = null
        kaThread?.interrupt(); kaThread = null
        try { udp?.close() } catch (_: Throwable) {}
        udp = null
    }

    companion object {
        private const val TAG = "WifiFastPath"
        private const val KEEPALIVE_MS = 4000L
    }
}
