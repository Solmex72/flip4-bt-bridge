package com.flip4bridge.s26.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.flip4bridge.shared.contacts.AndroidContacts
import com.flip4bridge.shared.ui.Ios6
import com.flip4bridge.shared.ui.Ios6.Icon

/**
 * iOS 6 in-call screen: name and timer in a dark glass bar, the 2×3 button panel
 * (mute, keypad, speaker / add call, FaceTime, contacts) and a red End button.
 * Incoming calls show Decline / Answer instead of End.
 */
class InCallActivity : AppCompatActivity() {
    private lateinit var nameView: TextView
    private lateinit var statusView: TextView
    private lateinit var panel: View
    private lateinit var endBar: View
    private lateinit var ringBar: View
    private lateinit var muteBtn: View
    private lateinit var speakerBtn: View
    private var dtmfPad: View? = null
    private val dtmfDigits = StringBuilder()
    private var keypadOpen = false
    private var routeOverlay: View? = null

    private var activeSince = 0L
    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            renderStatus()
            ticker.postDelayed(this, 1000)
        }
    }

    private val refreshReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            renderCallState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ios6.edgeToEdge(this, false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF2B323C.toInt(), 0xFF14181D.toInt(), 0xFF050607.toInt()))
        }

        // Top: name + status on a dark glass bar.
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xE6303A47.toInt(), 0xE6141A22.toInt()))
            val p = Ios6.pt(this@InCallActivity, 10)
            setPadding(p, p, p, Ios6.pt(this@InCallActivity, 14))
        }
        nameView = Ios6.text(this, "", 28, Color.WHITE, Ios6.bold(this)).apply {
            gravity = Gravity.CENTER
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(Ios6.dp(this@InCallActivity, 1).toFloat(), 0f, -Ios6.dp(this@InCallActivity, 1).toFloat(), Color.BLACK)
        }
        statusView = Ios6.text(this, "", 16, 0xFFC7CCD3.toInt(), Ios6.bold(this)).apply {
            gravity = Gravity.CENTER
            setPadding(0, Ios6.pt(this@InCallActivity, 6), 0, 0)
        }
        top.addView(nameView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        top.addView(statusView)
        root.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Middle: the six-button panel.
        val middle = FrameLayout(this)
        panel = buildPanel()
        val m = Ios6.pt(this, 18)
        middle.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ios6.pt(this, 190), Gravity.CENTER).apply {
            leftMargin = m; rightMargin = m
        })
        val pad = buildDtmfPad().apply { visibility = View.GONE }
        dtmfPad = pad
        middle.addView(pad, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            leftMargin = m; rightMargin = m
            topMargin = Ios6.pt(this@InCallActivity, 6); bottomMargin = Ios6.pt(this@InCallActivity, 6)
        })
        root.addView(middle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Bottom: End, or Decline/Answer while ringing.
        val bottom = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xCC1E242C.toInt(), 0xF0080A0D.toInt()))
        }
        endBar = bigButton("End", Icon.HANDSET, 0xFFF0544C.toInt(), 0xFFB3140E.toInt(), 0xFF6E0B08.toInt()) {
            startAction(CallAudioSessionService.ACTION_HANGUP)
            finish()
        }
        ringBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(bigButton("Decline", 0, 0xFFF0544C.toInt(), 0xFFB3140E.toInt(), 0xFF6E0B08.toInt()) {
                startAction(CallAudioSessionService.ACTION_HANGUP)
                finish()
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { rightMargin = Ios6.pt(this@InCallActivity, 8) })
            addView(bigButton("Answer", 0, 0xFF6BD55B.toInt(), 0xFF2E9A1F.toInt(), 0xFF1E6614.toInt()) {
                startAction(CallAudioSessionService.ACTION_ANSWER)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        val bp = Ios6.pt(this, 18)
        bottom.addView(endBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ios6.pt(this, 50)).apply {
            leftMargin = bp; rightMargin = bp; topMargin = Ios6.pt(this@InCallActivity, 14); bottomMargin = Ios6.pt(this@InCallActivity, 14)
        })
        bottom.addView(ringBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ios6.pt(this, 50)).apply {
            leftMargin = bp; rightMargin = bp; topMargin = Ios6.pt(this@InCallActivity, 14); bottomMargin = Ios6.pt(this@InCallActivity, 14)
        })
        root.addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        setContentView(root)
        val topPad = top.paddingTop
        root.setOnApplyWindowInsetsListener { _, ins ->
            top.setPadding(top.paddingLeft, topPad + Ios6.topInset(ins), top.paddingRight, top.paddingBottom)
            bottom.setPadding(0, 0, 0, Ios6.bottomInset(ins, false))
            android.view.WindowInsets.CONSUMED
        }
        startServiceFromIncomingNotification(intent)
        renderCallState()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        startServiceFromIncomingNotification(intent)
        renderCallState()
    }

    /**
     * When the incoming-call notification's full-screen intent launches us, the background
     * receiver has NOT started the call service (Android 12+ forbids a background foreground-
     * service start). Now that we are a foreground activity we can start it legally, carrying
     * the call payload through so the service binds to the bridge and rings via Telecom.
     */
    private fun startServiceFromIncomingNotification(intent: Intent?) {
        val payload = intent?.getStringExtra("payload") ?: return
        val svc = Intent(this, CallAudioSessionService::class.java).apply {
            action = CallAudioSessionService.ACTION_CALL_EVENT
            putExtra("payload", payload)
        }
        ContextCompat.startForegroundService(this, svc)
        getSystemService(android.app.NotificationManager::class.java)
            ?.cancel(IncomingCallReceiver.NOTIF_ID)
        // Consume it so a later recreate/onNewIntent doesn't re-fire the start.
        intent.removeExtra("payload")

        // Answer button on the notification launched us with this flag: accept the call now that
        // the service is up (it queues the answer if the bridge is still binding).
        if (intent.getStringExtra("notif_action") == "answer") {
            intent.removeExtra("notif_action")
            startAction(CallAudioSessionService.ACTION_ANSWER)
        }
    }

    private fun buildPanel(): View {
        val s = Math.max(1, Ios6.dp(this, 1))
        val p = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0x59FFFFFF)
                cornerRadius = Ios6.pt(this@InCallActivity, 10).toFloat()
                setStroke(s, 0x80FFFFFF.toInt())
            }
            clipToOutline = true
        }
        fun rowOf(vararg cells: View): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            cells.forEachIndexed { i, v ->
                if (i > 0) addView(View(this@InCallActivity).apply { setBackgroundColor(0x80FFFFFF.toInt()) }, LinearLayout.LayoutParams(s, ViewGroup.LayoutParams.MATCH_PARENT))
                addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            }
        }
        muteBtn = panelButton("mute", Icon.MIC, true) {
            val i = Intent(this, CallAudioSessionService::class.java).apply {
                action = CallAudioSessionService.ACTION_SET_MUTE
                putExtra("muted", !CallAudioSessionService.isMuted)
            }
            ContextCompat.startForegroundService(this, i)
        }
        speakerBtn = panelButton("speaker", Icon.SPEAKER, true) {
            val i = Intent(this, CallAudioSessionService::class.java).apply {
                action = CallAudioSessionService.ACTION_SET_SPEAKER
                putExtra("enabled", !CallAudioSessionService.isSpeakerOn)
            }
            ContextCompat.startForegroundService(this, i)
        }
        val keypad = panelButton("keypad", Icon.KEYPAD, true) { toggleKeypad(true) }
        // Not supported over the bridge yet: shown greyed like iOS does for unavailable actions.
        val add = panelButton("add call", Icon.PLUS, false) {}
        // Replaces the (unsupported) FaceTime slot: pick which device carries the call's
        // audio + mic — the phone, speaker, or a connected Bluetooth headset (e.g. Meta glasses).
        val audioRoute = panelButton("audio", Icon.BLUETOOTH, true) { showAudioRoutePicker() }
        val contacts = panelButton("contacts", Icon.BOOK, true) {
            startActivity(Intent(Intent.ACTION_VIEW, android.provider.ContactsContract.Contacts.CONTENT_URI))
        }
        p.addView(rowOf(muteBtn, keypad, speakerBtn), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        p.addView(View(this).apply { setBackgroundColor(0x80FFFFFF.toInt()) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, s))
        p.addView(rowOf(add, audioRoute, contacts), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return p
    }

    // ---------- in-call audio route picker ----------

    private data class RouteOption(val id: Int, val label: String)

    /** Devices the call's audio + mic can be routed to, from the system's communication list. */
    private fun audioRouteOptions(): List<RouteOption> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return emptyList()
        val am = getSystemService(AudioManager::class.java)
        val out = ArrayList<RouteOption>()
        val seen = HashSet<String>()
        for (d in am.availableCommunicationDevices) {
            val label = when (d.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Phone"
                AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET -> "Headphones"
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_HEARING_AID ->
                    d.productName?.toString()?.trim()?.takeUnless { it.isBlank() } ?: "Bluetooth"
                else -> null
            } ?: continue
            if (seen.add(label)) out.add(RouteOption(d.id, label))
        }
        return out
    }

    /** iOS-style action sheet to move the call's audio + mic between the phone and BT headsets. */
    private fun showAudioRoutePicker() {
        if (routeOverlay != null) return
        val options = audioRouteOptions()
        if (options.isEmpty()) return

        val scrim = FrameLayout(this).apply {
            setBackgroundColor(0x99000000.toInt())
            isClickable = true
            setOnClickListener { dismissAudioRoutePicker() }
        }
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pd = Ios6.pt(this@InCallActivity, 12)
            setPadding(pd, pd, pd, pd)
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xF23A4150.toInt(), 0xF21B2029.toInt())).apply {
                cornerRadius = Ios6.pt(this@InCallActivity, 14).toFloat()
                setStroke(Math.max(1, Ios6.dp(this@InCallActivity, 1)), 0x66FFFFFF)
            }
            isClickable = true   // swallow taps so they don't reach the scrim
        }
        sheet.addView(Ios6.text(this, "Audio", 13, 0xFFB8BDC4.toInt(), Ios6.bold(this)).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, Ios6.pt(this@InCallActivity, 8))
        })
        val curLabel = CallAudioSessionService.activeRouteLabel
        val curId = CallAudioSessionService.selectedCommDeviceId
        for (opt in options) {
            val selected = if (curId != -1) opt.id == curId else opt.label == curLabel
            sheet.addView(routeRow(opt.label, selected, Ios6.pt(this, 6)) {
                val i = Intent(this, CallAudioSessionService::class.java).apply {
                    action = CallAudioSessionService.ACTION_SET_AUDIO_DEVICE
                    putExtra(CallAudioSessionService.EXTRA_DEVICE_ID, opt.id)
                }
                ContextCompat.startForegroundService(this, i)
                dismissAudioRoutePicker()
            })
        }
        sheet.addView(routeRow("Cancel", false, Ios6.pt(this, 12)) { dismissAudioRoutePicker() })

        scrim.addView(sheet, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            val m = Ios6.pt(this@InCallActivity, 14)
            leftMargin = m; rightMargin = m; bottomMargin = Ios6.pt(this@InCallActivity, 24)
        })
        routeOverlay = scrim
        addContentView(scrim, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun dismissAudioRoutePicker() {
        routeOverlay?.let { (it.parent as? ViewGroup)?.removeView(it) }
        routeOverlay = null
    }

    private fun routeRow(label: String, selected: Boolean, topMargin: Int, onClick: () -> Unit): View {
        val top = if (selected) 0xFF8FC2FF.toInt() else 0x40FFFFFF
        val bot = if (selected) 0xFF3C82E6.toInt() else 0x1FFFFFFF
        val row = Ios6.text(this, label, 17, Color.WHITE, Ios6.bold(this)).apply {
            gravity = Gravity.CENTER
            val vp = Ios6.pt(this@InCallActivity, 13)
            setPadding(0, vp, 0, vp)
            isClickable = true
            background = Ios6.pressable(
                Ios6.glossy(this@InCallActivity, top, bot, 0x66FFFFFF, 10f),
                Ios6.glossy(this@InCallActivity, bot, bot, 0x66FFFFFF, 10f))
            setShadowLayer(Ios6.dp(this@InCallActivity, 1).toFloat(), 0f,
                -Ios6.dp(this@InCallActivity, 1).toFloat(), 0x99000000.toInt())
            setOnClickListener { onClick() }
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = topMargin
        row.layoutParams = lp
        return row
    }

    // ---------- in-call keypad (DTMF) ----------

    /** Shows/hides the dial pad that passes DTMF tones through to the Flip 4 during a call. */
    private fun toggleKeypad(open: Boolean) {
        keypadOpen = open
        if (!open) dtmfDigits.setLength(0)
        renderCallState()
    }

    private fun pressDtmf(digit: String) {
        dtmfDigits.append(digit)
        nameView.text = dtmfDigits.toString()
        val i = Intent(this, CallAudioSessionService::class.java).apply {
            action = CallAudioSessionService.ACTION_SEND_DTMF
            putExtra(CallAudioSessionService.EXTRA_DTMF_DIGIT, digit)
        }
        ContextCompat.startForegroundService(this, i)
    }

    private fun buildDtmfPad(): View {
        val pad = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rows = arrayOf(
            arrayOf("1" to "", "2" to "ABC", "3" to "DEF"),
            arrayOf("4" to "GHI", "5" to "JKL", "6" to "MNO"),
            arrayOf("7" to "PQRS", "8" to "TUV", "9" to "WXYZ"),
            arrayOf("*" to "", "0" to "+", "#" to "")
        )
        val gap = Ios6.pt(this, 6)
        for (row in rows) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.forEachIndexed { i, (digit, letters) ->
                r.addView(dtmfKey(digit, letters), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (i > 0) leftMargin = gap
                })
            }
            pad.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = gap })
        }
        val hide = Ios6.text(this, "Hide", 17, Color.WHITE, Ios6.bold(this)).apply {
            gravity = Gravity.CENTER
            background = dtmfKeyBg()
            isClickable = true
            setShadowLayer(Ios6.dp(this@InCallActivity, 1).toFloat(), 0f, -Ios6.dp(this@InCallActivity, 1).toFloat(), 0x99000000.toInt())
            setOnClickListener { toggleKeypad(false) }
        }
        pad.addView(hide, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ios6.pt(this, 44)).apply {
            topMargin = Ios6.pt(this@InCallActivity, 10)
        })
        return pad
    }

    private fun dtmfKey(digit: String, letters: String): View {
        val k = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = dtmfKeyBg()
            isClickable = true
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                pressDtmf(digit)
            }
        }
        k.addView(Ios6.text(this, digit, if (digit == "*") 34f else 30f, Color.WHITE, Ios6.light(this)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setShadowLayer(Ios6.dp(this@InCallActivity, 1).toFloat(), 0f, -Ios6.dp(this@InCallActivity, 1).toFloat(), 0xCC000000.toInt())
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (letters.isNotEmpty()) {
            k.addView(Ios6.text(this, letters, 10, 0xFFB8BDC4.toInt(), Ios6.bold(this)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                letterSpacing = 0.12f
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        return k
    }

    private fun dtmfKeyBg(): android.graphics.drawable.Drawable {
        val s = Math.max(1, Ios6.dp(this, 1))
        fun face(top: Int, bottom: Int) = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, bottom)).apply {
            cornerRadius = Ios6.pt(this@InCallActivity, 8).toFloat()
            setStroke(s, 0x66FFFFFF)
        }
        return Ios6.pressable(face(0x40FFFFFF, 0x1FFFFFFF), face(0xB3FFFFFF.toInt(), 0x80FFFFFF.toInt()))
    }

    private fun panelButton(label: String, icon: Int, enabled: Boolean, onClick: () -> Unit): View {
        val color = if (enabled) Color.WHITE else 0x80FFFFFF.toInt()
        val b = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isEnabled = enabled
            if (enabled) setOnClickListener { onClick() }
        }
        b.addView(View(this).apply { background = Icon(icon, color, 0) }, LinearLayout.LayoutParams(Ios6.pt(this, 34), Ios6.pt(this, 34)))
        b.addView(Ios6.text(this, label, 12, color, Ios6.bold(this)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, Ios6.pt(this@InCallActivity, 6), 0, 0)
            setShadowLayer(Ios6.dp(this@InCallActivity, 1).toFloat(), 0f, -Ios6.dp(this@InCallActivity, 1).toFloat(), 0x99000000.toInt())
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return b
    }

    private fun setToggled(v: View, on: Boolean) {
        v.background = if (on) GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xFF8FC2FF.toInt(), 0xFF3C82E6.toInt())) else null
    }

    private fun bigButton(label: String, icon: Int, top: Int, bottom: Int, border: Int, onClick: () -> Unit): View {
        val b = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val normal = Ios6.glossy(this@InCallActivity, top, bottom, border, 8f)
            val pressed = Ios6.glossy(this@InCallActivity, bottom, bottom, border, 8f)
            background = Ios6.pressable(normal, pressed)
            setOnClickListener { onClick() }
        }
        if (icon != 0) b.addView(View(this).apply { background = Icon(icon, Color.WHITE, 0) },
            LinearLayout.LayoutParams(Ios6.pt(this, 24), Ios6.pt(this, 24)).apply { rightMargin = Ios6.pt(this@InCallActivity, 8) })
        b.addView(Ios6.text(this, label, 20, Color.WHITE, Ios6.bold(this)).apply {
            setShadowLayer(Ios6.dp(this@InCallActivity, 1).toFloat(), 0f, -Ios6.dp(this@InCallActivity, 1).toFloat(), 0x99000000.toInt())
        })
        return b
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        when {
            routeOverlay != null -> dismissAudioRoutePicker()
            keypadOpen -> toggleKeypad(false)
            else -> super.onBackPressed()
        }
    }

    override fun onResume() {
        super.onResume()
        val f = IntentFilter("com.flip4bridge.s26.phone.UI_REFRESH")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(refreshReceiver, f, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(refreshReceiver, f)
        }
        renderCallState()
        ticker.post(tick)
    }

    override fun onPause() {
        try { unregisterReceiver(refreshReceiver) } catch (_: Throwable) {}
        ticker.removeCallbacks(tick)
        super.onPause()
    }

    private fun startAction(actionName: String) {
        val i = Intent(this, CallAudioSessionService::class.java).apply { action = actionName }
        ContextCompat.startForegroundService(this, i)
    }

    private fun renderStatus() {
        val state = CallAudioSessionService.currentState
        statusView.text = when (state) {
            "RINGING" -> "incoming call via Flip 4"
            "DIALING" -> "calling…"
            "CONNECTING" -> "connecting…"
            "ACTIVE" -> {
                if (activeSince == 0L) activeSince = SystemClock.elapsedRealtime()
                val s = (SystemClock.elapsedRealtime() - activeSince) / 1000
                if (s >= 3600) String.format("%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
                else String.format("%d:%02d", s / 60, s % 60)
            }
            else -> "call ended"
        }
    }

    private fun renderCallState() {
        val state = CallAudioSessionService.currentState
        val num = CallAudioSessionService.currentNumber
        val ringing = state == "RINGING"
        if (ringing) keypadOpen = false       // never keep the dial pad up over a ringing call
        // While the keypad is open the name area shows the digits being dialled instead.
        if (!keypadOpen) nameView.text = if (num.isBlank()) "Unknown" else AndroidContacts.displayName(this, num)
        ringBar.visibility = if (ringing) View.VISIBLE else View.GONE
        endBar.visibility = if (ringing) View.GONE else View.VISIBLE
        panel.visibility = if (ringing || keypadOpen) View.INVISIBLE else View.VISIBLE
        dtmfPad?.visibility = if (keypadOpen) View.VISIBLE else View.GONE
        setToggled(muteBtn, CallAudioSessionService.isMuted)
        setToggled(speakerBtn, CallAudioSessionService.isSpeakerOn)
        renderStatus()
        if (state == "DISCONNECTED" || state == "IDLE") {
            finish()
        }
    }
}
