package io.manoe.agent

import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.ParsedHierarchy
import io.manoe.agent.core.device.vision.UiEngineError
import io.manoe.agent.core.device.vision.UiNode

internal object TestHierarchy {
    private val REDACT_ATTRS = listOf("text", "content-desc", "hint", "hintText", "description", "value")
    fun parseBounds(raw: String?): Box {
        if (raw.isNullOrEmpty()) return Box(0, 0, 0, 0)
        val n = raw.length
        var i = 0
        var count = 0
        var v0 = 0
        var v1 = 0
        var v2 = 0
        var v3 = 0
        while (i < n && count < 4) {
            while (i < n && raw[i] != '-' && raw[i] !in '0'..'9') i++
            if (i >= n) break
            var neg = false
            if (raw[i] == '-') {
                neg = true
                i++
                if (i >= n || raw[i] !in '0'..'9') continue
            }
            var acc = 0
            while (i < n && raw[i] in '0'..'9') {
                acc = acc * 10 + (raw[i] - '0')
                i++
            }
            val v = if (neg) -acc else acc
            when (count++) {
                0 -> v0 = v
                1 -> v1 = v
                2 -> v2 = v
                3 -> v3 = v
            }
        }
        return if (count == 4) Box(v0, v1, v2, v3) else Box(0, 0, 0, 0)
    }

    fun parseHierarchy(raw: String): ParsedHierarchy {
        if (raw.isEmpty() || raw.contains("<!DOCTYPE", ignoreCase = true) || raw.contains("<!ENTITY", ignoreCase = true)) {
            throw UiEngineError("invalid_hierarchy", "invalid hierarchy")
        }
        val fastRoot = runCatching { parseFastXml(raw) }.getOrNull()
            ?: throw UiEngineError("invalid_hierarchy", "invalid hierarchy")
        return ParsedHierarchy(fastRoot)
    }

    private fun decodeXmlEntities(raw: String): String {
        if ('&' !in raw) return raw
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '&') {
                val semi = raw.indexOf(';', i + 1)
                if (semi > i + 1 && semi - i <= 12) {
                    val entity = raw.substring(i + 1, semi)
                    val decoded = when {
                        entity == "amp" -> "&"
                        entity == "lt" -> "<"
                        entity == "gt" -> ">"
                        entity == "quot" -> "\""
                        entity == "apos" -> "'"
                        entity.startsWith("#x") || entity.startsWith("#X") ->
                            entity.substring(2).toIntOrNull(16)?.let { String(Character.toChars(it)) }
                        entity.startsWith("#") ->
                            entity.substring(1).toIntOrNull()?.let { String(Character.toChars(it)) }
                        else -> null
                    }
                    if (decoded != null) {
                        sb.append(decoded)
                        i = semi + 1
                        continue
                    }
                }
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private fun parseFastXml(raw: String): UiNode? {
        class FrameBuilder(
            val tag: String,
            val attrs: LinkedHashMap<String, String>,
            val inPassword: Boolean,
            val children: ArrayList<UiNode> = ArrayList()
        )
        val stack = ArrayList<FrameBuilder>(32)
        var root: UiNode? = null
        val n = raw.length
        var i = 0
        while (i < n) {
            val lt = raw.indexOf('<', i)
            if (lt < 0) break
            i = lt + 1
            if (i >= n) return null
            val first = raw[i]
            if (first == '?') {
                val end = raw.indexOf("?>", i + 1)
                if (end < 0) return null
                i = end + 2
                continue
            }
            if (first == '!') {
                if (raw.startsWith("!--", i)) {
                    val end = raw.indexOf("-->", i + 3)
                    if (end < 0) return null
                    i = end + 3
                    continue
                }
                return null
            }
            if (first == '/') {
                i++
                val tagStart = i
                while (i < n && raw[i] != '>' && !raw[i].isWhitespace()) i++
                val closeTag = raw.substring(tagStart, i)
                val gt = raw.indexOf('>', i)
                if (gt < 0 || stack.isEmpty()) return null
                val popped = stack.removeAt(stack.lastIndex)
                if (popped.tag != closeTag) return null
                val built = UiNode(popped.tag, popped.attrs, popped.children, parseBounds(popped.attrs["bounds"]))
                if (stack.isEmpty()) {
                    if (root != null) return null
                    root = built
                } else {
                    stack.last().children.add(built)
                }
                i = gt + 1
                continue
            }
            val tagStart = i
            while (i < n && raw[i] != '>' && raw[i] != '/' && !raw[i].isWhitespace()) i++
            if (i == tagStart || i >= n) return null
            val tag = raw.substring(tagStart, i)
            val attrs = LinkedHashMap<String, String>()
            var selfClosing = false
            while (i < n) {
                while (i < n && raw[i].isWhitespace()) i++
                if (i >= n) return null
                if (raw[i] == '>') {
                    i++
                    break
                }
                if (raw[i] == '/' && i + 1 < n && raw[i + 1] == '>') {
                    selfClosing = true
                    i += 2
                    break
                }
                val nameStart = i
                while (i < n && raw[i] != '=' && !raw[i].isWhitespace() && raw[i] != '>' && raw[i] != '/') i++
                if (i == nameStart) return null
                val attrName = raw.substring(nameStart, i)
                while (i < n && raw[i].isWhitespace()) i++
                if (i >= n || raw[i] != '=') return null
                i++
                while (i < n && raw[i].isWhitespace()) i++
                if (i >= n) return null
                val quote = raw[i]
                if (quote != '"' && quote != '\'') return null
                i++
                val valStart = i
                val valEnd = raw.indexOf(quote, valStart)
                if (valEnd < 0) return null
                attrs[attrName] = decodeXmlEntities(raw.substring(valStart, valEnd))
                i = valEnd + 1
            }
            val parentPwd = stack.lastOrNull()?.inPassword == true
            val isPwd = parentPwd || attrs["password"] == "true"
            if (isPwd) {
                for (k in REDACT_ATTRS) attrs.remove(k)
            }
            if (selfClosing) {
                val built = UiNode(tag, attrs, emptyList(), parseBounds(attrs["bounds"]))
                if (stack.isEmpty()) {
                    if (root != null) return null
                    root = built
                } else {
                    stack.last().children.add(built)
                }
            } else {
                stack.add(FrameBuilder(tag, attrs, isPwd))
            }
        }
        return if (stack.isEmpty()) root else null
    }
}
