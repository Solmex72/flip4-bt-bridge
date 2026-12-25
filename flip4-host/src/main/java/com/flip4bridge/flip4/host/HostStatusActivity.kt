package com.flip4bridge.flip4.host

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

/**
 * Minimal Flip 4 keypad-friendly status screen for starting the bridge service
 * and checking root daemon connectivity.
 */
class HostStatusActivity : AppCompatActivity() {
    private val exec = Executors.newSingleThreadExecutor()
    private lateinit var statusView: TextView

    private val requiredPerms = arrayOf(
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.CALL_PHONE,
        Manifest.permission.ANSWER_PHONE_CALLS,
        Manifest.permission.SEND_SMS,
        Manifest.permission.RECEIVE_SMS,
        Manifest.permission.READ_SMS,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }

        statusView = TextView(this).apply {
            textSize = 15f
            text = "Flip4 Cellular Bridge Host\nChecking status..."
        }
        val startBtn = Button(this).apply {
            text = "Start / Restart Bridge Service"
            setOnClickListener {
                ContextCompat.startForegroundService(
                    this@HostStatusActivity,
                    Intent(this@HostStatusActivity, BridgeHostService::class.java)
                )
                refreshStatus()
            }
        }
        val discoverBtn = Button(this).apply {
            text = "Make Bluetooth Discoverable (120s)"
            setOnClickListener {
                @Suppress("DEPRECATION")
                val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                    putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
                }
                startActivity(intent)
            }
        }
        val panBtn = Button(this).apply {
            text = "Enable BT PAN Tethering (Root)"
            setOnClickListener {
                exec.submit {
                    val res = RootDaemonClient().setBluetoothPan(true)
                    runOnUiThread { statusView.text = "BT PAN result:\n$res" }
                }
            }
        }

        root.addView(statusView)
        root.addView(startBtn)
        root.addView(discoverBtn)
        root.addView(panBtn)
        setContentView(root)

        requestMissingPermissions()
        ContextCompat.startForegroundService(this, Intent(this, BridgeHostService::class.java))
        refreshStatus()
    }

    private fun refreshStatus() {
        exec.submit {
            val rootOk = RootDaemonClient().ping()
            val svcActive = BridgeHostService.instance != null
            runOnUiThread {
                statusView.text = buildString {
                    appendLine("Flip4 Bridge Host")
                    appendLine("Service Running: $svcActive")
                    appendLine("Root Daemon (uid=0): $rootOk")
                    appendLine("Run scripts/deploy-flip4.ps1 over ADB if Root Daemon is false.")
                }
            }
        }
    }

    private fun requestMissingPermissions() {
        val missing = requiredPerms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 101)
        }
    }

    override fun onDestroy() {
        exec.shutdownNow()
        super.onDestroy()
    }
}
