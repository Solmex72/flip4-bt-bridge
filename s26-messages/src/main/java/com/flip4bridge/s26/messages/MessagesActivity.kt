package com.flip4bridge.s26.messages

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.RemoteException
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.flip4bridge.shared.contacts.AndroidContacts
import com.flip4bridge.shared.ipc.BridgeServiceClient
import com.flip4bridge.shared.ipc.IFlip4Bridge
import com.flip4bridge.shared.ipc.IFlip4BridgeCallback
import com.flip4bridge.shared.ui.Ios6
import com.flip4bridge.shared.ui.Ios6.Icon
import org.json.JSONObject
import java.text.DateFormat
import java.util.Calendar
import java.util.Locale

/**
 * iOS 6 Messages conversation list. Names come from the S26+'s Android contacts (canonical);
 * the messages themselves come from the Flip 4.
 */
class MessagesActivity : AppCompatActivity() {
    private lateinit var banner: TextView
    private lateinit var pullLayout: PullToSyncLayout
    private lateinit var listView: ListView
    private lateinit var emptyView: TextView
    private lateinit var defaultRow: TextView
    private var openRow: View? = null

    private lateinit var repo: LocalMessageRepository
    private lateinit var bridgeClient: BridgeServiceClient
    private val adapter = ThreadAdapter()

    private val roleLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refreshFooter() }

    private val callback = object : IFlip4BridgeCallback.Stub() {
        override fun onConnectionStateChanged(connected: Boolean, deviceName: String?, deviceAddress: String?) {
            runOnUiThread {
                updateHeader()
                if (connected) syncAll()
            }
        }
        override fun onStatusUpdated(statusJson: String?) = Unit
        override fun onSmsSync(smsListJson: String?) {
            if (!smsListJson.isNullOrBlank()) {
                repo.replaceAllFromSync(smsListJson)
            }
            runOnUiThread {
                refreshThreads()
                if (::pullLayout.isInitialized) pullLayout.setRefreshing(false)
            }
        }
        override fun onSmsIncoming(smsJson: String?) {
            if (smsJson.isNullOrBlank()) return
            val o = try { JSONObject(smsJson) } catch (_: Throwable) { return }
            repo.appendMessage(
                SmsEntry(
                    id = o.optLong("id", System.currentTimeMillis()),
                    address = o.optString("address"),
                    body = o.optString("body"),
                    date = o.optLong("date", System.currentTimeMillis()),
                    type = o.optInt("type", 1)
                )
            )
            runOnUiThread { refreshThreads() }
        }
        override fun onSmsSendResult(requestId: String?, success: Boolean, errorMessage: String?) = Unit
        // Android contacts are canonical; the Flip 4's contact list is not used for display.
        override fun onContactsSync(contactsJson: String?) = Unit
        override fun onCallLogSync(callLogJson: String?) = Unit
        override fun onCallStateChanged(callStateJson: String?) = Unit
        override fun onDownlinkPcmAudio(pcmBytes: ByteArray?) = Unit
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repo = LocalMessageRepository(this)
        Ios6.edgeToEdge(this, true)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ios6.windowBg(this@MessagesActivity))
        }
        val bar = Ios6.navBar(this, "Messages")
        Ios6.addBarIconButton(bar, Icon.COMPOSE, false) { openThread("") }
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        banner = Ios6.text(this, "", 13, Ios6.groupTitle(this), Ios6.bold(this)).apply {
            gravity = Gravity.CENTER
            background = if (Ios6.night(this@MessagesActivity))
                GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFF2A2A2C.toInt(), 0xFF161618.toInt()))
            else
                GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFFE2E6EC.toInt(), 0xFFCDD3DB.toInt()))
            setShadowLayer(Ios6.dp(this@MessagesActivity, 1).toFloat(), 0f, Ios6.dp(this@MessagesActivity, 1).toFloat(), Ios6.emboss(this@MessagesActivity))
            val p = Ios6.pt(this@MessagesActivity, 7)
            setPadding(p, p, p, p)
            setOnClickListener {
                packageManager.getLaunchIntentForPackage("com.flip4bridge.s26.link")?.let { startActivity(it) }
            }
        }
        root.addView(banner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        pullLayout = PullToSyncLayout(this)
        pullLayout.onRefresh = {
            val svc = if (::bridgeClient.isInitialized) bridgeClient.service else null
            val conn = try { svc?.isConnected == true } catch (_: RemoteException) { false }
            if (conn) {
                syncAll()
            } else {
                Toast.makeText(this, "Flip 4 not connected", Toast.LENGTH_SHORT).show()
                pullLayout.setRefreshing(false)
            }
        }
        listView = pullLayout.listView.apply {
            divider = ColorDrawable(Ios6.dividerColor(this@MessagesActivity))
            dividerHeight = maxOf(1, Ios6.dp(this@MessagesActivity, 1))
            selector = ColorDrawable(Color.TRANSPARENT)
            cacheColorHint = Ios6.cardBg(this@MessagesActivity)
            setBackgroundColor(Ios6.cardBg(this@MessagesActivity))
        }
        defaultRow = Ios6.text(this, "", 13, Ios6.DATE_BLUE, Ios6.bold(this)).apply {
            gravity = Gravity.CENTER
            minHeight = Ios6.pt(this@MessagesActivity, 44)
            setOnClickListener { requestDefaultSmsRole() }
        }
        listView.addFooterView(defaultRow, null, false)
        listView.adapter = adapter
        listView.setOnTouchListener(SwipeDeleteTouch())
        emptyView = Ios6.text(this, "No Messages", 17, 0xFF999999.toInt(), Ios6.bold(this)).apply { gravity = Gravity.CENTER }
        val listFrame = FrameLayout(this).apply {
            addView(pullLayout)
            addView(emptyView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ios6.pt(this@MessagesActivity, 200)))
        }
        root.addView(listFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        root.setOnApplyWindowInsetsListener { _, ins ->
            bar.setPadding(0, Ios6.topInset(ins), 0, 0)
            listView.setPadding(0, 0, 0, Ios6.bottomInset(ins, false))
            listView.clipToPadding = false
            android.view.WindowInsets.CONSUMED
        }

        intent?.data?.schemeSpecificPart?.let { target ->
            if (target.isNotBlank()) openThread(target)
        }

        requestPermissions()

        bridgeClient = BridgeServiceClient(this, callback, object : BridgeServiceClient.Listener {
            override fun onServiceBound(service: IFlip4Bridge) {
                updateHeader()
                syncAll()
            }
            override fun onServiceDisconnected() {
                updateHeader()
            }
        })
        bridgeClient.bind()
        updateHeader()
        refreshThreads()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.schemeSpecificPart?.let { if (it.isNotBlank()) openThread(it) }
    }

    override fun onResume() {
        super.onResume()
        AndroidContacts.invalidate()
        refreshThreads()
        refreshFooter()
    }

    private fun openThread(address: String) {
        startActivity(Intent(this, ChatThreadActivity::class.java).putExtra("address", address))
    }

    private fun syncAll() {
        try {
            bridgeClient.service?.requestSmsSync(150)
        } catch (_: RemoteException) {
        }
    }

    private fun refreshThreads() {
        openRow = null
        adapter.items = repo.getConversations()
        adapter.notifyDataSetChanged()
        emptyView.visibility = if (adapter.items.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun refreshFooter() {
        val rm = getSystemService(RoleManager::class.java)
        val held = rm?.isRoleHeld(RoleManager.ROLE_SMS) == true
        defaultRow.text = if (held) "Flip4 Messages is your default SMS app" else "Use as default SMS app ›"
        defaultRow.isEnabled = !held
        defaultRow.setTextColor(if (held) 0xFF999999.toInt() else Ios6.DATE_BLUE)
    }

    private fun updateHeader() {
        val svc = if (::bridgeClient.isInitialized) bridgeClient.service else null
        val conn = try { svc?.isConnected == true } catch (_: RemoteException) { false }
        banner.text = "Flip 4 not connected · Open Flip4 Link ›"
        banner.visibility = if (conn) View.GONE else View.VISIBLE
    }

    private inner class ThreadAdapter : BaseAdapter() {
        var items: List<SmsEntry> = emptyList()
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val m = items[position]
            val ctx = this@MessagesActivity
            val container = (convertView as? FrameLayout) ?: FrameLayout(ctx).apply {
                // Red "Delete" button revealed by swiping the row left (behind the content).
                addView(Ios6.text(ctx, "Delete", 15, Color.WHITE, Ios6.bold(ctx)).apply {
                    tag = "delete"
                    gravity = Gravity.CENTER
                    setShadowLayer(Ios6.dp(ctx, 1).toFloat(), 0f, -Ios6.dp(ctx, 1).toFloat(), 0x66000000)
                    background = Ios6.glossy(ctx, 0xFFF26D6D.toInt(), 0xFFD0211B.toInt(), 0xFF9E130E.toInt(), 0f)
                }, FrameLayout.LayoutParams(deleteW, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END))
                // The conversation content, slid left over the Delete button.
                addView(LinearLayout(ctx).apply {
                    tag = "content"
                    orientation = LinearLayout.VERTICAL
                    background = Ios6.rowBackground(ctx)
                    // Press highlight is driven manually from the touch listener (so a swiped-open
                    // row stays white), not mirrored from the ListView's own pressed state.
                    setPadding(Ios6.pt(ctx, 20), Ios6.pt(ctx, 7), Ios6.pt(ctx, 8), Ios6.pt(ctx, 8))
                    val top = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        isDuplicateParentStateEnabled = true
                    }
                    top.addView(Ios6.text(ctx, "", 17, Ios6.primaryText(ctx), Ios6.bold(ctx)).apply {
                        tag = "name"; setSingleLine(true); ellipsize = TextUtils.TruncateAt.END
                        setTextColor(Ios6.rowText(Ios6.primaryText(ctx))); isDuplicateParentStateEnabled = true
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    top.addView(Ios6.text(ctx, "", 14, Ios6.DATE_BLUE, Ios6.bold(ctx)).apply {
                        tag = "date"; setTextColor(Ios6.rowText(Ios6.DATE_BLUE)); isDuplicateParentStateEnabled = true
                        setPadding(Ios6.pt(ctx, 6), 0, Ios6.pt(ctx, 4), 0)
                    })
                    top.addView(Ios6.text(ctx, "›", 22, 0xFF8E8E93.toInt(), Ios6.medium(ctx)).apply {
                        setTextColor(Ios6.rowText(0xFF8E8E93.toInt())); isDuplicateParentStateEnabled = true
                    })
                    addView(top)
                    addView(Ios6.text(ctx, "", 14, 0xFF7F7F7F.toInt(), Ios6.medium(ctx)).apply {
                        tag = "preview"; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                        setTextColor(Ios6.rowText(0xFF7F7F7F.toInt())); isDuplicateParentStateEnabled = true
                        setLineSpacing(Ios6.dp(ctx, 2).toFloat(), 1f)
                        setPadding(0, Ios6.pt(ctx, 3), Ios6.pt(ctx, 14), 0)
                    })
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            val content = container.findViewWithTag<LinearLayout>("content")
            content.animate().cancel()
            content.translationX = 0f
            content.isPressed = false
            if (openRow === content) openRow = null
            content.findViewWithTag<TextView>("name").text = repo.resolveName(m.address)
            content.findViewWithTag<TextView>("date").text = shortDate(m.date)
            content.findViewWithTag<TextView>("preview").text = m.body
            // The Delete button must NOT be clickable: if it were, it would steal the DOWN
            // from the swipe gesture (it sits, hidden, under the right edge of every row).
            return container
        }
    }

    private val deleteW get() = Ios6.pt(this, 74)

    /** iOS-style swipe-left-to-reveal-Delete on the conversation list. */
    private inner class SwipeDeleteTouch : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var swiping = false
        private var swallow = false
        private var base = 0f
        private var content: View? = null
        private val slop = android.view.ViewConfiguration.get(this@MessagesActivity).scaledTouchSlop

        override fun onTouch(v: View, ev: android.view.MotionEvent): Boolean {
            val lv = listView
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = ev.x; downY = ev.y; swiping = false; swallow = false
                    content = rowContentAt(ev.x, ev.y)
                    val touched = content
                    // Decide from the row's ACTUAL slid-open state, never a stale openRow reference:
                    // a row under the finger that is slid open either gets deleted (finger on the
                    // Delete area) or closed (finger on its content).
                    if (touched != null && touched.translationX != 0f) {
                        if (ev.x >= lv.width - deleteW) {
                            val pos = lv.getPositionForView(touched)
                            adapter.items.getOrNull(pos - lv.headerViewsCount)?.let { repo.deleteConversation(it.address) }
                            openRow = null
                            refreshThreads()
                        } else {
                            animateRow(touched, 0f); if (openRow === touched) openRow = null
                        }
                        swallow = true
                        return true
                    }
                    // Some other row is open while the finger is elsewhere: just close it.
                    openRow?.let { open ->
                        if (open !== touched) { animateRow(open, 0f); openRow = null; swallow = true; return true }
                    }
                    content?.isPressed = true
                    return false
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (swallow) return true
                    val dx = ev.x - downX; val dy = ev.y - downY
                    if (kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop) content?.isPressed = false
                    if (!swiping) {
                        if (kotlin.math.abs(dx) > slop && kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                            val c = content ?: return false
                            swiping = true; base = c.translationX
                            lv.requestDisallowInterceptTouchEvent(true)
                        } else return false
                    }
                    content?.translationX = (base + dx).coerceIn(-deleteW.toFloat(), 0f)
                    return true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    if (swallow) { swallow = false; return true }
                    if (swiping) {
                        swiping = false
                        val c = content
                        if (c != null && c.translationX <= -deleteW / 2f) {
                            animateRow(c, -deleteW.toFloat()); openRow = c
                        } else if (c != null) {
                            animateRow(c, 0f); if (openRow === c) openRow = null
                        }
                        return true
                    }
                    val touched = content
                    if (kotlin.math.abs(ev.x - downX) < slop && kotlin.math.abs(ev.y - downY) < slop &&
                        (touched == null || touched.translationX == 0f)) {
                        val pos = lv.pointToPosition(downX.toInt(), downY.toInt())
                        val header = lv.headerViewsCount
                        adapter.items.getOrNull(pos - header)?.let { openThread(it.address); return true }
                    }
                    content?.isPressed = false
                }
            }
            return false
        }

        private fun rowContentAt(x: Float, y: Float): View? {
            val pos = listView.pointToPosition(x.toInt(), y.toInt())
            if (pos < 0) return null
            val child = listView.getChildAt(pos - listView.firstVisiblePosition) ?: return null
            return child.findViewWithTag("content")
        }

        private fun animateRow(c: View, to: Float) {
            c.animate().translationX(to).setDuration(170).start()
        }
    }

    private fun shortDate(t: Long): String {
        if (t <= 0) return ""
        val now = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = t }
        fun same(a: Calendar, b: Calendar) = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
        if (same(now, then)) return DateFormat.getTimeInstance(DateFormat.SHORT).format(then.time)
        val y = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        if (same(y, then)) return "Yesterday"
        if (now.timeInMillis - t < 6L * 24 * 3600 * 1000) return then.getDisplayName(Calendar.DAY_OF_WEEK, Calendar.LONG, Locale.getDefault()) ?: ""
        return DateFormat.getDateInstance(DateFormat.SHORT).format(then.time)
    }

    private fun requestDefaultSmsRole() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_SMS) && !rm.isRoleHeld(RoleManager.ROLE_SMS)) {
                roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_SMS))
            }
        }
    }

    private fun requestPermissions() {
        val perms = mutableListOf(Manifest.permission.READ_CONTACTS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) perms += Manifest.permission.BLUETOOTH_CONNECT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms += Manifest.permission.POST_NOTIFICATIONS
        val missing = perms.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) ActivityCompat.requestPermissions(this, missing.toTypedArray(), 401)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        AndroidContacts.invalidate()
        refreshThreads()
    }

    override fun onDestroy() {
        bridgeClient.unbind()
        super.onDestroy()
    }
}
