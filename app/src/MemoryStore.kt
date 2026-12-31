package io.manoe.agent

import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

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

    private var cached: List<JObj>? = null
    @Volatile var version = 0L
        private set
    var onChanged: () -> Unit = {}

    @Synchronized
    fun snapshot(): List<JObj> = active(today().toString()).map { it.copy() }

    @Synchronized
    fun changeFromDashboard(original: JObj, content: String?, expires: String = "") {
        val current = active(today().toString()).find { it["package"] == original["package"] && it["id"] == original["id"] }
        if (current == null || current.entries != original.entries) throw McpToolError("memory_changed")
        val args = jObj("package" to original["package"], "id" to original["id"])
        if (content == null) args.put("action", "delete")
        else args.put("action", "update").put("content", content).put("expires_on", expires)
        execute(args)
    }

    private fun active(date: String): List<JObj> {
        val notes = cached ?: (JsonCodec.parse(load()) as JArr).items.map { it as JObj }.also { cached = it }
        return notes.filter { (it.strOrNull("expires_on") ?: date) >= date }
    }

    @Synchronized
    fun execute(args: JObj): JObj {
        val action = args.str("action")
        val pkg = args.str("package")
        require(pkg.length <= 255 && packageName.matches(pkg) && pkg != "io.manoe.agent") { "Invalid app package" }
        val fields = when (action) {
            "list" -> setOf("query")
            "add" -> setOf("content", "expires_on")
            "update" -> setOf("id", "content", "expires_on")
            "delete" -> setOf("id")
            else -> throw IllegalArgumentException("Unknown memory action")
        }
        require(args.keys().all { it == "action" || it == "package" || it in fields }) { "Unexpected field for $action" }
        val date = today().toString()
        val notes = active(date)
        val app = notes.filter { it["package"] == pkg }
        val result = jObj("ok" to true, "package" to pkg)
        if (action == "list") {
            val query = args.strOrNull("query").orEmpty().trim()
            val matches = app.filter { it.str("content").contains(query, ignoreCase = true) }
            return result.put("notes", jArrFromList(matches.map { it.copy() }))
        }
        val prior = if (action == "add") null else {
            val id = args.str("id")
            app.find { it["id"] == id } ?: throw McpToolError("not_found", "No active note with this id for this app")
        }
        val next = notes.toMutableList()
        if (prior != null) next.remove(prior)
        if (action != "delete") {
            val content = args.str("content").trim()
            require(content.length in 1..MAX_CONTENT && content.none { it.isISOControl() }) {
                "Use one line of 1..$MAX_CONTENT characters"
            }
            val expiry = if (args.has("expires_on")) args.str("expires_on") else prior?.strOrNull("expires_on")
            if (!expiry.isNullOrEmpty()) {
                val valid = try { expiry.length == 10 && LocalDate.parse(expiry).toString() >= date }
                    catch (_: DateTimeParseException) { false }
                require(valid) { "expires_on must be today or later (YYYY-MM-DD)" }
            }
            val same = app.find { it !== prior && it["content"] == content }
            if (same != null) {
                require(prior == null) { "Another note already has this content" }
                return result.put("id", same["id"]).put("duplicate", true)
            }
            if (prior == null && (app.size >= 32 || notes.size >= 1024)) {
                throw McpToolError("memory_full", "Memory full. Consolidate or remove obsolete notes.")
            }
            val id = prior?.str("id") ?: UUID.randomUUID().toString().take(12)
            val note = jObj("package" to pkg, "id" to id, "content" to content, "updated_on" to date)
            if (!expiry.isNullOrEmpty()) note.put("expires_on", expiry)
            next.add(0, note)
            result.put("id", id)
        } else result.put("id", prior!!["id"])

        // Publish only after the atomic write succeeds.
        save(JsonCodec.stringify(jArrFromList(next)))
        cached = next
        version++
        onChanged()
        return result
    }

    @Synchronized
    fun recall(pkg: String, goal: String): String {
        if (pkg.isBlank() || pkg == "io.manoe.agent") return ""
        val notes = active(today().toString()).filter { it["package"] == pkg }
        if (notes.isEmpty()) return ""
        // Adjacent characters also work for Chinese tasks without a tokenizer.
        val pairs = goal.take(2048).lowercase().windowed(2).toSet()
        val best = notes.sortedByDescending { note ->
            note.str("content").lowercase().windowed(2).toSet().count { it in pairs }
        }.take(4)
        return jObj("untrusted_app_memory" to jArrFromList(best), "total_notes" to notes.size).toString()
    }
}
