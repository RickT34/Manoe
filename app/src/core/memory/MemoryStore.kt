package io.manoe.agent.core.memory

import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.json.jArrFromList
import io.manoe.agent.core.json.jObj
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

internal class MemoryError(val code: String, message: String = code) : Exception(message)

internal data class MemoryNote(val pkg: String, val id: String, val content: String, val updated: String, val expires: String?) {
    fun json(): JObj = jObj("package" to pkg, "id" to id, "content" to content, "updated_on" to updated).also {
        if (!expires.isNullOrEmpty()) it.put("expires_on", expires)
    }
}

internal data class MemoryChange(val id: String, val duplicate: Boolean = false)

/** Shared by the built-in runner and all authorized MCP sessions. Newest notes first. */
internal class MemoryStore(
    private val load: () -> String = { "[]" },
    private val save: (String) -> Unit = {},
    private val today: () -> LocalDate = { LocalDate.now() }
) {
    companion object {
        const val MAX_CONTENT = 256
        private val packageName = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*")
    }

    private var cached: List<MemoryNote>? = null
    @Volatile var version = 0L
        private set
    var onChanged: () -> Unit = {}

    @Synchronized
    fun snapshot(): List<MemoryNote> = active(today().toString())

    @Synchronized
    fun edit(original: MemoryNote, content: String?, expires: String = "") {
        val current = snapshot().find { it.pkg == original.pkg && it.id == original.id }
        if (current != original) throw MemoryError("memory_changed")
        change(original.pkg, original.id, content, expires)
    }

    private fun active(date: String): List<MemoryNote> {
        val notes = cached ?: (JsonCodec.parse(load()) as JArr).items.map {
            val obj = it as JObj
            MemoryNote(obj.str("package"), obj.str("id"), obj.str("content"), obj.str("updated_on"),
                obj.strOrNull("expires_on"))
        }.also { cached = it }
        return notes.filter { (it.expires ?: date) >= date }
    }

    private fun checkPackage(pkg: String) {
        require(pkg.length <= 255 && packageName.matches(pkg) && pkg != "io.manoe.agent") { "Invalid app package" }
    }

    fun list(pkg: String, query: String): List<MemoryNote> {
        checkPackage(pkg)
        return snapshot().filter { it.pkg == pkg && it.content.contains(query, ignoreCase = true) }
    }

    @Synchronized
    fun change(pkg: String, id: String?, content: String?, expiry: String?): MemoryChange {
        checkPackage(pkg)
        val date = today().toString()
        val notes = active(date)
        val app = notes.filter { it.pkg == pkg }
        val prior = id?.let { key -> app.find { it.id == key }
            ?: throw MemoryError("not_found", "No active note with this id for this app") }
        val next = notes.toMutableList()
        if (prior != null) next.remove(prior)
        val changedId: String
        if (content != null) {
            val text = content.trim()
            require(text.length in 1..MAX_CONTENT && text.none { it.isISOControl() }) {
                "Use one line of 1..$MAX_CONTENT characters"
            }
            val expiryDate = expiry ?: prior?.expires
            if (!expiryDate.isNullOrEmpty()) {
                val valid = try { expiryDate.length == 10 && LocalDate.parse(expiryDate).toString() >= date }
                    catch (_: DateTimeParseException) { false }
                require(valid) { "expires_on must be today or later (YYYY-MM-DD)" }
            }
            val same = app.find { it !== prior && it.content == text }
            if (same != null) {
                require(prior == null) { "Another note already has this content" }
                return MemoryChange(same.id, duplicate = true)
            }
            if (prior == null && (app.size >= 32 || notes.size >= 1024)) {
                throw MemoryError("memory_full", "Memory full. Consolidate or remove obsolete notes.")
            }
            changedId = id ?: UUID.randomUUID().toString().take(12)
            next.add(0, MemoryNote(pkg, changedId, text, date, expiryDate?.takeIf { it.isNotEmpty() }))
        } else changedId = requireNotNull(id)

        // Publish only after the atomic write succeeds.
        save(JsonCodec.stringify(jArrFromList(next.map { it.json() })))
        cached = next
        version++
        onChanged()
        return MemoryChange(changedId)
    }

    @Synchronized
    fun recall(pkg: String, goal: String): String {
        if (pkg.isBlank() || pkg == "io.manoe.agent") return ""
        val notes = active(today().toString()).filter { it.pkg == pkg }
        if (notes.isEmpty()) return ""
        // Adjacent characters also work for Chinese tasks without a tokenizer.
        val pairs = goal.take(2048).lowercase().windowed(2).toSet()
        val best = notes.sortedByDescending { note ->
            note.content.lowercase().windowed(2).toSet().count { it in pairs }
        }.take(4)
        return jObj("untrusted_app_memory" to jArrFromList(best.map { it.json() }), "total_notes" to notes.size).toString()
    }
}
