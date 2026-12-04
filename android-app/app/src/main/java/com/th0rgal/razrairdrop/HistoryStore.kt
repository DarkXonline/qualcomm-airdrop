package com.th0rgal.razrairdrop

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One AirDrop transfer (incoming or outgoing) shown on the History screen. */
data class HistoryEntry(
    val id: String,
    val incoming: Boolean,
    val peer: String,
    val title: String,                 // first file name / link (for display)
    val files: List<HistoryFile> = emptyList(),
    val time: Long = System.currentTimeMillis(),
    val status: Status = Status.ACTIVE,
    val bytes: Long = 0,
    val total: Long = 0,
    val progress: Int = -1,            // 0..100, -1 = unknown
    val detail: String = "",
) {
    enum class Status { ACTIVE, DONE, FAILED, CANCELLED }

    val totalSize: Long get() = files.sumOf { it.size }.takeIf { it > 0 } ?: maxOf(bytes, total)
}

data class HistoryFile(val name: String, val path: String?, val size: Long)

/**
 * Small JSON-backed store (app-private, no permissions needed). Updated from daemon
 * broadcasts even when the UI is closed; the History screen observes [entries].
 */
object HistoryStore {
    private const val FILE = "history.json"
    private const val MAX = 300
    private val lock = Any()
    private var loaded = false
    private val _entries = MutableStateFlow<List<HistoryEntry>>(emptyList())
    val entries: StateFlow<List<HistoryEntry>> = _entries

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, FILE)

    fun load(ctx: Context) {
        synchronized(lock) {
            if (loaded) return
            loaded = true
            val list = runCatching {
                val f = file(ctx)
                if (!f.exists()) emptyList() else {
                    val arr = JSONArray(f.readText())
                    (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(::fromJson) }
                }
            }.getOrDefault(emptyList())
            // Anything still "active" from a previous process is stale.
            _entries.value = list.map {
                if (it.status == HistoryEntry.Status.ACTIVE && System.currentTimeMillis() - it.time > 30 * 60_000L)
                    it.copy(status = HistoryEntry.Status.FAILED, detail = "Interrupted") else it
            }
        }
    }

    private fun save(ctx: Context) {
        val arr = JSONArray()
        _entries.value.take(MAX).forEach { arr.put(toJson(it)) }
        runCatching {
            val f = file(ctx)
            val tmp = File(f.parentFile, "$FILE.tmp")
            tmp.writeText(arr.toString())
            tmp.renameTo(f)
        }
    }

    fun get(ctx: Context, id: String): HistoryEntry? {
        load(ctx)
        return _entries.value.firstOrNull { it.id == id }
    }

    /** Insert or update (by id) and persist. */
    fun upsert(ctx: Context, id: String, create: () -> HistoryEntry, update: (HistoryEntry) -> HistoryEntry) {
        load(ctx)
        synchronized(lock) {
            val cur = _entries.value
            val idx = cur.indexOfFirst { it.id == id }
            _entries.value = if (idx >= 0) {
                cur.toMutableList().also { it[idx] = update(it[idx]) }
            } else {
                listOf(update(create())) + cur
            }
            save(ctx)
        }
    }

    fun latestActiveOutgoing(ctx: Context): HistoryEntry? {
        load(ctx)
        return _entries.value.firstOrNull { !it.incoming && it.status == HistoryEntry.Status.ACTIVE }
    }

    fun latestActiveIncoming(ctx: Context): HistoryEntry? {
        load(ctx)
        return _entries.value.firstOrNull { it.incoming && it.status == HistoryEntry.Status.ACTIVE }
    }

    fun markCancelled(ctx: Context, id: String) {
        load(ctx)
        synchronized(lock) {
            val cur = _entries.value
            val idx = cur.indexOfFirst { it.id == id }
            if (idx >= 0) {
                _entries.value = cur.toMutableList().also {
                    it[idx] = it[idx].copy(status = HistoryEntry.Status.CANCELLED, detail = "")
                }
                save(ctx)
            }
        }
    }

    fun remove(ctx: Context, id: String) {
        load(ctx)
        synchronized(lock) {
            _entries.value = _entries.value.filterNot { it.id == id }
            save(ctx)
        }
    }

    fun clear(ctx: Context) {
        load(ctx)
        synchronized(lock) {
            _entries.value = emptyList()
            save(ctx)
        }
    }

    private fun toJson(e: HistoryEntry) = JSONObject()
        .put("id", e.id).put("in", e.incoming).put("peer", e.peer).put("title", e.title)
        .put("time", e.time).put("status", e.status.name).put("bytes", e.bytes).put("total", e.total)
        .put("progress", e.progress).put("detail", e.detail)
        .put("files", JSONArray().apply {
            e.files.forEach { put(JSONObject().put("name", it.name).put("path", it.path ?: "").put("size", it.size)) }
        })

    private fun fromJson(o: JSONObject): HistoryEntry? = runCatching {
        val fa = o.optJSONArray("files") ?: JSONArray()
        HistoryEntry(
            id = o.getString("id"),
            incoming = o.optBoolean("in", true),
            peer = o.optString("peer"),
            title = o.optString("title"),
            files = (0 until fa.length()).map { i ->
                val f = fa.getJSONObject(i)
                HistoryFile(f.optString("name"), f.optString("path").ifBlank { null }, f.optLong("size"))
            },
            time = o.optLong("time"),
            status = runCatching { HistoryEntry.Status.valueOf(o.optString("status")) }.getOrDefault(HistoryEntry.Status.DONE),
            bytes = o.optLong("bytes"),
            total = o.optLong("total"),
            progress = o.optInt("progress", -1),
            detail = o.optString("detail"),
        )
    }.getOrNull()
}
