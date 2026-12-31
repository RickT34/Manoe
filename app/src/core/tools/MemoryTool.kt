package io.manoe.agent.core.tools

import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jArrFromList
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.memory.MemoryStore

internal class MemoryTool(private val store: MemoryStore) {
    fun execute(args: JObj): JObj {
        val action = args.str("action")
        val pkg = args.str("package")
        val fields = when (action) {
            "list" -> setOf("query")
            "add" -> setOf("content", "expires_on")
            "update" -> setOf("id", "content", "expires_on")
            "delete" -> setOf("id")
            else -> throw IllegalArgumentException("Unknown memory action")
        }
        require(args.keys().all { it == "action" || it == "package" || it in fields }) { "Unexpected field for $action" }
        val result = jObj("ok" to true, "package" to pkg)
        if (action == "list") {
            val notes = store.list(pkg, args.strOrNull("query").orEmpty().trim())
            return result.put("notes", jArrFromList(notes.map { it.json() }))
        }
        val change = store.change(pkg,
            id = if (action == "add") null else args.str("id"),
            content = if (action == "delete") null else args.str("content"),
            expiry = if (args.has("expires_on")) args.str("expires_on") else null)
        if (change.duplicate) result.put("duplicate", true)
        return result.put("id", change.id)
    }
}
