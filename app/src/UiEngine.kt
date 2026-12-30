package io.manoe.agent

import java.security.MessageDigest

internal class UiEngineError(val code: String, message: String = code) : Exception(message)

internal data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = maxOf(0, right - left)
    val height: Int get() = maxOf(0, bottom - top)
    val area: Long get() = width.toLong() * height.toLong()
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    fun intersect(other: Box): Box = Box(
        maxOf(left, other.left),
        maxOf(top, other.top),
        minOf(right, other.right),
        minOf(bottom, other.bottom)
    )

    fun toJsonArray(): JArr = jArr(left, top, right, bottom)
    fun centerJson(): JArr = jArr(centerX, centerY)
}

internal data class UiNode(
    val tag: String,
    val attrs: Map<String, String>,
    val children: List<UiNode>,
    val bounds: Box
) {
    fun attr(name: String): String? = attrs[name]

    fun forEachNode(visit: (UiNode) -> Unit) {
        visit(this)
        for (i in children.indices) children[i].forEachNode(visit)
    }

    fun iter(): List<UiNode> {
        val out = ArrayList<UiNode>(64)
        forEachNode { out.add(it) }
        return out
    }

    fun iterNodes(): List<UiNode> {
        val out = ArrayList<UiNode>(64)
        forEachNode { if (it.tag == "node") out.add(it) }
        return out
    }
}

internal class ParsedHierarchy(val root: UiNode, val truncated: Boolean = false)

internal data class SelectorSpec(
    val text: String? = null,
    val textContains: String? = null,
    val description: String? = null,
    val descriptionContains: String? = null,
    val label: String? = null,
    val labelContains: String? = null,
    val resourceId: String? = null,
    val className: String? = null,
    val index: Int? = null
) {
    companion object {
        private val allowedKeys = setOf(
            "text", "text_contains", "description", "description_contains",
            "label", "label_contains", "resource_id", "class_name", "index"
        )

        fun fromJson(obj: JObj): SelectorSpec {
            val unknown = obj.keys() - allowedKeys
            if (unknown.isNotEmpty()) {
                throw IllegalArgumentException("unknown selector field(s): ${unknown.joinToString(",")}")
            }
            fun strField(key: String): String? {
                val v = obj.strOrNull(key) ?: return null
                if (v.isEmpty() || v.length > 512) {
                    throw IllegalArgumentException("selector.$key must be 1..512 chars")
                }
                return v
            }
            val index = obj.intOrNull("index")
            if (index != null && index !in 0..65535) {
                throw IllegalArgumentException("selector.index must be 0..65535")
            }
            val spec = SelectorSpec(
                text = strField("text"),
                textContains = strField("text_contains"),
                description = strField("description"),
                descriptionContains = strField("description_contains"),
                label = strField("label"),
                labelContains = strField("label_contains"),
                resourceId = strField("resource_id"),
                className = strField("class_name"),
                index = index
            )
            if (spec.text == null && spec.textContains == null &&
                spec.description == null && spec.descriptionContains == null &&
                spec.label == null && spec.labelContains == null &&
                spec.resourceId == null && spec.className == null
            ) {
                throw IllegalArgumentException("selector needs a filter")
            }
            return spec
        }
    }
}

internal object UiEngine {
    private val FIELDS = listOf(
        "text" to "text",
        "description" to "content-desc",
        "resource_id" to "resource-id",
        "class_name" to "class"
    )
    private val FLAGS = listOf(
        "clickable", "long-clickable", "checkable", "checked",
        "selected", "scrollable", "editable", "focused", "password"
    )
    private val REDACT_ATTRS = listOf("text", "content-desc", "hint", "hintText", "description", "value")
    private val sha256 = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }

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

    fun visible(node: UiNode): Boolean {
        val b = node.bounds
        return node.attr("visible-to-user") != "false" && b.right > maxOf(b.left, 0) && b.bottom > maxOf(b.top, 0)
    }

    fun compact(node: UiNode): JObj {
        val item = JObj()
        for ((outKey, xmlAttr) in FIELDS) {
            val v = node.attr(xmlAttr)
            if (!v.isNullOrEmpty()) item.put(outKey, v.take(160))
        }
        val hint = node.attr("hint")?.takeIf { it.isNotEmpty() } ?: node.attr("hintText")?.takeIf { it.isNotEmpty() }
        if (hint != null) item.put("hint", hint.take(160))
        item.put("bounds", node.bounds.toJsonArray())
        item.put("center", node.bounds.centerJson())
        val flags = ArrayList<String>()
        for (f in FLAGS) {
            if (node.attr(f) == "true") flags.add(f)
        }
        if (node.attr("enabled") == "false") flags.add("disabled")
        if (flags.isNotEmpty()) item.put("flags", jArrFromList(flags))
        return item
    }

    private fun interactive(node: UiNode): Boolean =
        node.attr("enabled") != "false" && node.attr("password") != "true" &&
            (node.attr("clickable") == "true" || node.attr("checkable") == "true" ||
                node.attr("long-clickable") == "true" || node.attr("editable") == "true")

    private fun actionable(node: UiNode, region: Box): Boolean {
        val b = node.bounds
        return visible(node) && interactive(node) &&
            b.centerX in region.left until region.right && b.centerY in region.top until region.bottom
    }

    const val TARGET_LIMIT = 80

    fun summary(
        pkg: String,
        activity: String,
        keyboard: Boolean?,
        root: UiNode,
        region: Box? = null,
        controls: List<ControlSignature>? = null,
        treeTruncated: Boolean = false
    ): JObj {
        var focused: UiNode? = null
        var hasDialog = false
        val interactiveLabeled = ArrayList<JObj>()
        val interactiveOnly = ArrayList<JObj>()
        val labeledOnly = ArrayList<JObj>()
        val numbered = controls?.associateBy { it.box }
        root.forEachNode { n ->
            if (!visible(n)) return@forEachNode
            if (focused == null && n.attr("focused") == "true") focused = n
            if (!hasDialog && (n.attr("class").orEmpty().contains("dialog", ignoreCase = true) ||
                    n.attr("resource-id").orEmpty().endsWith("/alertTitle"))) {
                hasDialog = true
            }
            if (numbered?.containsKey(n.bounds) == true) return@forEachNode
            if (region != null) {
                val cx = n.bounds.centerX
                val cy = n.bounds.centerY
                if (cx !in region.left until region.right || cy !in region.top until region.bottom) return@forEachNode
            }
            val hasLabel = !n.attr("text").isNullOrEmpty() ||
                !n.attr("content-desc").isNullOrEmpty() ||
                !n.attr("hint").isNullOrEmpty() ||
                !n.attr("hintText").isNullOrEmpty()
            val hasFlag = FLAGS.any { n.attr(it) == "true" }
            if (!hasLabel && !hasFlag) return@forEachNode
            val item = compact(n)
            when {
                hasFlag && hasLabel -> interactiveLabeled.add(item)
                hasFlag -> interactiveOnly.add(item)
                else -> labeledOnly.add(item)
            }
        }
        val total = controls.orEmpty().size + interactiveLabeled.size + interactiveOnly.size + labeledOnly.size
        val actionLimit = TARGET_LIMIT - minOf(15, labeledOnly.size)
        val targets = ArrayList<JObj>(minOf(TARGET_LIMIT, total))
        fun addUpTo(source: List<JObj>, cap: Int) {
            for (i in source.indices) {
                if (targets.size >= cap) break
                targets.add(source[i])
            }
        }
        if (controls != null) {
            for (i in controls.indices) {
                if (targets.size >= actionLimit) break
                targets.add(controls[i].item)
            }
        }
        addUpTo(interactiveLabeled, actionLimit)
        addUpTo(interactiveOnly, actionLimit)
        addUpTo(labeledOnly, TARGET_LIMIT)
        return jObj(
            "package" to pkg,
            "activity" to activity,
            "keyboard" to keyboard,
            "dialog" to hasDialog,
            "focus" to focused?.let(::compact),
            "targets" to jArrFromList(targets),
            "truncated" to (treeTruncated || total > TARGET_LIMIT)
        )
    }

    private fun matchesSelector(n: UiNode, s: SelectorSpec): Boolean {
        val text = n.attr("text").orEmpty()
        val desc = n.attr("content-desc").orEmpty()
        val hint = n.attr("hint")?.takeIf { it.isNotEmpty() } ?: n.attr("hintText").orEmpty()
        if (s.text != null && n.attr("text") != s.text) return false
        if (s.description != null && n.attr("content-desc") != s.description) return false
        if (s.resourceId != null && n.attr("resource-id") != s.resourceId) return false
        if (s.className != null && n.attr("class") != s.className) return false
        if (s.textContains != null && !text.contains(s.textContains)) return false
        if (s.descriptionContains != null && !desc.contains(s.descriptionContains)) return false
        if (s.label != null && s.label != text && s.label != desc && s.label != hint) return false
        if (s.labelContains != null &&
            !text.contains(s.labelContains) &&
            !desc.contains(s.labelContains) &&
            !hint.contains(s.labelContains)
        ) return false
        return true
    }

    fun match(tree: ParsedHierarchy, selector: SelectorSpec): List<UiNode> {
        val nodes = ArrayList<UiNode>()
        tree.root.forEachNode { if (visible(it) && matchesSelector(it, selector)) nodes.add(it) }
        val idx = selector.index ?: return nodes
        return if (idx in nodes.indices) listOf(nodes[idx]) else emptyList()
    }

    fun singleNode(tree: ParsedHierarchy, selector: SelectorSpec): UiNode {
        val found = match(tree, selector)
        if (found.size != 1) {
            found.singleOrNull(::interactive)?.let { return it }
            val candidates = found.take(4).mapIndexed { index, node ->
                val label = if (node.attr("password") == "true") "[redacted]" else
                    listOf("text", "content-desc", "hint", "hintText").firstNotNullOfOrNull {
                        node.attr(it)?.takeIf(String::isNotBlank)
                    }.orEmpty().take(40)
                val cls = node.attr("class").orEmpty().take(80)
                "index=$index class_name=$cls label=${JsonCodec.stringify(label)} @${node.bounds.centerJson()}"
            }
            throw UiEngineError(
                "ambiguous_or_missing_target",
                "matched=${found.size} ${candidates.joinToString(" | ")}. Specify selector.index"
            )
        }
        if (found[0].attr("enabled") == "false") {
            throw UiEngineError("target_disabled", "target disabled")
        }
        return found[0]
    }

    class ControlSignature(val box: Box, nodes: List<UiNode>, val item: JObj) {
        val signatures by lazy(LazyThreadSafetyMode.NONE) { nodes.map(::subtreeDigest) }
        val id get() = item.str("target_id")
    }

    private val SIG_KEYS = listOf(
        "package", "class", "resource-id", "text", "content-desc",
        "clickable", "checkable", "long-clickable", "checked", "selected", "editable", "enabled", "password", "hint"
    )

    private val counter = Regex("^[\\d:.,%/\\-\\s]+$")

    private fun subtreeDigest(node: UiNode): String {
        val text = buildString {
            node.forEachNode { child ->
                append(child.children.size).append('\u001f')
                for (key in SIG_KEYS) {
                    val value = child.attr(key).orEmpty()
                    // Numeric button labels are identities. Ignore counters on passive children and clocks.
                    val dynamic = (key == "text" || key == "content-desc") &&
                        (child !== node && !interactive(child) || ':' in value || '%' in value) &&
                        counter.matches(value)
                    append(if (dynamic) "<counter>" else value).append('\u001f')
                }
                append('\u001e')
            }
        }
        val digest = sha256.get()!!.apply { reset() }
        val bytes = digest.digest(text.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        return buildString(64) {
            for (b in bytes) {
                append(hex[(b.toInt() and 255) ushr 4])
                append(hex[b.toInt() and 15])
            }
        }
    }

    fun controls(root: UiNode, width: Int, height: Int): List<ControlSignature> {
        val display = Box(0, 0, width, height)
        val maxArea = width.toLong() * height.toLong() * 65L / 100L
        val grouped = LinkedHashMap<Box, MutableList<UiNode>>()
        val items = HashMap<Box, JObj>()

        // Single bottom-up pass computes descendant labels in O(N) instead of O(N^2).
        fun walk(node: UiNode): List<String> {
            val childLabels = ArrayList<String>(4)
            for (i in node.children.indices) {
                val sub = walk(node.children[i])
                if (childLabels.size < 4) {
                    for (j in sub.indices) {
                        val s = sub[j]
                        if (s !in childLabels) {
                            childLabels.add(s)
                            if (childLabels.size == 4) break
                        }
                    }
                }
            }
            if (actionable(node, display)) {
                val clipped = node.bounds.intersect(display)
                if (clipped.area in 1..maxArea) {
                    val item = compact(node).put("bounds", clipped.toJsonArray()).put("center", clipped.centerJson())
                    if (!item.has("text") && !item.has("description") && !item.has("hint") && childLabels.isNotEmpty()) {
                        item.put("description", childLabels.joinToString(" | ").take(160))
                    }
                    if (clipped !in items || item.has("text") || item.has("description")) items[clipped] = item
                    grouped.getOrPut(clipped) { ArrayList() }.add(node)
                }
            }
            if (!visible(node) || node.attr("password") == "true") return childLabels
            val own = (node.attr("text")?.ifBlank { null } ?: node.attr("content-desc"))?.trim()
            if (own.isNullOrEmpty()) return childLabels
            val merged = ArrayList<String>(4)
            merged.add(own)
            for (j in childLabels.indices) {
                if (merged.size == 4) break
                val s = childLabels[j]
                if (s != own) merged.add(s)
            }
            return merged
        }

        walk(root)
        return grouped.entries
            .sortedWith(compareBy<Map.Entry<Box, MutableList<UiNode>>> { it.key.top }
                .thenBy { it.key.left }.thenBy { it.key.area }
                .thenBy { it.key.right }.thenBy { it.key.bottom })
            .take(1024)
            .mapIndexed { i, entry ->
                val id = "T" + (i + 1).toString().padStart(2, '0')
                ControlSignature(entry.key, entry.value.toList(), items.getValue(entry.key).put("target_id", id))
            }
    }
}
