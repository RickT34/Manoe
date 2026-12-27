package io.droidbox.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Base64
import java.util.UUID

internal const val MAX_FIELD = 16384
private const val MAX_BYTES = 8192
private const val MAX_IDS = 256
private val idPattern = Regex("[0-9a-f]{32}")
private val payloadPattern = Regex("[A-Za-z0-9_-]+")

internal fun authorized(uid: Int, dump: Boolean) = dump && (uid == 0 || uid == 2000)

internal fun isMultiline(type: Int) = type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
    type and (InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE) != 0

internal fun advertisedAction(options: Int, actionId: Int): String? {
    if (actionId != 0) return null
    val action = options and EditorInfo.IME_MASK_ACTION
    // An explicit Search does not replace the editor's Enter key.
    if (action == EditorInfo.IME_ACTION_SEARCH) return "search"
    if (options and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) return null
    return when (action) {
        EditorInfo.IME_ACTION_DONE -> "done"
        EditorInfo.IME_ACTION_GO -> "go"
        EditorInfo.IME_ACTION_NEXT -> "next"
        EditorInfo.IME_ACTION_SEND -> "send"
        EditorInfo.IME_ACTION_NONE -> "enter"
        else -> null
    }
}

private fun decode(encoded: String): String? {
    if (encoded.length > (MAX_BYTES * 4 + 2) / 3 || !payloadPattern.matches(encoded)) return null
    return try {
        val bytes = Base64.getUrlDecoder().decode(encoded)
        if (bytes.size > MAX_BYTES || Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) != encoded) return null
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: CharacterCodingException) {
        null
    }
}

internal class Command private constructor(
    val action: String, val id: String, val focus: String,
    val text: String = "", val count: Int = 0, val editorAction: String? = null
) {
    companion object {
        fun parse(method: String, args: Map<String, String>): Command? {
            if (method == "status" || method == "ready") {
                return if (args.isEmpty()) Command(method, "", "") else null
            }
            val id = args["request_id"] ?: return null
            val focus = args["focus"] ?: return null
            if (!idPattern.matches(id) || !idPattern.matches(focus)) return null
            return when (method) {
                "insert", "append", "replace" -> {
                    val action = args["editor_action"]
                    if (action != null && action !in setOf("search", "done", "next", "go", "send", "enter")) return null
                    if (args.size != (if (action == null) 3 else 4)) return null
                    val text = decode(args["payload"] ?: return null) ?: return null
                    Command(method, id, focus, text, editorAction = action)
                }
                "delete" -> {
                    if (args.size != 3) return null
                    val value = args["count"] ?: return null
                    val n = value.toIntOrNull() ?: return null
                    if (n !in 1..1024 || n.toString() != value) return null
                    Command(method, id, focus, count = n)
                }
                "clear", "enter", "search" -> if (args.size == 2) Command(method, id, focus) else null
                else -> null
            }
        }
    }
}

internal class Reply(val code: String, val focus: String? = null)
internal class Field(val text: String, val start: Int, val end: Int)

internal interface Editor {
    val multiline: Boolean
    val advertised: String?
    fun current(): Boolean
    fun read(): Field?
    fun select(start: Int, end: Int): Boolean
    fun commit(text: String): Boolean
    fun delete(count: Int): Boolean
    fun perform(action: String): Boolean
}

// Confined to the IME main looper. Only request IDs survive a call.
internal class Session(private val editor: Editor) {
    private fun newToken() = UUID.randomUUID().toString().replace("-", "")
    private var token = newToken()
    private val seen = LinkedHashSet<String>()

    fun run(cmd: Command, expired: () -> Boolean): Reply {
        fun valid() = !expired() && editor.current()
        if (expired()) return Reply("unknown")
        if (!editor.current()) return Reply("not_ready")
        if (cmd.id.isEmpty()) return Reply("ready", token)
        if (token != cmd.focus) return Reply("stale_focus")
        if (!seen.add(cmd.id)) return Reply("duplicate")
        // Retire this entire generation before any ID could be evicted.
        if (seen.size == MAX_IDS) {
            token = newToken()
            seen.clear()
        }

        val action = cmd.action
        if (action == "search" || (action == "enter" && !editor.multiline)) {
            if (action != editor.advertised) return Reply("unsupported")
            if (!valid()) return Reply("unknown")
            val sent = editor.perform(action)
            return Reply(if (sent && valid()) "accepted" else "unknown")
        }

        val follow = cmd.editorAction
        val newline = follow == "enter" && editor.multiline
        if (follow != null && !newline && follow != editor.advertised) return Reply("unsupported")
        val text = if (action == "enter") "\n" else cmd.text + if (newline) "\n" else ""
        if (!editor.multiline && text.any { it == '\n' || it == '\r' }) return Reply("unsupported")
        val before = editor.read()
        if (!valid()) return Reply("unknown")
        if (before == null) {
            if (follow != null) return Reply("unsupported")
            if (action != "insert" && action != "enter") return Reply("unsupported")
            return Reply(if (editor.commit(text) && valid()) "accepted" else "unknown")
        }

        var start = minOf(before.start, before.end)
        var end = maxOf(before.start, before.end)
        when (action) {
            "delete" -> {
                if (start != end || before.text.codePointCount(0, start) < cmd.count) return Reply("unsupported")
                start = before.text.offsetByCodePoints(start, -cmd.count)
            }
            "append" -> { start = before.text.length; end = start }
            "replace", "clear" -> { start = 0; end = before.text.length }
        }
        val expected = before.text.replaceRange(start, end, text)
        if (expected.length > MAX_FIELD) return Reply("unsupported")
        if (action != "delete" && (start != before.start || end != before.end)) {
            if (!valid() || !editor.select(start, end) || !valid()) return Reply("unknown")
            val selected = editor.read() ?: return Reply("unknown")
            if (selected.text != before.text || selected.start != start || selected.end != end) return Reply("unknown")
        }
        if (!valid()) return Reply("unknown")
        val sent = if (action == "delete") editor.delete(cmd.count) else editor.commit(text)
        if (!sent || !valid()) return Reply("unknown")
        val after = editor.read()
        if (follow != null && !newline) {
            // Never dispatch an editor action unless this request changed the expected field.
            if (!valid() || after?.text != expected || before.text == expected ||
                editor.advertised != follow) return Reply("unknown")
            return Reply(if (editor.perform(follow)) "action_accepted" else "unknown")
        }
        return when {
            !valid() -> Reply("unknown")
            after == null -> Reply("accepted")
            after.text != expected -> Reply("unknown")
            before.text == expected -> Reply("accepted")
            else -> Reply("verified")
        }
    }
}
