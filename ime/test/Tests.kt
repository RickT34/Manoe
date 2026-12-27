package io.droidbox.ime

import java.util.Base64

private class Fake : Editor {
    var text = "abc"
    var start = 1
    var end = 1
    var actions = 0
    var commits = 0
    var active = true
    var readable = true
    var ignore = false
    var afterSelection = {}
    override var multiline = false
    override var advertised: String? = "search"
    override fun current() = active
    override fun read() = if (readable) Field(text, start, end) else null
    override fun select(start: Int, end: Int): Boolean {
        this.start = start
        this.end = end
        afterSelection()
        return true
    }
    override fun commit(text: String): Boolean {
        commits++
        if (!ignore) {
            this.text = this.text.replaceRange(start, end, text)
            start += text.length
            end = start
        }
        return true
    }
    override fun delete(count: Int): Boolean {
        start = text.offsetByCodePoints(start, -count)
        return commit("")
    }
    override fun perform(action: String): Boolean { check(action == advertised); actions++; return true }
}

private fun encoded(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())

fun main() {
    check(authorized(2000, true) && authorized(0, true))
    check(!authorized(2000, false) && !authorized(0, false) && !authorized(1000, true))
    val editor = Fake()
    val session = Session(editor)
    fun ready() = session.run(Command.parse("ready", emptyMap())!!) { false }.focus!!
    val token = ready()
    var seq = 0
    fun args(id: Int) = mapOf("request_id" to id.toString().padStart(32, '0'), "focus" to token)
    fun command(action: String, text: String? = null): Command {
        val extra = when {
            text == null -> emptyMap()
            action == "delete" -> mapOf("count" to text)
            else -> mapOf("payload" to encoded(text))
        }
        return Command.parse(action, args(++seq) + extra)!!
    }
    fun run(cmd: Command) = session.run(cmd) { false }.code
    for (bad in listOf("", "+w==", "_w", "YQ==", "YR", "A", encoded("x".repeat(8193)))) {
        check(Command.parse("insert", args(0) + ("payload" to bad)) == null)
    }
    check(Command.parse("insert", args(0) + ("payload" to encoded("a".repeat(8192)))) != null)
    check(Command.parse("clear", args(0) - "focus") == null)
    check(Command.parse("delete", args(0) + ("count" to "1025")) == null)
    check(Command.parse("send", args(0)) == null)
    check(Command.parse("status", args(0)) == null)

    val input = command("insert", "中\uD83D\uDE00")
    check(run(input) == "verified" && editor.text == "a中\uD83D\uDE00bc")
    check(run(input) == "duplicate" && editor.commits == 1)
    check(run(command("delete", "1")) == "verified" && editor.text == "a中bc")
    check(run(command("append", "z")) == "verified" && editor.text == "a中bcz")
    check(run(command("replace", "ok")) == "verified" && editor.text == "ok")
    check(run(command("clear")) == "verified" && editor.text.isEmpty())
    check(run(command("delete", "1")) == "unsupported")
    check(run(command("insert", "\n")) == "unsupported")
    check(run(command("search")) == "accepted")
    check(run(command("enter")) == "unsupported")
    editor.advertised = "enter"
    check(run(command("enter")) == "accepted" && editor.actions == 2)
    editor.multiline = true
    check(run(command("search")) == "unsupported")
    check(run(command("enter")) == "verified" && editor.text == "\n" && editor.actions == 2)
    fun submit(name: String) = Command.parse("insert", args(++seq) +
        mapOf("payload" to encoded("test"), "editor_action" to name))!!
    editor.multiline = isMultiline(0x20001)
    editor.advertised = advertisedAction(0x40000003, 0)
    check(editor.multiline && editor.advertised == "search")
    check(advertisedAction(0x40000003, 42) == null)
    check(advertisedAction(0x40000004, 0) == null)
    val search = submit("search")
    check(run(search) == "action_accepted" && editor.actions == 3)
    check(run(search) == "duplicate" && editor.actions == 3)
    check(run(submit("send")) == "unsupported" && editor.actions == 3)
    check(run(submit("enter")) == "verified" && editor.text.endsWith("test\n"))
    check(editor.actions == 3)
    editor.multiline = false
    for (name in listOf("send", "next", "go", "done", "search", "enter")) {
        editor.advertised = null
        val before = editor.commits
        check(run(submit(name)) == "unsupported" && editor.commits == before)
        editor.advertised = name
        val request = submit(name)
        val count = editor.actions
        check(run(request) == "action_accepted")
        check(run(request) == "duplicate" && editor.actions == count + 1)
    }
    editor.readable = false
    check(run(submit("enter")) == "unsupported")
    check(run(command("clear")) == "unsupported")
    check(run(command("insert", "x")) == "accepted")
    editor.readable = true
    editor.ignore = true
    check(run(command("insert", "y")) == "unknown")
    val n = editor.commits
    val clear = command("clear")
    check(Session(editor).run(clear) { false }.code == "stale_focus")
    check(session.run(clear) { true }.code == "unknown")
    editor.afterSelection = { editor.active = false }
    check(run(clear) == "unknown" && editor.commits == n)
    check(run(clear) == "not_ready")
    editor.active = true
    var timedOut = false
    editor.start = 0
    editor.end = 0
    editor.afterSelection = { timedOut = true }
    val delayed = command("append", "late")
    check(session.run(delayed) { timedOut }.code == "unknown")
    check(run(delayed) == "duplicate" && editor.commits == n)
    repeat(256) { run(command("search")) }
    check(ready() != token && run(input) == "stale_focus")
    println("Protocol and editor checks passed")
}
