package com.flip4bridge.s26.link

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.RemoteException
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import com.flip4bridge.shared.BridgeConstants
import com.flip4bridge.shared.ipc.BridgeServiceClient
import com.flip4bridge.shared.ipc.IFlip4Bridge
import com.flip4bridge.shared.ipc.IFlip4BridgeCallback
import com.flip4bridge.shared.ui.Ios6
import org.json.JSONObject

/**
 * Dashboard on Samsung S26+ to pair/select the TCL Flip 4, view link & cellular status,
 * enable BT PAN or VPN-over-Bluetooth Data, and launch Phone / Messages.
 */
@SuppressLint("MissingPermission")
class LinkDashboardActivity : AppCompatActivity() {
    private lateinit var statusPanel: LinearLayout
    private lateinit var deviceSpinner: Spinner
    private var bondedList: List<BluetoothDevice> = emptyList()

    private lateinit var bridgeClient: BridgeServiceClient

    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            try {
                bridgeClient.service?.setVpnTunnelEnabled(true)
            } catch (_: RemoteException) {
            }
        }
    }

    private val callback = object : IFlip4BridgeCallback.Stub() {
        override fun onConnectionStateChanged(connected: Boolean, deviceName: String?, deviceAddress: String?) {
            runOnUiThread { renderStatus() }
        }
        override fun onStatusUpdated(statusJson: String?) {
            runOnUiThread { renderStatus() }
        }
        override fun onSmsSync(smsListJson: String?) = Unit
        override fun onSmsIncoming(smsJson: String?) = Unit
        override fun onSmsSendResult(requestId: String?, success: Boolean, errorMessage: String?) = Unit
        override fun onContactsSync(contactsJson: String?) = Unit
        override fun onCallLogSync(callLogJson: String?) = Unit
        override fun onCallStateChanged(callStateJson: String?) = Unit
        override fun onDownlinkPcmAudio(pcmBytes: ByteArray?) = Unit
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this).apply { setBackgroundColor(Ios6.windowBg(this@LinkDashboardActivity)) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 36, 36, 36)
        }
        scroll.addView(root)

        statusPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, Ios6.pt(this@LinkDashboardActivity, 4), 0, Ios6.pt(this@LinkDashboardActivity, 8))
        }
        deviceSpinner = Spinner(this)

        val refreshDevicesBtn = Button(this).apply {
            text = "Refresh Paired Bluetooth Devices"
            setOnClickListener { loadBondedDevices() }
        }
        val connectBtn = Button(this).apply {
            text = "Connect to Selected Flip 4"
            setOnClickListener {
                val idx = deviceSpinner.selectedItemPosition
                if (idx in bondedList.indices) {
                    val dev = bondedList[idx]
                    val i = Intent(this@LinkDashboardActivity, BtLinkService::class.java).apply {
                        action = BtLinkService.ACTION_CONNECT
                        putExtra(BtLinkService.EXTRA_DEVICE_ADDRESS, dev.address)
                    }
                    ContextCompat.startForegroundService(this@LinkDashboardActivity, i)
                } else {
                    Toast.makeText(this@LinkDashboardActivity, "Pair Flip 4 in Bluetooth settings first", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val disconnectBtn = Button(this).apply {
            text = "Disconnect"
            setOnClickListener {
                startService(Intent(this@LinkDashboardActivity, BtLinkService::class.java).apply {
                    action = BtLinkService.ACTION_DISCONNECT
                })
            }
        }
        val panBtn = Button(this).apply {
            text = "Enable Flip 4 BT PAN + Open BT Settings"
            setOnClickListener {
                try {
                    bridgeClient.service?.setPanTetheringEnabled(true)
                } catch (_: RemoteException) {
                }
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            }
        }
        val wifiBtn = Button(this).apply {
            text = "Connect to Wi-Fi Fast-Path"
            setOnClickListener {
                val conn = try { bridgeClient.service?.isConnected == true } catch (_: RemoteException) { false }
                if (!conn) {
                    Toast.makeText(this@LinkDashboardActivity, "Connect to Flip 4 first", Toast.LENGTH_SHORT).show()
                } else {
                    startService(Intent(this@LinkDashboardActivity, BtLinkService::class.java).apply {
                        action = BtLinkService.ACTION_WIFI_CONNECT
                    })
                    Toast.makeText(this@LinkDashboardActivity, "Requesting Wi-Fi — approve the connect prompt", Toast.LENGTH_LONG).show()
                }
            }
        }
        val vpnBtn = Button(this).apply {
            text = "Toggle VPN-over-Bluetooth Data Tunnel"
            setOnClickListener { toggleVpnTunnel() }
        }
        val openPhoneBtn = Button(this).apply {
            text = "Open Flip4 Phone"
            setOnClickListener { launchExternalApp(BridgeConstants.PKG_S26_PHONE) }
        }
        val openMsgsBtn = Button(this).apply {
            text = "Open Flip4 Messages"
            setOnClickListener { launchExternalApp(BridgeConstants.PKG_S26_MESSAGES) }
        }

        listOf(
            statusPanel, deviceSpinner, refreshDevicesBtn, connectBtn, disconnectBtn,
            panBtn, wifiBtn, vpnBtn, openPhoneBtn, openMsgsBtn
        ).forEach { root.addView(it) }

        setContentView(scroll)
        com.flip4bridge.shared.ui.Ios6Style.apply(this)

        requestNeededPermissions()
        startService(Intent(this, BtLinkService::class.java))  // bare start: no FGS promotion (see BtLinkService.promoteToForeground)

        bridgeClient = BridgeServiceClient(this, callback, object : BridgeServiceClient.Listener {
            override fun onServiceBound(service: IFlip4Bridge) {
                renderStatus()
            }
            override fun onServiceDisconnected() {
                renderStatus()
            }
        })
        bridgeClient.bind()
        loadBondedDevices()
    }

    private fun toggleVpnTunnel() {
        val svc = bridgeClient.service ?: return
        val currentlyOn = try { svc.isVpnTunnelEnabled } catch (_: RemoteException) { false }
        if (currentlyOn) {
            try { svc.setVpnTunnelEnabled(false) } catch (_: RemoteException) {}
        } else {
            val prep = VpnService.prepare(this)
            if (prep != null) {
                vpnConsentLauncher.launch(prep)
            } else {
                try { svc.setVpnTunnelEnabled(true) } catch (_: RemoteException) {}
            }
        }
        renderStatus()
    }

    private fun launchExternalApp(pkg: String) {
        val launch = packageManager.getLaunchIntentForPackage(pkg)
        if (launch != null) {
            startActivity(launch)
        } else {
            Toast.makeText(this, "Install $pkg APK first", Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadBondedDevices() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return
        bondedList = adapter.bondedDevices?.toList().orEmpty()
        val labels = bondedList.map { "${it.name ?: "Unnamed"} (${it.address})" }
        deviceSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
    }

    // ---------------------------------------------------------------- status dashboard

    private val cGreen = 0xFF34C759.toInt()
    private val cRed = 0xFFD0021B.toInt()
    private val cAmber = 0xFFFF9500.toInt()

    private fun renderStatus() {
        if (!::statusPanel.isInitialized) return
        val svc = bridgeClient.service
        val conn = try { svc?.isConnected == true } catch (_: RemoteException) { false }
        val name = try { svc?.connectedDeviceName ?: "" } catch (_: RemoteException) { "" }
        val statusJson = try { svc?.lastStatusJson ?: "{}" } catch (_: RemoteException) { "{}" }
        val vpnOn = try { svc?.isVpnTunnelEnabled == true } catch (_: RemoteException) { false }
        val s = try { JSONObject(statusJson) } catch (_: Throwable) { JSONObject() }

        statusPanel.removeAllViews()
        statusPanel.addView(headerBlock(conn, name.ifBlank { "TCL Flip 4" }))

        val card = cardContainer()
        when {
            conn && s.length() > 0 -> {
                card.addView(signalRow(s.optInt("signal", -1)))
                card.addView(divider())
                val operator = s.optString("operator", "")
                card.addView(valueRow("Carrier", operator.ifBlank { "Unknown" },
                    if (operator.isNotBlank()) cGreen else Ios6.GREY_TEXT))
                card.addView(divider())
                val voice = s.optString("voiceState", "")
                card.addView(valueRow("Voice", prettyState(voice), stateColor(voice)))
                card.addView(divider())
                val data = s.optString("dataState", "")
                card.addView(valueRow("Mobile Data", prettyState(data), stateColor(data)))
                card.addView(divider())
                val sim = s.optBoolean("iccPresent", false)
                card.addView(valueRow("SIM", if (sim) "Ready" else "Not detected", if (sim) cGreen else cRed))
                card.addView(divider())
                card.addView(valueRow("Data Tunnel", if (vpnOn) "Active" else "Off",
                    if (vpnOn) cGreen else Ios6.GREY_TEXT))
            }
            conn -> {
                card.addView(messageRow("Connected — waiting for cellular status from the Flip 4…"))
                card.addView(divider())
                card.addView(valueRow("Data Tunnel", if (vpnOn) "Active" else "Off",
                    if (vpnOn) cGreen else Ios6.GREY_TEXT))
            }
            else -> {
                card.addView(messageRow("Not connected. Choose your Flip 4 below and tap Connect."))
            }
        }
        statusPanel.addView(card)
    }

    private fun headerBlock(conn: Boolean, name: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pt(4), 0, pt(4), pt(8))
        }
        row.addView(dotView(if (conn) cGreen else cRed, 14))
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pt(9), 0, 0, 0)
        }
        texts.addView(Ios6.text(this, if (conn) "Flip 4 Connected" else "Flip 4 Disconnected", 20, Ios6.primaryText(this), Ios6.bold(this)))
        texts.addView(Ios6.text(this, if (conn) name else "Bluetooth bridge offline", 13, Ios6.GREY_TEXT, Ios6.medium(this)))
        row.addView(texts)
        return row
    }

    private fun cardContainer(): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Ios6.cardBg(this@LinkDashboardActivity))
                cornerRadius = pt(10).toFloat()
                setStroke(Ios6.dp(this@LinkDashboardActivity, 1), Ios6.cardStroke(this@LinkDashboardActivity))
            }
        }
        c.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = pt(8) }
        return c
    }

    private fun rowBase(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = pt(40)
        setPadding(pt(12), pt(7), pt(12), pt(7))
    }

    private fun spacer() = View(this).also { it.layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }

    private fun valueRow(label: String, value: String, dotColor: Int): View {
        val row = rowBase()
        row.addView(Ios6.text(this, label, 16, Ios6.primaryText(this), Ios6.medium(this)))
        row.addView(spacer())
        row.addView(dotView(dotColor, 10))
        row.addView(Ios6.text(this, value, 16, Ios6.GREY_TEXT, Ios6.medium(this)).apply {
            setPadding(pt(6), 0, 0, 0)
        })
        return row
    }

    private fun signalRow(level: Int): View {
        val row = rowBase()
        row.addView(Ios6.text(this, "Signal", 16, Ios6.primaryText(this), Ios6.medium(this)))
        row.addView(spacer())
        row.addView(signalBars(level))
        row.addView(Ios6.text(this, signalWord(level), 16, Ios6.GREY_TEXT, Ios6.medium(this)).apply {
            setPadding(pt(8), 0, 0, 0)
        })
        return row
    }

    private fun messageRow(msg: String): View {
        val row = rowBase()
        row.addView(Ios6.text(this, msg, 14, Ios6.GREY_TEXT, Ios6.medium(this)))
        return row
    }

    private fun divider(): View = Ios6.divider(this, 12)

    private fun pt(points: Int): Int = Ios6.pt(this, points)

    private fun dotView(color: Int, points: Int): View {
        val v = View(this)
        v.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
        val size = pt(points)
        v.layoutParams = LinearLayout.LayoutParams(size, size)
        return v
    }

    private fun signalBars(level: Int): View {
        val bars = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        val n = 5
        val lv = level.coerceIn(0, n)
        for (i in 0 until n) {
            val bar = View(this)
            bar.background = GradientDrawable().apply {
                setColor(if (i < lv) Ios6.primaryText(this@LinkDashboardActivity) else if (Ios6.night(this@LinkDashboardActivity)) 0xFF48484A.toInt() else 0xFFC9C9CE.toInt())
                cornerRadius = Ios6.dp(this@LinkDashboardActivity, 1).toFloat()
            }
            val lp = LinearLayout.LayoutParams(pt(4), pt(5 + i * 2))
            lp.leftMargin = Ios6.dp(this, 2)
            bars.addView(bar, lp)
        }
        return bars
    }

    private fun signalWord(level: Int): String = when {
        level < 0 -> "—"
        level == 0 -> "No service"
        level == 1 -> "Weak"
        level == 2 -> "Fair"
        level == 3 -> "Good"
        else -> "Excellent"
    }

    private fun prettyState(state: String): String = when {
        state.isBlank() -> "Unknown"
        state.equals("registered", true) -> "Registered"
        else -> state.replaceFirstChar { it.uppercase() }
    }

    private fun stateColor(state: String): Int = when {
        state.equals("registered", true) -> cGreen
        state.equals("searching", true) || state.equals("registering", true) -> cAmber
        state.isBlank() -> Ios6.GREY_TEXT
        else -> cRed
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_CONNECT
            perms += Manifest.permission.BLUETOOTH_SCAN
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 200)
        }
    }

    override fun onDestroy() {
        bridgeClient.unbind()
        super.onDestroy()
    }
}
