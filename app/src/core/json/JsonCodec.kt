package io.manoe.agent.core.json

internal class JsonSyntaxError(message: String) : IllegalArgumentException(message)

internal class JObj(val entries: LinkedHashMap<String, Any?> = LinkedHashMap()) {
    fun put(key: String, value: Any?): JObj {
        entries[key] = value
        return this
    }

    operator fun get(key: String): Any? = entries[key]
    fun has(key: String): Boolean = entries.containsKey(key)
    fun keys(): Set<String> = entries.keys
    fun size(): Int = entries.size
    fun remove(key: String): Any? = entries.remove(key)

    fun strOrNull(key: String): String? = when (val v = entries[key]) {
        null -> null
        is String -> v
        else -> throw IllegalArgumentException("$key must be string")
    }

    fun str(key: String): String =
        strOrNull(key) ?: throw IllegalArgumentException("$key is required")

    fun boolOrNull(key: String): Boolean? = when (val v = entries[key]) {
        null -> null
        is Boolean -> v
        else -> throw IllegalArgumentException("$key must be boolean")
    }

    fun intOrNull(key: String): Int? = when (val v = entries[key]) {
        null -> null
        is Long -> {
            if (v < Int.MIN_VALUE || v > Int.MAX_VALUE) throw IllegalArgumentException("$key out of int range")
            v.toInt()
        }
        is Int -> v
        else -> throw IllegalArgumentException("$key must be integer")
    }

    fun doubleOrNull(key: String): Double? = when (val v = entries[key]) {
        null -> null
        is Double -> v
        is Long -> v.toDouble()
        is Int -> v.toDouble()
        else -> throw IllegalArgumentException("$key must be number")
    }

    fun objOrNull(key: String): JObj? = when (val v = entries[key]) {
        null -> null
        is JObj -> v
        else -> throw IllegalArgumentException("$key must be object")
    }

    fun arrOrNull(key: String): JArr? = when (val v = entries[key]) {
        null -> null
        is JArr -> v
        else -> throw IllegalArgumentException("$key must be array")
    }

    fun copy(): JObj = JObj(LinkedHashMap(entries))

    override fun toString(): String = JsonCodec.stringify(this)
}

internal class JArr(val items: ArrayList<Any?> = ArrayList()) {
    fun add(value: Any?): JArr {
        items.add(value)
        return this
    }

    val size: Int get() = items.size
    operator fun get(index: Int): Any? = items[index]
    override fun toString(): String = JsonCodec.stringify(this)
}

internal fun jObj(vararg pairs: Pair<String, Any?>): JObj {
    val map = LinkedHashMap<String, Any?>(pairs.size * 2)
    for ((k, v) in pairs) map[k] = v
    return JObj(map)
}

internal fun jArr(vararg items: Any?): JArr {
    val list = ArrayList<Any?>(items.size)
    for (v in items) list.add(v)
    return JArr(list)
}

internal fun jArrFromList(items: List<Any?>): JArr = JArr(ArrayList(items))

internal object JsonCodec {
    private const val MAX_DEPTH = 64

    fun parse(input: String): Any? {
        val p = Parser(input)
        val value = p.parseValue(0)
        p.skipWhitespace()
        if (p.pos != input.length) throw JsonSyntaxError("trailing characters at ${p.pos}")
        return value
    }

    fun parseObject(input: String): JObj =
        parse(input) as? JObj ?: throw JsonSyntaxError("expected JSON object")

    fun stringify(value: Any?): String {
        val sb = StringBuilder(128)
        write(sb, value)
        return sb.toString()
    }

    fun writeTo(out: Appendable, value: Any?) {
        write(out, value)
    }

    fun prettyStringify(value: Any?, indent: Int = 2): String {
        val sb = StringBuilder(512)
        writePretty(sb, value, indent.coerceIn(1, 8), 0)
        sb.append('\n')
        return sb.toString()
    }

    private fun appendIndent(sb: StringBuilder, spaces: Int) {
        for (i in 0 until spaces) sb.append(' ')
    }

    private fun writePretty(sb: StringBuilder, value: Any?, indent: Int, depth: Int) {
        when (value) {
            is JObj -> {
                if (value.entries.isEmpty()) {
                    sb.append("{}")
                    return
                }
                sb.append("{\n")
                var first = true
                for ((k, v) in value.entries) {
                    if (!first) sb.append(",\n")
                    first = false
                    appendIndent(sb, (depth + 1) * indent)
                    writeString(sb, k)
                    sb.append(": ")
                    writePretty(sb, v, indent, depth + 1)
                }
                sb.append('\n')
                appendIndent(sb, depth * indent)
                sb.append('}')
            }
            is JArr -> {
                if (value.items.isEmpty()) {
                    sb.append("[]")
                    return
                }
                sb.append("[\n")
                for (i in 0 until value.items.size) {
                    if (i > 0) sb.append(",\n")
                    appendIndent(sb, (depth + 1) * indent)
                    writePretty(sb, value.items[i], indent, depth + 1)
                }
                sb.append('\n')
                appendIndent(sb, depth * indent)
                sb.append(']')
            }
            is List<*> -> writePretty(sb, jArrFromList(value), indent, depth)
            is Map<*, *> -> {
                val obj = JObj()
                for ((k, v) in value) obj.put(k.toString(), v)
                writePretty(sb, obj, indent, depth)
            }
            else -> write(sb, value)
        }
    }

    private fun write(sb: Appendable, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int -> sb.append(value.toString())
            is Long -> sb.append(value.toString())
            is Double -> {
                if (value.isNaN() || value.isInfinite()) sb.append("null")
                else sb.append(value.toString())
            }
            is Float -> {
                if (value.isNaN() || value.isInfinite()) sb.append("null")
                else sb.append(value.toString())
            }
            is String -> writeString(sb, value)
            is JObj -> {
                sb.append('{')
                var first = true
                for ((k, v) in value.entries) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k)
                    sb.append(':')
                    write(sb, v)
                }
                sb.append('}')
            }
            is JArr -> {
                sb.append('[')
                for (i in 0 until value.items.size) {
                    if (i > 0) sb.append(',')
                    write(sb, value.items[i])
                }
                sb.append(']')
            }
            is List<*> -> {
                sb.append('[')
                for (i in value.indices) {
                    if (i > 0) sb.append(',')
                    write(sb, value[i])
                }
                sb.append(']')
            }
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    write(sb, v)
                }
                sb.append('}')
            }
            else -> writeString(sb, value.toString())
        }
    }

    private fun writeString(sb: Appendable, s: String) {
        sb.append('"')
        for (i in s.indices) {
            when (val ch = s[i]) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append(String.format("\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    private class Parser(private val s: String) {
        var pos = 0

        fun skipWhitespace() {
            while (pos < s.length) {
                when (s[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        fun parseValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw JsonSyntaxError("nesting too deep")
            skipWhitespace()
            if (pos >= s.length) throw JsonSyntaxError("unexpected end of input")
            return when (s[pos]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw JsonSyntaxError("unexpected char '${s[pos]}' at $pos")
            }
        }

        private fun parseLiteral(lit: String, value: Any?): Any? {
            if (!s.regionMatches(pos, lit, 0, lit.length)) {
                throw JsonSyntaxError("invalid literal at $pos")
            }
            pos += lit.length
            return value
        }

        private fun parseObject(depth: Int): JObj {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return JObj(map)
            }
            while (true) {
                skipWhitespace()
                if (pos >= s.length || s[pos] != '"') throw JsonSyntaxError("expected key at $pos")
                val key = parseString()
                skipWhitespace()
                if (pos >= s.length || s[pos] != ':') throw JsonSyntaxError("expected ':' at $pos")
                pos++
                map[key] = parseValue(depth)
                skipWhitespace()
                if (pos >= s.length) throw JsonSyntaxError("unterminated object")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return JObj(map)
                    }
                    else -> throw JsonSyntaxError("expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(depth: Int): JArr {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return JArr(list)
            }
            while (true) {
                list.add(parseValue(depth))
                skipWhitespace()
                if (pos >= s.length) throw JsonSyntaxError("unterminated array")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return JArr(list)
                    }
                    else -> throw JsonSyntaxError("expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < s.length) {
                val ch = s[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (pos >= s.length) throw JsonSyntaxError("unterminated escape")
                        when (val esc = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw JsonSyntaxError("short unicode escape")
                                val hex = s.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw JsonSyntaxError("invalid unicode escape \\u$hex")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw JsonSyntaxError("invalid escape \\$esc")
                        }
                    }
                    ch.code < 0x20 -> throw JsonSyntaxError("unescaped control char")
                    else -> sb.append(ch)
                }
            }
            throw JsonSyntaxError("unterminated string")
        }

        private fun parseNumber(): Any {
            val start = pos
            if (s[pos] == '-') pos++
            if (pos >= s.length) throw JsonSyntaxError("invalid number")
            if (s[pos] == '0') {
                pos++
            } else if (s[pos] in '1'..'9') {
                while (pos < s.length && s[pos] in '0'..'9') pos++
            } else {
                throw JsonSyntaxError("invalid number at $pos")
            }
            var isFloat = false
            if (pos < s.length && s[pos] == '.') {
                isFloat = true
                pos++
                val fracStart = pos
                while (pos < s.length && s[pos] in '0'..'9') pos++
                if (pos == fracStart) throw JsonSyntaxError("invalid fraction at $pos")
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                val expStart = pos
                while (pos < s.length && s[pos] in '0'..'9') pos++
                if (pos == expStart) throw JsonSyntaxError("invalid exponent at $pos")
            }
            val token = s.substring(start, pos)
            return if (isFloat) {
                token.toDoubleOrNull() ?: throw JsonSyntaxError("invalid float $token")
            } else {
                token.toLongOrNull() ?: token.toDoubleOrNull() ?: throw JsonSyntaxError("invalid int $token")
            }
        }
    }
}
