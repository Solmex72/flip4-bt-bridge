package com.flip4bridge.s26.phone

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.RemoteException
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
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
import java.util.UUID

/**
 * iOS 6 style Phone app for the S26+ that places cellular calls through the Flip 4.
 * Tabs: Favorites, Recents, Contacts, Keypad, Voicemail. The S26+'s own Android contacts are
 * canonical (Favorites = starred contacts); the Flip 4 supplies only the call log.
 */
class DialerActivity : AppCompatActivity() {
    private lateinit var bridgeClient: BridgeServiceClient

    private lateinit var pages: FrameLayout
    private lateinit var tabBar: LinearLayout
    private val pageViews = arrayOfNulls<View>(5)
    private val topPadded = mutableListOf<View>()
    private var topInset = 0
    private var currentTab = TAB_KEYPAD

    // Keypad
    private val dialed = StringBuilder()
    private lateinit var numberView: TextView
    private lateinit var keypadStatus: TextView

    // Lists
    private lateinit var favoritesAdapter: ContactAdapter
    private lateinit var contactsAdapter: ContactAdapter
    private lateinit var recentsAdapter: RecentsAdapter
    private lateinit var contactsPage: FrameLayout
    private lateinit var favoritesEmpty: TextView
    private lateinit var recentsEmpty: TextView
    private lateinit var linkRow: TextView

    // Contacts search
    private var allContacts: List<AndroidContacts.Contact> = emptyList()
    private var contactsCanRead = false
    private var contactQuery = ""

    private val roleLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refreshSettings() }

    private val callback = object : IFlip4BridgeCallback.Stub() {
        override fun onConnectionStateChanged(connected: Boolean, deviceName: String?, deviceAddress: String?) {
            runOnUiThread {
                updateLinkStatus()
                if (connected) syncCallLog()
            }
        }
        override fun onStatusUpdated(statusJson: String?) = Unit
        override fun onSmsSync(smsListJson: String?) = Unit
        override fun onSmsIncoming(smsJson: String?) = Unit
        override fun onSmsSendResult(requestId: String?, success: Boolean, errorMessage: String?) = Unit
        // Android contacts are canonical; the Flip 4's contact list is not used for display.
        override fun onContactsSync(contactsJson: String?) = Unit
        override fun onCallLogSync(callLogJson: String?) {
            if (callLogJson.isNullOrBlank()) return
            prefs().edit().putString(KEY_CALL_LOG, callLogJson).apply()
            runOnUiThread { refreshRecents() }
        }
        override fun onCallStateChanged(callStateJson: String?) = Unit
        override fun onDownlinkPcmAudio(pcmBytes: ByteArray?) = Unit
    }

    companion object {
        private const val TAB_FAVORITES = 0
        private const val TAB_RECENTS = 1
        private const val TAB_CONTACTS = 2
        private const val TAB_KEYPAD = 3
        private const val TAB_VOICEMAIL = 4
        private const val KEY_CALL_LOG = "call_log_json"
        private const val KEY_LAST_NUMBER = "last_dialed"
        private const val KEY_TAB = "tab"
        private const val REQ_PERMS = 301
    }

    private fun prefs() = getSharedPreferences("flip4_phone", MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BtConnectionService.ensurePhoneAccountRegistered(this)
        Ios6.edgeToEdge(this, false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ios6.windowBg(this@DialerActivity))
        }
        pages = FrameLayout(this)
        root.addView(pages, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        tabBar = Ios6.tabBar(this,
            arrayOf("Favorites", "Recents", "Contacts", "Keypad", "Voicemail"),
            intArrayOf(Icon.STAR, Icon.CLOCK, Icon.PERSON, Icon.KEYPAD, Icon.VOICEMAIL)
        ) { showTab(it) }
        root.addView(tabBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)

        pageViews[TAB_FAVORITES] = buildFavorites()
        pageViews[TAB_RECENTS] = buildRecents()
        pageViews[TAB_CONTACTS] = buildContacts()
        pageViews[TAB_KEYPAD] = buildKeypad()
        pageViews[TAB_VOICEMAIL] = buildVoicemail()
        pageViews.forEach { pages.addView(it, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }

        val tabPad = Ios6.pt(this, 2)
        root.setOnApplyWindowInsetsListener { _, ins ->
            topInset = Ios6.topInset(ins)
            topPadded.forEach { it.setPadding(it.paddingLeft, topInset, it.paddingRight, it.paddingBottom) }
            tabBar.setPadding(tabPad, tabPad, tabPad, tabPad + Ios6.bottomInset(ins, false))
            android.view.WindowInsets.CONSUMED
        }

        var start = prefs().getInt(KEY_TAB, TAB_KEYPAD)
        intent?.data?.schemeSpecificPart?.let { prefill ->
            if (prefill.isNotBlank()) {
                dialed.clear().append(prefill.filter { it.isDigit() || it == '+' || it == '*' || it == '#' })
                start = TAB_KEYPAD
            }
        }
        showTab(start)
        renderNumber()

        requestPermissions()

        bridgeClient = BridgeServiceClient(this, callback, object : BridgeServiceClient.Listener {
            override fun onServiceBound(service: IFlip4Bridge) {
                updateLinkStatus()
                syncCallLog()
            }
            override fun onServiceDisconnected() {
                updateLinkStatus()
            }
        })
        bridgeClient.bind()
        updateLinkStatus()
    }

    override fun onResume() {
        super.onResume()
        AndroidContacts.invalidate()
        refreshContacts()
        refreshRecents()
        refreshSettings()
    }

    private fun showTab(i: Int) {
        currentTab = i
        pageViews.forEachIndexed { idx, v -> v?.visibility = if (idx == i) View.VISIBLE else View.GONE }
        if (i == TAB_CONTACTS) closeCard()
        Ios6.selectTab(tabBar, i)
        prefs().edit().putInt(KEY_TAB, i).apply()
        // Status-bar icons: white on the blue nav bars and the dark keypad display.
    }

    // ---------------------------------------------------------------- pages

    private fun navPage(title: String): Pair<LinearLayout, android.widget.FrameLayout> {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ios6.windowBg(this@DialerActivity)) }
        val bar = Ios6.navBar(this, title)
        topPadded += bar
        page.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return page to bar
    }

    private fun plainList(): ListView = ListView(this).apply {
        divider = android.graphics.drawable.ColorDrawable(Ios6.dividerColor(this@DialerActivity))
        dividerHeight = maxOf(1, Ios6.dp(this@DialerActivity, 1))
        selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        setBackgroundColor(Ios6.cardBg(this@DialerActivity))
        cacheColorHint = Ios6.cardBg(this@DialerActivity)
    }

    private fun emptyText(s: String) = Ios6.text(this, s, 17, 0xFF999999.toInt(), Ios6.bold(this)).apply {
        gravity = Gravity.CENTER
        setPadding(Ios6.pt(this@DialerActivity, 30), 0, Ios6.pt(this@DialerActivity, 30), 0)
    }

    private fun listWithEmpty(list: ListView, empty: TextView): FrameLayout = FrameLayout(this).apply {
        addView(list)
        addView(empty, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun buildFavorites(): View {
        val (page, _) = navPage("Favorites")
        favoritesAdapter = ContactAdapter(false)
        val list = plainList().apply {
            adapter = favoritesAdapter
            // iOS: tapping a favourite calls it straight away.
            setOnItemClickListener { _, _, pos, _ ->
                val c = favoritesAdapter.contactAt(pos) ?: return@setOnItemClickListener
                placeCall(c.primaryNumber())
            }
        }
        favoritesEmpty = emptyText("No Favorites\n\nStar a contact in your Contacts app to add it here.")
        page.addView(listWithEmpty(list, favoritesEmpty), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return page
    }

    private fun buildRecents(): View {
        val (page, bar) = navPage("Recents")
        Ios6.addBarButton(bar, "Sync", false) {
            syncCallLog()
            Toast.makeText(this, "Syncing recents from Flip 4…", Toast.LENGTH_SHORT).show()
        }
        recentsAdapter = RecentsAdapter()
        val list = plainList().apply {
            adapter = recentsAdapter
            setOnItemClickListener { _, _, pos, _ -> placeCall(recentsAdapter.items[pos].number) }
        }
        recentsEmpty = emptyText("No Recents")
        page.addView(listWithEmpty(list, recentsEmpty), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return page
    }

    private fun buildContacts(): View {
        contactsPage = FrameLayout(this)
        val (page, bar) = navPage("All Contacts")
        Ios6.addBarIconButton(bar, Icon.PLUS, false) {
            startActivity(Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI))
        }
        contactsAdapter = ContactAdapter(true)
        page.addView(buildSearchBar("Search") { q ->
            contactQuery = q
            applyContactFilter()
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val list = plainList().apply {
            adapter = contactsAdapter
            isFastScrollEnabled = true
            setOnItemClickListener { _, _, pos, _ ->
                contactsAdapter.contactAt(pos)?.let { openCard(it) }
            }
        }
        page.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        contactsPage.addView(page)
        return contactsPage
    }

    /** iOS 6 grey search bar with a rounded field and a magnifier glyph. */
    private fun buildSearchBar(hint: String, onQuery: (String) -> Unit): View {
        val night = Ios6.night(this)
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = if (night)
                GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0xFF202022.toInt(), 0xFF0E0E10.toInt()))
            else
                GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0xFFCBD1D8.toInt(), 0xFFAEB5BE.toInt()))
            val p = Ios6.pt(this@DialerActivity, 7)
            setPadding(p, p, p, p)
        }
        val field = EditText(this).apply {
            this.hint = hint
            setHintTextColor(0xFF9499A0.toInt())
            setTextColor(Ios6.primaryText(this@DialerActivity))
            typeface = Ios6.medium(this@DialerActivity)
            textSize = Ios6.sp(15f)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            background = GradientDrawable().apply {
                setColor(Ios6.fieldBg(this@DialerActivity))
                cornerRadius = Ios6.pt(this@DialerActivity, 12).toFloat()
                if (night) setStroke(Math.max(2, Ios6.dp(this@DialerActivity, 2)), 0xFF6E6E74.toInt())
                else setStroke(Math.max(1, Ios6.dp(this@DialerActivity, 1)), Ios6.cardStroke(this@DialerActivity))
            }
            val glyph = Ios6.Icon(Ios6.Icon.SEARCH, 0xFF9499A0.toInt(), 0)
            val gs = Ios6.pt(this@DialerActivity, 16)
            glyph.setBounds(0, 0, gs, gs)
            setCompoundDrawables(glyph, null, null, null)
            compoundDrawablePadding = Ios6.pt(this@DialerActivity, 6)
            setPadding(Ios6.pt(this@DialerActivity, 10), Ios6.pt(this@DialerActivity, 7),
                Ios6.pt(this@DialerActivity, 10), Ios6.pt(this@DialerActivity, 7))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: Editable?) { onQuery(e?.toString().orEmpty()) }
            })
        }
        wrap.addView(field, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return wrap
    }

    private fun applyContactFilter() {
        val q = contactQuery.trim()
        val filtered = if (q.isEmpty()) allContacts else {
            val qDigits = q.filter { it.isDigit() }
            allContacts.filter { c ->
                c.name.contains(q, ignoreCase = true) ||
                    (qDigits.isNotEmpty() && c.numbers.any { it.number.filter(Char::isDigit).contains(qDigits) })
            }
        }
        contactsAdapter.setContacts(filtered, contactsCanRead)
    }

    private fun buildVoicemail(): View {
        val (page, _) = navPage("Voicemail")
        page.background = pinstripes()
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = Ios6.pt(this@DialerActivity, 10)
            setPadding(p, p, p, p * 3)
        }
        scroll.addView(col)
        page.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        col.addView(note("Voicemail stays on the Flip 4. Calls placed here go out over its cellular connection."))
        col.addView(groupTitle("Flip 4"))
        val g1 = group()
        linkRow = groupRow(g1, "Flip4 Link", null)
        col.addView(g1)
        col.addView(groupTitle("Phone"))
        val g2 = group()
        defaultRow = groupRow(g2, "Use as default phone app") { requestDefaultDialerRole() }
        groupDivider(g2)
        contactsRow = groupRow(g2, "Allow access to contacts") { requestPermissions() }
        col.addView(g2)
        return page
    }

    private var defaultRow: TextView? = null
    private var contactsRow: TextView? = null

    // ---------------------------------------------------------------- keypad

    private fun buildKeypad(): View {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF1A1A1A.toInt())
        }
        val display = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF6B7078.toInt(), 0xFF3F434A.toInt(), 0xFF2A2D32.toInt()))
        }
        topPadded += display
        numberView = Ios6.text(this, "", 32, Color.WHITE, Ios6.light(this)).apply {
            gravity = Gravity.CENTER
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.START
            setShadowLayer(Ios6.dp(this@DialerActivity, 1).toFloat(), 0f, -Ios6.dp(this@DialerActivity, 1).toFloat(), 0x99000000.toInt())
            setPadding(Ios6.pt(this@DialerActivity, 12), 0, Ios6.pt(this@DialerActivity, 12), 0)
        }
        keypadStatus = Ios6.text(this, "", 11, 0xFFC9CDD3.toInt(), Ios6.bold(this)).apply {
            gravity = Gravity.CENTER
            setPadding(0, Ios6.pt(this@DialerActivity, 6), 0, 0)
        }
        display.addView(numberView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        display.addView(keypadStatus)
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(display, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        page.addView(inner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.15f))

        val keys = arrayOf(
            arrayOf("1" to "", "2" to "ABC", "3" to "DEF"),
            arrayOf("4" to "GHI", "5" to "JKL", "6" to "MNO"),
            arrayOf("7" to "PQRS", "8" to "TUV", "9" to "WXYZ"),
            arrayOf("*" to "", "0" to "+", "#" to "")
        )
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (row in keys) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((digit, letters) in row) r.addView(key(digit, letters), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            grid.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bottom.addView(iconKey(Icon.ADD_PERSON) { addContact() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        bottom.addView(callKey(), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        bottom.addView(iconKey(Icon.BACKSPACE, onLong = { dialed.clear(); renderNumber() }) {
            if (dialed.isNotEmpty()) dialed.deleteCharAt(dialed.length - 1)
            renderNumber()
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        grid.addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 4.2f))
        return page
    }

    private fun keyBackground(): android.graphics.drawable.Drawable {
        val s = Math.max(1, Ios6.dp(this, 1))
        val normal = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xFF5C5E62.toInt(), 0xFF3B3D41.toInt(), 0xFF2B2C2F.toInt())).apply { setStroke(s, 0xFF161616.toInt()) }
        val pressed = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xFF5AA2F2.toInt(), 0xFF2A6FD8.toInt(), 0xFF1650B8.toInt())).apply { setStroke(s, 0xFF0D2E6B.toInt()) }
        return Ios6.pressable(normal, pressed)
    }

    private fun key(digit: String, letters: String): View {
        val k = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = keyBackground()
            isHapticFeedbackEnabled = true
        }
        val d = Ios6.text(this, digit, if (digit == "*") 40f else 34f, Color.WHITE, Ios6.light(this)).apply {
            gravity = Gravity.CENTER
            setShadowLayer(Ios6.dp(this@DialerActivity, 1).toFloat(), 0f, -Ios6.dp(this@DialerActivity, 1).toFloat(), 0xCC000000.toInt())
        }
        k.addView(d)
        if (letters.isNotEmpty()) {
            k.addView(Ios6.text(this, letters, 11, 0xFFA9AEB6.toInt(), Ios6.bold(this)).apply {
                gravity = Gravity.CENTER
                letterSpacing = 0.15f
                setPadding(0, Ios6.pt(this@DialerActivity, 2), 0, 0)
            })
        }
        k.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            dialed.append(digit)
            renderNumber()
        }
        if (digit == "0") k.setOnLongClickListener {
            dialed.append('+')
            renderNumber()
            true
        }
        return k
    }

    private fun iconKey(icon: Int, onLong: (() -> Unit)? = null, onClick: () -> Unit): View {
        val k = FrameLayout(this).apply { background = keyBackground() }
        val v = View(this).apply { background = Icon(icon, 0xFFD8DBE0.toInt(), 0) }
        k.addView(v, FrameLayout.LayoutParams(Ios6.pt(this, 30), Ios6.pt(this, 30), Gravity.CENTER))
        k.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); onClick() }
        if (onLong != null) k.setOnLongClickListener { onLong(); true }
        return k
    }

    private fun callKey(): View {
        val outer = FrameLayout(this).apply {
            background = keyBackground()
            val p = Ios6.pt(this@DialerActivity, 5)
            setPadding(p, p, p, p)
        }
        val green = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val normal = Ios6.glossy(this@DialerActivity, 0xFF6BD55B.toInt(), 0xFF2E9A1F.toInt(), 0xFF1E6614.toInt(), 6f)
            val pressed = Ios6.glossy(this@DialerActivity, 0xFF4FB43F.toInt(), 0xFF1F7413.toInt(), 0xFF154D0D.toInt(), 6f)
            background = Ios6.pressable(normal, pressed)
            isClickable = true
            setOnClickListener { onCallPressed() }
        }
        val icon = View(this).apply { background = Icon(Icon.HANDSET, Color.WHITE, 0) }
        green.addView(icon, LinearLayout.LayoutParams(Ios6.pt(this, 22), Ios6.pt(this, 22)))
        green.addView(Ios6.text(this, "Call", 19, Color.WHITE, Ios6.bold(this)).apply {
            setPadding(Ios6.pt(this@DialerActivity, 6), 0, 0, 0)
            setShadowLayer(Ios6.dp(this@DialerActivity, 1).toFloat(), 0f, -Ios6.dp(this@DialerActivity, 1).toFloat(), 0x99000000.toInt())
        })
        outer.addView(green, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return outer
    }

    private fun onCallPressed() {
        if (dialed.isEmpty()) {
            // iOS: Call with nothing typed brings back the last number dialled.
            val last = prefs().getString(KEY_LAST_NUMBER, "").orEmpty()
            if (last.isNotEmpty()) { dialed.append(last); renderNumber() }
            return
        }
        placeCall(dialed.toString())
    }

    private fun renderNumber() {
        val raw = dialed.toString()
        val formatted = if (raw.length >= 4 && raw.all { it.isDigit() || it == '+' }) {
            PhoneNumberUtils.formatNumber(raw, Locale.getDefault().country) ?: raw
        } else raw
        numberView.text = formatted
        val name = if (raw.length >= 7) AndroidContacts.nameFor(this, raw) else null
        keypadStatus.text = name ?: linkStatusText()
        val size = when {
            formatted.length > 16 -> 24f
            formatted.length > 13 -> 28f
            else -> 32f
        }
        numberView.setTextSize(TypedValue.COMPLEX_UNIT_SP, Ios6.sp(size))
    }

    private fun addContact() {
        val i = Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI)
        if (dialed.isNotEmpty()) i.putExtra(ContactsContract.Intents.Insert.PHONE, dialed.toString())
        startActivity(i)
    }

    // ---------------------------------------------------------------- contact card

    private var card: View? = null

    private fun openCard(c: AndroidContacts.Contact) {
        closeCard()
        val (page, bar) = navPage("Info")
        bar.setPadding(0, topInset, 0, 0)
        Ios6.addBackButton(bar, "All Contacts") { closeCard() }
        Ios6.addBarButton(bar, "Edit", false) {
            startActivity(Intent(Intent.ACTION_EDIT, c.lookupUri))
        }
        page.background = pinstripes()
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = Ios6.pt(this@DialerActivity, 10)
            setPadding(p, p, p, p * 3)
        }
        scroll.addView(col)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ios6.pt(this@DialerActivity, 6), 0, Ios6.pt(this@DialerActivity, 12))
        }
        val avatar = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Ios6.cardBg(this@DialerActivity))
                cornerRadius = Ios6.pt(this@DialerActivity, 6).toFloat()
                setStroke(Math.max(1, Ios6.dp(this@DialerActivity, 1)), Ios6.cardStroke(this@DialerActivity))
            }
            addView(View(this@DialerActivity).apply { background = Icon(Icon.PERSON, 0xFFB9BEC6.toInt(), 0) },
                FrameLayout.LayoutParams(Ios6.pt(this@DialerActivity, 44), Ios6.pt(this@DialerActivity, 44), Gravity.CENTER))
        }
        header.addView(avatar, LinearLayout.LayoutParams(Ios6.pt(this, 64), Ios6.pt(this, 64)))
        header.addView(Ios6.text(this, c.name, 19, Ios6.primaryText(this), Ios6.bold(this)).apply {
            setPadding(Ios6.pt(this@DialerActivity, 14), 0, 0, 0)
            setShadowLayer(Ios6.dp(this@DialerActivity, 1).toFloat(), 0f, Ios6.dp(this@DialerActivity, 1).toFloat(), Ios6.emboss(this@DialerActivity))
        })
        col.addView(header)

        val g = group()
        c.numbers.forEachIndexed { i, n ->
            if (i > 0) groupDivider(g)
            labeledRow(g, n.label, AndroidContacts.formatNumber(n.number)) { placeCall(n.number) }
        }
        col.addView(g)
        col.addView(spacer(12))
        val g2 = group()
        groupRow(g2, "Send Message") {
            val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(c.primaryNumber())))
            i.setPackage("com.flip4bridge.s26.messages")
            try { startActivity(i) } catch (_: Throwable) {
                Toast.makeText(this, "Flip4 Messages isn't installed", Toast.LENGTH_SHORT).show()
            }
        }
        groupDivider(g2)
        groupRow(g2, if (c.starred) "In Favorites ★" else "Add to Favorites") {
            startActivity(Intent(Intent.ACTION_EDIT, c.lookupUri))
        }
        col.addView(g2)

        page.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        card = page
        contactsPage.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun closeCard() {
        card?.let {
            contactsPage.removeView(it)
            topPadded.remove((it as ViewGroup).getChildAt(0))
        }
        card = null
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (card != null && currentTab == TAB_CONTACTS) { closeCard(); return }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ---------------------------------------------------------------- grouped-table helpers

    private fun pinstripes(): android.graphics.drawable.Drawable {
        val a = Ios6.dp(this, 3); val b = Ios6.dp(this, 2)
        val night = Ios6.night(this)
        val c1 = if (night) 0xFF161618.toInt() else 0xFFC5CCD4.toInt()
        val c2 = if (night) 0xFF1C1C1E.toInt() else 0xFFCBD2D8.toInt()
        val bm = android.graphics.Bitmap.createBitmap(a + b, 1, android.graphics.Bitmap.Config.ARGB_8888)
        for (x in 0 until a + b) bm.setPixel(x, 0, if (x < a) c1 else c2)
        return android.graphics.drawable.BitmapDrawable(resources, bm).apply {
            setTileModeXY(android.graphics.Shader.TileMode.REPEAT, android.graphics.Shader.TileMode.REPEAT)
        }
    }

    private fun spacer(pt: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, Ios6.pt(this@DialerActivity, pt.toFloat())) }

    private fun groupTitle(s: String) = Ios6.text(this, s, 16, Ios6.groupTitle(this), Ios6.bold(this)).apply {
        setShadowLayer(Ios6.dp(this@DialerActivity, 1).toFloat(), 0f, Ios6.dp(this@DialerActivity, 1).toFloat(), Ios6.emboss(this@DialerActivity))
        setPadding(Ios6.pt(this@DialerActivity, 10), Ios6.pt(this@DialerActivity, 16), 0, Ios6.pt(this@DialerActivity, 6))
    }

    private fun note(s: String) = Ios6.text(this, s, 13, Ios6.groupTitle(this), Ios6.medium(this)).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        setLineSpacing(Ios6.dp(this@DialerActivity, 3).toFloat(), 1f)
        setShadowLayer(Ios6.dp(this@DialerActivity, 1).toFloat(), 0f, Ios6.dp(this@DialerActivity, 1).toFloat(), Ios6.emboss(this@DialerActivity))
        setPadding(Ios6.pt(this@DialerActivity, 14), Ios6.pt(this@DialerActivity, 8), Ios6.pt(this@DialerActivity, 14), Ios6.pt(this@DialerActivity, 4))
    }

    private fun group() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(Ios6.cardBg(this@DialerActivity))
            cornerRadius = Ios6.pt(this@DialerActivity, 10).toFloat()
            setStroke(Math.max(1, Ios6.dp(this@DialerActivity, 1)), Ios6.cardStroke(this@DialerActivity))
        }
        clipToOutline = true
    }

    private fun groupDivider(g: LinearLayout) = g.addView(Ios6.divider(this, 0))

    private fun groupRow(g: LinearLayout, label: String, onClick: (() -> Unit)?): TextView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = Ios6.pt(this@DialerActivity, 44)
            setPadding(Ios6.pt(this@DialerActivity, 12), Ios6.pt(this@DialerActivity, 4), Ios6.pt(this@DialerActivity, 12), Ios6.pt(this@DialerActivity, 4))
            if (onClick != null) {
                background = Ios6.rowBackground(this@DialerActivity)
                setOnClickListener { onClick() }
            }
        }
        val t = Ios6.text(this, label, 15, Ios6.primaryText(this), Ios6.bold(this)).apply {
            setTextColor(Ios6.rowText(if (onClick == null) Ios6.groupTitle(this@DialerActivity) else Ios6.primaryText(this@DialerActivity)))
            isDuplicateParentStateEnabled = true
        }
        row.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (onClick != null) row.addView(chevron())
        g.addView(row)
        return t
    }

    private fun labeledRow(g: LinearLayout, label: String, value: String, onClick: () -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = Ios6.pt(this@DialerActivity, 44)
            setPadding(Ios6.pt(this@DialerActivity, 10), Ios6.pt(this@DialerActivity, 4), Ios6.pt(this@DialerActivity, 12), Ios6.pt(this@DialerActivity, 4))
            background = Ios6.rowBackground(this@DialerActivity)
            setOnClickListener { onClick() }
        }
        row.addView(Ios6.text(this, label, 13, Ios6.DATE_BLUE, Ios6.bold(this)).apply {
            gravity = Gravity.END
            setTextColor(Ios6.rowText(Ios6.DATE_BLUE))
            isDuplicateParentStateEnabled = true
        }, LinearLayout.LayoutParams(Ios6.pt(this, 64), ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(Ios6.text(this, value, 15, Ios6.primaryText(this), Ios6.bold(this)).apply {
            setPadding(Ios6.pt(this@DialerActivity, 12), 0, 0, 0)
            setTextColor(Ios6.rowText(Ios6.primaryText(this@DialerActivity)))
            isDuplicateParentStateEnabled = true
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        g.addView(row)
    }

    private fun chevron() = Ios6.text(this, "›", 26, 0xFF8E8E93.toInt(), Ios6.medium(this)).apply {
        setTextColor(Ios6.rowText(0xFF8E8E93.toInt()))
        isDuplicateParentStateEnabled = true
    }

    // ---------------------------------------------------------------- data

    private fun refreshContacts() {
        allContacts = AndroidContacts.all(this)
        contactsCanRead = AndroidContacts.canRead(this)
        applyContactFilter()
        val favs = AndroidContacts.favorites(this)
        favoritesAdapter.setContacts(favs, true)
        favoritesEmpty.visibility = if (favs.isEmpty()) View.VISIBLE else View.GONE
        favoritesEmpty.text = if (AndroidContacts.canRead(this)) "No Favorites\n\nStar a contact in your Contacts app to add it here."
        else "Allow Flip4 Phone to read your contacts to see Favorites."
        renderNumber()
    }

    data class Recent(val number: String, val name: String, val type: Int, val date: Long, val count: Int)

    private fun refreshRecents() {
        val raw = prefs().getString(KEY_CALL_LOG, null)
        val out = mutableListOf<Recent>()
        val arr = try { JSONObject(raw ?: "{}").optJSONArray("calls") } catch (_: Throwable) { null }
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val num = o.optString("number")
                // Flip 4 sends type as a string ("incoming"/"outgoing"/"missed"); also tolerate an int
                // in Android CallLog convention (1=incoming, 2=outgoing, 3=missed).
                val type = when (val t = o.opt("type")) {
                    is Number -> t.toInt()
                    is String -> when (t.lowercase(Locale.US)) {
                        "outgoing" -> 2
                        "missed" -> 3
                        else -> 1
                    }
                    else -> 1
                }
                val date = o.optLong("date")
                val last = out.lastOrNull()
                // iOS groups consecutive calls with the same number and kind: "Mom (3)".
                if (last != null && PhoneNumberUtils.compare(last.number, num) && (last.type == 3) == (type == 3)) {
                    out[out.size - 1] = last.copy(count = last.count + 1)
                    continue
                }
                out += Recent(num, AndroidContacts.displayName(this, num), type, date, 1)
            }
        }
        recentsAdapter.items = out
        recentsAdapter.notifyDataSetChanged()
        recentsEmpty.visibility = if (out.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun refreshSettings() {
        val rm = getSystemService(RoleManager::class.java)
        val isDefault = rm?.isRoleHeld(RoleManager.ROLE_DIALER) == true
        defaultRow?.text = if (isDefault) "Default phone app ✓" else "Use as default phone app"
        contactsRow?.text = if (AndroidContacts.canRead(this)) "Contacts access allowed ✓" else "Allow access to contacts"
    }

    private fun linkStatusText(): String {
        val svc = if (::bridgeClient.isInitialized) bridgeClient.service else null
        val conn = try { svc?.isConnected == true } catch (_: RemoteException) { false }
        return if (conn) "Flip 4 connected" else "Flip 4 not connected"
    }

    private fun updateLinkStatus() {
        val svc = if (::bridgeClient.isInitialized) bridgeClient.service else null
        val conn = try { svc?.isConnected == true } catch (_: RemoteException) { false }
        val dev = try { svc?.connectedDeviceName ?: "" } catch (_: RemoteException) { "" }
        if (::linkRow.isInitialized) linkRow.text = if (conn) "Connected to $dev" else "Not connected — open Flip4 Link"
        if (::keypadStatus.isInitialized) renderNumber()
    }

    // ---------------------------------------------------------------- adapters

    /** Contacts list; with sections it shows iOS 6 grey letter headers. */
    private inner class ContactAdapter(private val sections: Boolean) : BaseAdapter() {
        private val rows = mutableListOf<Any>()   // String header or Contact
        private var permissionRow = false

        fun setContacts(list: List<AndroidContacts.Contact>, canRead: Boolean) {
            rows.clear()
            permissionRow = sections && !canRead
            if (permissionRow) rows += PERMISSION
            var last: String? = null
            for (c in list) {
                if (sections) {
                    val s = AndroidContacts.sectionOf(c.name)
                    if (s != last) { rows += s; last = s }
                }
                rows += c
            }
            notifyDataSetChanged()
        }

        fun contactAt(pos: Int): AndroidContacts.Contact? = rows.getOrNull(pos) as? AndroidContacts.Contact

        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (rows[position] is String) 0 else 1
        override fun isEnabled(position: Int) = rows[position] !is String || rows[position] === PERMISSION
        override fun areAllItemsEnabled() = false

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val item = rows[position]
            if (item is String) {
                if (item === PERMISSION) {
                    return Ios6.text(this@DialerActivity, "Allow access to your contacts ›", 15, Ios6.DATE_BLUE, Ios6.bold(this@DialerActivity)).apply {
                        minHeight = Ios6.pt(this@DialerActivity, 44)
                        gravity = Gravity.CENTER
                        setOnClickListener { requestPermissions() }
                    }
                }
                val h = (convertView as? TextView)?.takeIf { it.tag == "h" } ?: Ios6.text(this@DialerActivity, "", 15, Color.WHITE, Ios6.bold(this@DialerActivity)).apply {
                    tag = "h"
                    background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFF9DA9B5.toInt(), 0xFFB9C2CB.toInt()))
                    setShadowLayer(Ios6.dp(this@DialerActivity, 1).toFloat(), 0f, Ios6.dp(this@DialerActivity, 1).toFloat(), 0x66000000)
                    setPadding(Ios6.pt(this@DialerActivity, 10), Ios6.pt(this@DialerActivity, 2), 0, Ios6.pt(this@DialerActivity, 2))
                }
                h.text = item
                return h
            }
            val c = item as AndroidContacts.Contact
            val row = (convertView as? LinearLayout) ?: LinearLayout(this@DialerActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = Ios6.pt(this@DialerActivity, 44)
                setPadding(Ios6.pt(this@DialerActivity, 10), 0, Ios6.pt(this@DialerActivity, 12), 0)
                background = Ios6.rowBackground(this@DialerActivity)
                addView(Ios6.text(this@DialerActivity, "", 18, Ios6.primaryText(this@DialerActivity), Ios6.bold(this@DialerActivity)).apply {
                    tag = "name"
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(Ios6.rowText(Ios6.primaryText(this@DialerActivity)))
                    isDuplicateParentStateEnabled = true
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(Ios6.text(this@DialerActivity, "", 13, 0xFF8E8E93.toInt(), Ios6.bold(this@DialerActivity)).apply {
                    tag = "label"
                    setTextColor(Ios6.rowText(0xFF8E8E93.toInt()))
                    isDuplicateParentStateEnabled = true
                })
            }
            (row.findViewWithTag<TextView>("name")).text = c.name
            (row.findViewWithTag<TextView>("label")).text = if (sections) "" else c.numbers.firstOrNull()?.label.orEmpty()
            return row
        }
    }

    private inner class RecentsAdapter : BaseAdapter() {
        var items: List<Recent> = emptyList()
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val r = items[position]
            val row = (convertView as? LinearLayout) ?: LinearLayout(this@DialerActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = Ios6.pt(this@DialerActivity, 44)
                setPadding(Ios6.pt(this@DialerActivity, 10), Ios6.pt(this@DialerActivity, 4), Ios6.pt(this@DialerActivity, 10), Ios6.pt(this@DialerActivity, 4))
                background = Ios6.rowBackground(this@DialerActivity)
                val texts = LinearLayout(this@DialerActivity).apply { orientation = LinearLayout.VERTICAL }
                texts.addView(Ios6.text(this@DialerActivity, "", 17, Ios6.primaryText(this@DialerActivity), Ios6.bold(this@DialerActivity)).apply {
                    tag = "name"; setSingleLine(true); ellipsize = TextUtils.TruncateAt.END; isDuplicateParentStateEnabled = true
                })
                texts.addView(Ios6.text(this@DialerActivity, "", 12, 0xFF8E8E93.toInt(), Ios6.bold(this@DialerActivity)).apply {
                    tag = "kind"; setPadding(0, Ios6.pt(this@DialerActivity, 2), 0, 0); isDuplicateParentStateEnabled = true
                    setTextColor(Ios6.rowText(0xFF8E8E93.toInt()))
                })
                texts.isDuplicateParentStateEnabled = true
                addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(Ios6.text(this@DialerActivity, "", 13, Ios6.DATE_BLUE, Ios6.bold(this@DialerActivity)).apply {
                    tag = "date"; setTextColor(Ios6.rowText(Ios6.DATE_BLUE)); isDuplicateParentStateEnabled = true
                })
            }
            val missed = r.type == 3
            row.findViewWithTag<TextView>("name").apply {
                text = if (r.count > 1) "${r.name} (${r.count})" else r.name
                setTextColor(Ios6.rowText(if (missed) 0xFFD0021B.toInt() else Ios6.primaryText(this@DialerActivity)))
            }
            row.findViewWithTag<TextView>("kind").text = when (r.type) {
                2 -> "outgoing"
                3 -> "missed"
                else -> if (AndroidContacts.nameFor(this@DialerActivity, r.number) != null) "mobile" else "unknown"
            }
            row.findViewWithTag<TextView>("date").text = shortDate(r.date)
            return row
        }
    }

    private fun shortDate(t: Long): String {
        if (t <= 0) return ""
        val now = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = t }
        val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
        if (sameDay) return DateFormat.getTimeInstance(DateFormat.SHORT).format(then.time)
        val yesterday = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        if (yesterday.get(Calendar.YEAR) == then.get(Calendar.YEAR) && yesterday.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)) return "Yesterday"
        if (now.timeInMillis - t < 6L * 24 * 3600 * 1000) return then.getDisplayName(Calendar.DAY_OF_WEEK, Calendar.LONG, Locale.getDefault()) ?: ""
        return DateFormat.getDateInstance(DateFormat.SHORT).format(then.time)
    }

    // ---------------------------------------------------------------- calling & bridge

    private fun placeCall(number: String) {
        val cleaned = number.trim()
        if (cleaned.isEmpty()) {
            Toast.makeText(this, "Enter a phone number", Toast.LENGTH_SHORT).show()
            return
        }
        prefs().edit().putString(KEY_LAST_NUMBER, cleaned).apply()
        val i = Intent(this, CallAudioSessionService::class.java).apply {
            action = CallAudioSessionService.ACTION_START_OUTGOING
            putExtra("callId", UUID.randomUUID().toString())
            putExtra("number", cleaned)
        }
        ContextCompat.startForegroundService(this, i)
    }

    private fun syncCallLog() {
        try {
            bridgeClient.service?.requestCallLogSync(40)
        } catch (_: RemoteException) {
        }
    }

    private fun requestDefaultDialerRole() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_DIALER) && !rm.isRoleHeld(RoleManager.ROLE_DIALER)) {
                roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_DIALER))
            }
        }
    }

    private fun requestPermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) perms += Manifest.permission.BLUETOOTH_CONNECT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms += Manifest.permission.POST_NOTIFICATIONS
        val missing = perms.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        AndroidContacts.invalidate()
        refreshContacts()
        refreshRecents()
        refreshSettings()
    }

    override fun onDestroy() {
        bridgeClient.unbind()
        super.onDestroy()
    }
}

private val PERMISSION = String(charArrayOf('\u0000', 'p'))
