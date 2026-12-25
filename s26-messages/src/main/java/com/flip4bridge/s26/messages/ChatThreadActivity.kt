package com.flip4bridge.s26.messages

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.RemoteException
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.AutoCompleteTextView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.Filter
import android.widget.Filterable
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.flip4bridge.shared.contacts.AndroidContacts
import com.flip4bridge.shared.ipc.BridgeServiceClient
import com.flip4bridge.shared.ipc.IFlip4Bridge
import com.flip4bridge.shared.ipc.IFlip4BridgeCallback
import com.flip4bridge.shared.ui.BubbleDrawable
import com.flip4bridge.shared.ui.Ios6
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import java.util.UUID

/**
 * iOS 6 Messages conversation: green SMS bubbles on the right, grey on the left, centred
 * timestamps, and the grey compose bar with a rounded field and a glossy Send button.
 * Started with an empty address it acts as "New Message" with a To: field.
 */
class ChatThreadActivity : AppCompatActivity() {
    private var address: String = ""
    private lateinit var repo: LocalMessageRepository
    private lateinit var bridgeClient: BridgeServiceClient

    private lateinit var bar: FrameLayout
    private lateinit var callButton: View
    private lateinit var toRow: View
    private lateinit var toInput: AutoCompleteTextView
    private var pendingNumber: String? = null
    private var pickedName: String? = null
    private lateinit var listView: ListView
    private lateinit var inputBox: EditText
    private lateinit var sendBtn: TextView
    private val adapter = BubbleAdapter()

    private val callback = object : IFlip4BridgeCallback.Stub() {
        override fun onConnectionStateChanged(connected: Boolean, deviceName: String?, deviceAddress: String?) = Unit
        override fun onStatusUpdated(statusJson: String?) = Unit
        override fun onSmsSync(smsListJson: String?) {
            if (!smsListJson.isNullOrBlank()) {
                repo.replaceAllFromSync(smsListJson)
                runOnUiThread { renderThread() }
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
            runOnUiThread { renderThread() }
        }
        override fun onSmsSendResult(requestId: String?, success: Boolean, errorMessage: String?) {
            runOnUiThread {
                if (!success) Toast.makeText(this@ChatThreadActivity, "Not Delivered: $errorMessage", Toast.LENGTH_LONG).show()
            }
        }
        override fun onContactsSync(contactsJson: String?) = Unit
        override fun onCallLogSync(callLogJson: String?) = Unit
        override fun onCallStateChanged(callStateJson: String?) = Unit
        override fun onDownlinkPcmAudio(pcmBytes: ByteArray?) = Unit
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        address = intent.getStringExtra("address").orEmpty()
        repo = LocalMessageRepository(this)
        Ios6.edgeToEdge(this, true)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ios6.threadBg(this@ChatThreadActivity))
        }
        bar = Ios6.navBar(this, "")
        Ios6.addBackButton(bar, "Messages") { finish() }
        callButton = Ios6.addBarButton(bar, "Call", false) {
            val i = Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(address)))
            i.setPackage("com.flip4bridge.s26.phone")
            try { startActivity(i) } catch (_: Throwable) {
                Toast.makeText(this, "Flip4 Phone isn't installed", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // "To:" row for a new message.
        val to = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Ios6.cardBg(this@ChatThreadActivity))
            setPadding(Ios6.pt(this@ChatThreadActivity, 8), 0, Ios6.pt(this@ChatThreadActivity, 8), 0)
        }
        to.addView(Ios6.text(this, "To:", 15, 0xFF7F7F7F.toInt(), Ios6.medium(this)))
        toInput = AutoCompleteTextView(this).apply {
            background = null
            // Full keyboard so names can be typed; number pad is still one tap away.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setTextColor(Ios6.primaryText(this@ChatThreadActivity))
            typeface = Ios6.medium(this@ChatThreadActivity)
            textSize = Ios6.sp(15f)
            setHintTextColor(0xFFB0B4BA.toInt())
            hint = "Name or number"
            setPadding(Ios6.pt(this@ChatThreadActivity, 6), 0, 0, 0)
            threshold = 1
            setDropDownBackgroundDrawable(ColorDrawable(Ios6.cardBg(this@ChatThreadActivity)))
            setAdapter(ContactPickAdapter(if (address.isBlank()) buildPicks() else emptyList()))
            setOnItemClickListener { parent, _, pos, _ ->
                (parent.getItemAtPosition(pos) as? Pick)?.let {
                    pendingNumber = it.number
                    pickedName = it.name
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    if (s?.toString() != pickedName) pendingNumber = null
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        to.addView(toInput, LinearLayout.LayoutParams(0, Ios6.pt(this, 40), 1f))
        toRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(to)
            addView(View(this@ChatThreadActivity).apply { setBackgroundColor(0xFFB8BCC2.toInt()) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, Ios6.dp(this@ChatThreadActivity, 1))))
        }
        root.addView(toRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        listView = ListView(this).apply {
            divider = null
            selector = ColorDrawable(Color.TRANSPARENT)
            setBackgroundColor(Ios6.threadBg(this@ChatThreadActivity))
            cacheColorHint = Ios6.threadBg(this@ChatThreadActivity)
            transcriptMode = ListView.TRANSCRIPT_MODE_ALWAYS_SCROLL
            isStackFromBottom = true
            val p = Ios6.pt(this@ChatThreadActivity, 6)
            setPadding(0, p, 0, p)
            clipToPadding = false
            adapter = this@ChatThreadActivity.adapter
        }
        root.addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val composer = buildComposer()
        root.addView(composer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)

        val cp = composer.paddingBottom
        root.setOnApplyWindowInsetsListener { _, ins ->
            bar.setPadding(0, Ios6.topInset(ins), 0, 0)
            // Lift the compose bar above the keyboard, or the gesture bar when it's closed.
            composer.setPadding(composer.paddingLeft, composer.paddingTop, composer.paddingRight, cp + Ios6.bottomInset(ins, true))
            android.view.WindowInsets.CONSUMED
        }

        bridgeClient = BridgeServiceClient(this, callback, object : BridgeServiceClient.Listener {
            override fun onServiceBound(service: IFlip4Bridge) = Unit
            override fun onServiceDisconnected() = Unit
        })
        bridgeClient.bind()
        applyAddress()
        renderThread()

        if (address.isBlank() &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_CONTACTS), 300)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 300 && ::toInput.isInitialized &&
            grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            AndroidContacts.invalidate()
            toInput.setAdapter(ContactPickAdapter(buildPicks()))
        }
    }

    private fun buildComposer(): LinearLayout {
        val s = maxOf(1, Ios6.dp(this, 1))
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            background = android.graphics.drawable.LayerDrawable(arrayOf(
                ColorDrawable(if (Ios6.night(this@ChatThreadActivity)) 0xFF000000.toInt() else 0xFF9DA1A8.toInt()),
                if (Ios6.night(this@ChatThreadActivity))
                    GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFF202022.toInt(), 0xFF0E0E10.toInt()))
                else
                    GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFFF3F4F6.toInt(), 0xFFD2D6DC.toInt()))
            )).apply { setLayerInset(1, 0, s, 0, 0) }
            // Extra headroom on top so the field + Send (and the field's rounded outline) clear the
            // bar's top edge/hairline instead of hugging it.
            setPadding(
                Ios6.pt(this@ChatThreadActivity, 6),
                Ios6.pt(this@ChatThreadActivity, 11),
                Ios6.pt(this@ChatThreadActivity, 6),
                Ios6.pt(this@ChatThreadActivity, 8)
            )
        }
        inputBox = EditText(this).apply {
            hint = "Text Message"
            setHintTextColor(0xFFA4A8AE.toInt())
            setTextColor(Ios6.primaryText(this@ChatThreadActivity))
            typeface = Ios6.medium(this@ChatThreadActivity)
            textSize = Ios6.sp(15f)
            maxLines = 5
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = GradientDrawable().apply {
                setColor(Ios6.fieldBg(this@ChatThreadActivity))
                cornerRadius = Ios6.pt(this@ChatThreadActivity, 15).toFloat()
                // In dark mode use a brighter, slightly thicker outline so the field's
                // top edge reads clearly against the compose bar instead of blending in.
                if (Ios6.night(this@ChatThreadActivity))
                    setStroke(maxOf(2, Ios6.dp(this@ChatThreadActivity, 2)), 0xFF6E6E74.toInt())
                else
                    setStroke(s, Ios6.cardStroke(this@ChatThreadActivity))
            }
            setPadding(Ios6.pt(this@ChatThreadActivity, 12), Ios6.pt(this@ChatThreadActivity, 6), Ios6.pt(this@ChatThreadActivity, 12), Ios6.pt(this@ChatThreadActivity, 6))
            minHeight = Ios6.pt(this@ChatThreadActivity, 30)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: Editable?) { updateSend() }
            })
        }
        bar.addView(inputBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        sendBtn = Ios6.text(this, "Send", 15, Color.WHITE, Ios6.bold(this)).apply {
            gravity = Gravity.CENTER
            setShadowLayer(Ios6.dp(this@ChatThreadActivity, 1).toFloat(), 0f, -Ios6.dp(this@ChatThreadActivity, 1).toFloat(), 0x80000000.toInt())
            val normal = Ios6.glossy(this@ChatThreadActivity, 0xFF7DDC5C.toInt(), 0xFF3FA824.toInt(), 0xFF2B7A17.toInt(), 6f)
            val pressed = Ios6.glossy(this@ChatThreadActivity, 0xFF4FAE36.toInt(), 0xFF2B7A17.toInt(), 0xFF1E5810.toInt(), 6f)
            background = Ios6.pressable(normal, pressed)
            setOnClickListener { sendCurrentText() }
        }
        bar.addView(sendBtn, LinearLayout.LayoutParams(Ios6.pt(this, 58), Ios6.pt(this, 30)).apply {
            leftMargin = Ios6.pt(this@ChatThreadActivity, 6)
            bottomMargin = Ios6.dp(this@ChatThreadActivity, 1)
        })
        updateSend()
        return bar
    }

    private fun updateSend() {
        val enabled = inputBox.text.isNotBlank()
        sendBtn.isEnabled = enabled
        sendBtn.alpha = if (enabled) 1f else 0.5f
    }

    private fun applyAddress() {
        val isNew = address.isBlank()
        toRow.visibility = if (isNew) View.VISIBLE else View.GONE
        callButton.visibility = if (isNew) View.GONE else View.VISIBLE
        Ios6.setNavTitle(bar, if (isNew) "New Message" else repo.resolveName(address))
        if (isNew) {
            toInput.requestFocus()
            toInput.post { getSystemService(InputMethodManager::class.java)?.showSoftInput(toInput, 0) }
        }
    }

    private fun sendCurrentText() {
        val text = inputBox.text.toString().trim()
        if (text.isEmpty()) return
        if (address.isBlank()) {
            val typed = toInput.text.toString().trim()
            if (typed.isEmpty()) {
                Toast.makeText(this, "Enter a recipient", Toast.LENGTH_SHORT).show()
                toInput.requestFocus()
                return
            }
            val resolved = resolveRecipient(typed)
            if (resolved == null) {
                Toast.makeText(this, "No contact matches “$typed” — type a phone number", Toast.LENGTH_LONG).show()
                toInput.requestFocus()
                return
            }
            address = resolved
            applyAddress()
        }
        val svc = bridgeClient.service
        if (svc == null || !try { svc.isConnected } catch (_: RemoteException) { false }) {
            Toast.makeText(this, "Flip 4 not connected", Toast.LENGTH_SHORT).show()
            return
        }
        val reqId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        repo.appendMessage(SmsEntry(now, address, text, now, 2))
        inputBox.setText("")
        renderThread()
        try {
            svc.sendSms(reqId, address, text)
        } catch (e: RemoteException) {
            Toast.makeText(this, "IPC error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /** Turns the text in the To: field into a sendable phone number. */
    private fun resolveRecipient(typed: String): String? {
        pendingNumber?.takeIf { it.isNotBlank() }?.let { return it }
        val digits = typed.count { it.isDigit() }
        val looksLikeNumber = digits >= 3 && typed.all { it.isDigit() || it in "+()-. " }
        if (looksLikeNumber) return typed
        if (AndroidContacts.canRead(this)) {
            val contacts = AndroidContacts.all(this)
            (contacts.firstOrNull { it.name.equals(typed, true) && it.primaryNumber().isNotEmpty() }
                ?: contacts.firstOrNull { it.name.contains(typed, true) && it.primaryNumber().isNotEmpty() }
                )?.let { return it.primaryNumber() }
        }
        return if (digits >= 3) typed else null
    }

    private fun buildPicks(): List<Pick> {
        if (!AndroidContacts.canRead(this)) return emptyList()
        val out = ArrayList<Pick>()
        for (c in AndroidContacts.all(this)) {
            for (n in c.numbers) {
                if (n.number.isNotBlank()) out.add(Pick(c.name, n.number, n.label ?: ""))
            }
        }
        return out
    }

    private data class Pick(val name: String, val number: String, val label: String)

    /** Contact suggestions for the To: field, filtered by name or digits. */
    private inner class ContactPickAdapter(private val all: List<Pick>) : BaseAdapter(), Filterable {
        private var shown: List<Pick> = emptyList()
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val p = shown[position]
            val row = (convertView as? LinearLayout) ?: LinearLayout(this@ChatThreadActivity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Ios6.cardBg(this@ChatThreadActivity))
                setPadding(Ios6.pt(this@ChatThreadActivity, 12), Ios6.pt(this@ChatThreadActivity, 7),
                    Ios6.pt(this@ChatThreadActivity, 12), Ios6.pt(this@ChatThreadActivity, 7))
                addView(Ios6.text(this@ChatThreadActivity, "", 16, Ios6.primaryText(this@ChatThreadActivity), Ios6.medium(this@ChatThreadActivity)).apply { tag = "n" })
                addView(Ios6.text(this@ChatThreadActivity, "", 13, 0xFF7F7F7F.toInt(), Ios6.medium(this@ChatThreadActivity)).apply { tag = "s" })
            }
            row.findViewWithTag<TextView>("n").text = p.name
            val num = AndroidContacts.formatNumber(p.number)
            row.findViewWithTag<TextView>("s").text = if (p.label.isNotBlank()) "${p.label} · $num" else num
            return row
        }

        override fun getFilter(): Filter = object : Filter() {
            override fun performFiltering(constraint: CharSequence?): FilterResults {
                val q = constraint?.toString()?.trim()?.lowercase().orEmpty()
                val qDigits = q.filter { it.isDigit() }
                val res = if (q.isEmpty()) emptyList() else all.filter { p ->
                    p.name.lowercase().contains(q) ||
                        (qDigits.isNotEmpty() && p.number.filter { it.isDigit() }.contains(qDigits))
                }
                return FilterResults().apply { values = res; count = res.size }
            }
            @Suppress("UNCHECKED_CAST")
            override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
                shown = (results?.values as? List<Pick>).orEmpty()
                notifyDataSetChanged()
            }
            override fun convertResultToString(resultValue: Any?): CharSequence =
                (resultValue as? Pick)?.name ?: ""
        }
    }

    private fun renderThread() {
        val rows = mutableListOf<Any>()
        if (address.isNotBlank()) {
            var lastTime = 0L
            for (m in repo.getThreadMessages(address)) {
                // iOS shows a centred timestamp when 15+ minutes pass between messages.
                if (m.date - lastTime > 15 * 60 * 1000L) rows += Stamp(m.date)
                lastTime = m.date
                rows += m
            }
        }
        adapter.rows = rows
        adapter.notifyDataSetChanged()
    }

    private data class Stamp(val time: Long)

    private inner class BubbleAdapter : BaseAdapter() {
        var rows: List<Any> = emptyList()
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 3
        override fun getItemViewType(position: Int) = when (val r = rows[position]) {
            is Stamp -> 0
            is SmsEntry -> if (r.type == 2) 1 else 2
            else -> 0
        }
        override fun isEnabled(position: Int) = false

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val ctx = this@ChatThreadActivity
            val r = rows[position]
            if (r is Stamp) {
                val t = (convertView as? TextView) ?: Ios6.text(ctx, "", 12, if (Ios6.night(ctx)) 0xFF8A909B.toInt() else 0xFF8A919B.toInt(), Ios6.bold(ctx)).apply {
                    gravity = Gravity.CENTER
                    setShadowLayer(Ios6.dp(ctx, 1).toFloat(), 0f, Ios6.dp(ctx, 1).toFloat(), Ios6.emboss(ctx))
                    setPadding(0, Ios6.pt(ctx, 10), 0, Ios6.pt(ctx, 4))
                }
                val d = Date(r.time)
                t.text = DateFormat.getDateInstance(DateFormat.MEDIUM).format(d) + " " + DateFormat.getTimeInstance(DateFormat.SHORT).format(d)
                return t
            }
            val m = r as SmsEntry
            val out = m.type == 2
            val frame = (convertView as? FrameLayout) ?: FrameLayout(ctx).apply {
                setPadding(Ios6.pt(ctx, 6), Ios6.pt(ctx, 2), Ios6.pt(ctx, 6), Ios6.pt(ctx, 2))
                val bubble = BubbleDrawable(ctx, out)
                // Outgoing bubble is green (light) in both themes, so its text stays dark;
                // the incoming bubble flips to light text in dark mode.
                val bubbleText = if (out) Color.BLACK else Ios6.primaryText(ctx)
                val text = Ios6.text(ctx, "", 15, bubbleText, Ios6.medium(ctx)).apply {
                    tag = "body"
                    background = bubble
                    setLineSpacing(Ios6.dp(ctx, 3).toFloat(), 1f)
                    val h = Ios6.pt(ctx, 12)
                    val v = Ios6.pt(ctx, 7)
                    if (out) setPadding(h, v, h + bubble.tailWidth, v + Ios6.dp(ctx, 2))
                    else setPadding(h + bubble.tailWidth, v, h, v + Ios6.dp(ctx, 2))
                    maxWidth = (resources.displayMetrics.widthPixels * 0.74f).toInt()
                    setTextIsSelectable(true)
                }
                addView(text, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    if (out) Gravity.END else Gravity.START))
            }
            frame.findViewWithTag<TextView>("body").text = m.body
            return frame
        }
    }

    override fun onDestroy() {
        bridgeClient.unbind()
        super.onDestroy()
    }
}
