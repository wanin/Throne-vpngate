package io.nekohasekai.sagernet.ui.vpngate

import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.outbound.Outbound
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The VPN Gate node list, kept in a file of its own instead of in the profiles table: the nodes are an exit
 * catalogue, so none of them takes a group tab or a row in the database. Only the selected node is turned into an
 * outbound, when the config is generated.
 */
object VpnGateStore {

    private const val TYPE = "openvpn"
    private const val FILE = "vpngate_nodes.json"

    /** Synthetic ids: negative, well below any database row, so a picker id can never be mistaken for a profile. */
    private const val FIRST_ID = -1_000_000L

    /**
     * Whether [id] names a stored node. Values from -1 to 0 are the "no node selected" sentinels older builds wrote
     * into the settings, so they are not ids.
     */
    @JvmStatic
    fun valid(id: Long): Boolean = id <= FIRST_ID

    class Entry(
        @JvmField val id: Long,
        /** One server, not one port: the exit address is what the user cares about. */
        @JvmField val key: String,
        @JvmField val name: String,
        @JvmField val ping: Int,
        @JvmField val json: String,
    ) {
        fun outbound(): Outbound? = ProxyEntity.parseOutbound(TYPE, json).takeIf { !it.invalid }
    }

    private val lock = Any()

    private fun file(): File = File(SagerNet.application.filesDir, FILE)

    fun all(): List<Entry> = synchronized(lock) { read() }

    fun find(id: Long): Entry? = all().firstOrNull { it.id == id }

    fun isEmpty(): Boolean = all().isEmpty()

    /**
     * Appends the entries whose key is not stored yet, honouring [replace]. Returns the ids that were actually added.
     * [replace] drops the current list first, which a "same source" refresh means.
     */
    fun add(entries: List<Entry>, replace: Boolean): Int = synchronized(lock) {
        val doc = readDoc()
        if (replace) doc.entries.clear()
        val keys = doc.entries.mapTo(HashSet()) { it.key }
        var added = 0
        for (entry in entries) {
            if (!keys.add(entry.key)) continue
            doc.entries.add(Entry(doc.nextId--, entry.key, entry.name, entry.ping, entry.json))
            added++
        }
        writeDoc(doc)
        added
    }

    fun clear(): Int = synchronized(lock) {
        val doc = readDoc()
        val count = doc.entries.size
        doc.entries.clear()
        writeDoc(doc)
        count
    }

    /** Stores the measured latency of every node; nodes absent from [pings] keep what they have. */
    fun recordPings(pings: Map<String, Int>) = synchronized(lock) {
        val doc = readDoc()
        var dirty = false
        for (i in doc.entries.indices) {
            val measured = pings[doc.entries[i].key] ?: continue
            if (doc.entries[i].ping != measured) {
                val old = doc.entries[i]
                doc.entries[i] = Entry(old.id, old.key, old.name, measured, old.json)
                dirty = true
            }
        }
        if (dirty) writeDoc(doc)
    }

    /** Forgets every measured latency, so nothing measured by an older scheme keeps being shown. */
    fun clearPings() = synchronized(lock) {
        val doc = readDoc()
        var dirty = false
        for (i in doc.entries.indices) {
            val old = doc.entries[i]
            if (old.ping == 0) continue
            doc.entries[i] = Entry(old.id, old.key, old.name, 0, old.json)
            dirty = true
        }
        if (dirty) writeDoc(doc)
    }

    /** Drops the nodes whose key is in [keys]. */
    fun remove(keys: Collection<String>) = synchronized(lock) {
        if (keys.isEmpty()) return@synchronized
        val doc = readDoc()
        val removed = doc.entries.removeAll { it.key in keys }
        if (removed) writeDoc(doc)
    }

    private class Doc(var nextId: Long = FIRST_ID, val entries: MutableList<Entry> = ArrayList())

    private fun read(): List<Entry> = synchronized(lock) { readDoc().entries.toList() }

    private fun readDoc(): Doc {
        val text = try {
            file().takeIf { it.isFile }?.readText()
        } catch (_: Throwable) {
            null
        } ?: return Doc()
        return try {
            val root = JSONObject(text)
            val doc = Doc(root.optLong("next", FIRST_ID))
            val array = root.optJSONArray("entries") ?: JSONArray()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                doc.entries.add(
                    Entry(
                        item.optLong("id", 0L),
                        item.optString("key"),
                        item.optString("name"),
                        item.optInt("ping"),
                        item.optString("json"),
                    )
                )
            }
            doc
        } catch (_: Throwable) {
            Doc()
        }
    }

    private fun writeDoc(doc: Doc) {
        val array = JSONArray()
        for (entry in doc.entries) {
            array.put(
                JSONObject().apply {
                    put("id", entry.id)
                    put("key", entry.key)
                    put("name", entry.name)
                    put("ping", entry.ping)
                    put("json", entry.json)
                }
            )
        }
        val root = JSONObject().apply {
            put("next", doc.nextId)
            put("entries", array)
        }
        val target = file()
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            tmp.writeText(root.toString())
            if (!tmp.renameTo(target)) {
                target.writeText(root.toString())
                tmp.delete()
            }
        } catch (_: Throwable) {
            tmp.delete()
        }
    }
}