package io.manoe.agent.core.llm

/** Track paragraph boundaries incrementally, including CRLF split across SSE chunks. */
internal class ThoughtBuffer {
    private val text = StringBuilder()
    private var start = 0
    private var end = 0
    private var breaks = 0
    private var afterCr = false

    fun append(chunk: String) {
        for (ch in chunk) {
            when {
                ch == '\r' || (ch == '\n' && !afterCr) -> breaks++
                !ch.isWhitespace() -> {
                    if (breaks >= 2 || end == 0) start = text.length
                    breaks = 0
                    end = text.length + 1
                }
            }
            afterCr = ch == '\r'
            text.append(ch)
        }
    }

    fun isNotEmpty() = end > 0
    fun opening() = text.substring(start, minOf(end, start + 400))
    override fun toString() = text.toString()
}

internal object ThoughtSummarizer {
    private val BLANK_SPLIT = Regex("\\n\\s*\\n+")
    private val HEADING_OR_BOLD_START = Regex("(?m)^(?=#{1,6}\\s+|\\*\\*[^*\\n]{2,64}\\*\\*\\s*$)")
    private val LIST_PREFIX = Regex("^(?:[-*•·]+\\s+|\\d+[.)、]\\s+)")
    private val MD_NOISE = Regex("[#*`>]+")
    private val MULTI_SPACE = Regex("\\s+")

    fun extractOpeningSnippet(raw: String, maxChars: Int = 82): String {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) return ""
        val paragraphs = ArrayList<String>()
        for (block in normalized.split(BLANK_SPLIT)) {
            val trimmedBlock = block.trim()
            if (trimmedBlock.isEmpty()) continue
            val parts = trimmedBlock.split(HEADING_OR_BOLD_START)
            for (part in parts) {
                val clean = cleanLine(part)
                if (clean.isNotEmpty()) paragraphs.add(clean)
            }
        }
        val target = paragraphs.lastOrNull() ?: return ""
        if (target.length <= maxChars) return target

        // Prefer ending cleanly at the first sentence boundary if long enough
        for (i in 20 until minOf(target.length, maxChars)) {
            val ch = target[i]
            if (ch == '。' || ch == '！' || ch == '？') {
                return target.substring(0, i + 1)
            }
            if ((ch == '.' || ch == '!' || ch == '?') && (i + 1 == target.length || target[i + 1] == ' ')) {
                return target.substring(0, i + 1)
            }
        }
        return target.take(maxChars - 1).trimEnd() + "…"
    }

    private fun cleanLine(text: String): String {
        val lines = text.lines()
            .map { it.trim().replace(LIST_PREFIX, "").replace(MD_NOISE, "").trim() }
            .filter { it.isNotEmpty() }
        if (lines.isEmpty()) return ""
        return lines.joinToString(" ").replace(MULTI_SPACE, " ").trim()
    }
}
