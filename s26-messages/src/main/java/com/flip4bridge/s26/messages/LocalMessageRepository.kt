package com.flip4bridge.s26.messages

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class SmsEntry(
    val id: Long,
    val address: String,
    val body: String,
    val date: Long,
    val type: Int // 1=incoming, 2=outgoing
)

/**
 * Local persistent message & contact cache for S26+ Messages.
 */
class LocalMessageRepository(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = context.getSharedPreferences("flip4_messages_cache", Context.MODE_PRIVATE)

    @Synchronized
    fun replaceAllFromSync(syncJson: String) {
        val obj = try { JSONObject(syncJson) } catch (_: Throwable) { return }
        val arr = obj.optJSONArray("messages") ?: return
        // Keep locally-deleted conversations deleted even though the Flip 4 still has them.
        val deleted = readDeletedSet()
        val toStore = if (deleted.isEmpty()) arr else {
            val f = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (threadKey(o.optString("address")) !in deleted) f.put(o)
            }
            f
        }
        prefs.edit().putString("messages_json", toStore.toString()).apply()
    }

    /** Delete a whole conversation locally and remember it so a later sync won't resurrect it. */
    @Synchronized
    fun deleteConversation(address: String) {
        val key = threadKey(address)
        val arr = readRawArray()
        val kept = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (threadKey(o.optString("address")) != key) kept.put(o)
        }
        val deleted = readDeletedSet().apply { add(key) }
        prefs.edit()
            .putString("messages_json", kept.toString())
            .putString("deleted_addresses", JSONArray(deleted.toList()).toString())
            .apply()
    }

    private fun readDeletedSet(): LinkedHashSet<String> {
        val raw = prefs.getString("deleted_addresses", "[]") ?: "[]"
        val set = LinkedHashSet<String>()
        try {
            val a = JSONArray(raw)
            for (i in 0 until a.length()) set.add(a.getString(i))
        } catch (_: Throwable) {}
        return set
    }

    private fun threadKey(address: String): String = normalizeNumber(address).ifBlank { address }

    @Synchronized
    fun appendMessage(entry: SmsEntry) {
        // A new message to/from a deleted conversation brings it back (iOS behaviour).
        val deleted = readDeletedSet()
        if (deleted.remove(threadKey(entry.address))) {
            prefs.edit().putString("deleted_addresses", JSONArray(deleted.toList()).toString()).apply()
        }
        val arr = readRawArray()
        for (i in 0 until arr.length()) {
            val existing = arr.getJSONObject(i)
            if (existing.optLong("id") == entry.id &&
                existing.optString("address") == entry.address &&
                existing.optString("body") == entry.body
            ) {
                return
            }
        }
        val item = JSONObject()
            .put("id", entry.id)
            .put("address", entry.address)
            .put("body", entry.body)
            .put("date", entry.date)
            .put("type", entry.type)
        arr.put(item)
        prefs.edit().putString("messages_json", arr.toString()).apply()
    }

    @Synchronized
    fun saveContacts(contactsJson: String) {
        val obj = try { JSONObject(contactsJson) } catch (_: Throwable) { return }
        val arr = obj.optJSONArray("contacts") ?: return
        val map = JSONObject()
        for (i in 0 until arr.length()) {
            val c = arr.getJSONObject(i)
            val num = normalizeNumber(c.optString("number"))
            val name = c.optString("name")
            if (num.isNotEmpty() && name.isNotEmpty()) {
                map.put(num, name)
            }
        }
        prefs.edit().putString("contacts_map", map.toString()).apply()
    }

    /** The S26+'s Android contacts are canonical; the Flip 4's contact list is not consulted. */
    fun resolveName(address: String): String =
        com.flip4bridge.shared.contacts.AndroidContacts.displayName(appContext, address)

    @Synchronized
    fun getAllMessages(): List<SmsEntry> {
        val arr = readRawArray()
        val list = ArrayList<SmsEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            list += SmsEntry(
                id = o.optLong("id"),
                address = o.optString("address"),
                body = o.optString("body"),
                date = o.optLong("date"),
                type = o.optInt("type", 1)
            )
        }
        return list.sortedByDescending { it.date }
    }

    fun getConversations(): List<SmsEntry> {
        val latestByAddress = LinkedHashMap<String, SmsEntry>()
        for (msg in getAllMessages()) {
            val key = normalizeNumber(msg.address).ifBlank { msg.address }
            if (!latestByAddress.containsKey(key)) {
                latestByAddress[key] = msg
            }
        }
        return latestByAddress.values.toList()
    }

    fun getThreadMessages(address: String): List<SmsEntry> {
        val target = normalizeNumber(address).ifBlank { address }
        return getAllMessages()
            .filter { (normalizeNumber(it.address).ifBlank { it.address }) == target }
            .sortedBy { it.date }
    }

    private fun readRawArray(): JSONArray {
        val raw = prefs.getString("messages_json", "[]") ?: "[]"
        return try { JSONArray(raw) } catch (_: Throwable) { JSONArray() }
    }

    companion object {
        fun normalizeNumber(num: String): String {
            val digits = num.filter { it.isDigit() }
            return if (digits.length > 10) digits.takeLast(10) else digits
        }
    }
}
