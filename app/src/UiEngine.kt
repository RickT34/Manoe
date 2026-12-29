package io.manoe.agent

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.NodeList
import org.xml.sax.InputSource
import java.io.StringReader
import java.security.MessageDigest
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathFactory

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

    fun iter(): Sequence<UiNode> = sequence {
        yield(this@UiNode)
        for (c in children) yieldAll(c.iter())
    }

    fun iterNodes(): Sequence<UiNode> = iter().filter { it.tag == "node" }
}

internal class ParsedHierarchy(
    val xml: String,
    val root: UiNode,
    private val domLoader: () -> Document
) {
    val document: Document by lazy(domLoader)
}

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
    private val BOUNDS_NUM = Regex("-?\\d+")

    fun parseBounds(raw: String?): Box {
        if (raw.isNullOrEmpty()) return Box(0, 0, 0, 0)
        val nums = BOUNDS_NUM.findAll(raw).map { it.value.toIntOrNull() ?: 0 }.toList()
        return if (nums.size == 4) Box(nums[0], nums[1], nums[2], nums[3]) else Box(0, 0, 0, 0)
    }

    fun parseHierarchy(raw: String): ParsedHierarchy {
        if (raw.isEmpty() || raw.contains("<!DOCTYPE", ignoreCase = true) || raw.contains("<!ENTITY", ignoreCase = true)) {
            throw UiEngineError("invalid_hierarchy", "invalid hierarchy")
        }
        val fastRoot = runCatching { parseFastXml(raw) }.getOrNull()
        if (fastRoot != null) {
            return ParsedHierarchy(raw, fastRoot) { parseDom(raw) }
        }
        val doc = parseDom(raw)
        val rootEl = doc.documentElement ?: throw UiEngineError("invalid_hierarchy", "invalid hierarchy")
        return ParsedHierarchy(raw, buildNode(rootEl)) { doc }
    }

    private fun parseDom(raw: String): Document {
        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isExpandEntityReferences = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }
        val doc = try {
            dbf.newDocumentBuilder().parse(InputSource(StringReader(raw)))
        } catch (_: Exception) {
            throw UiEngineError("invalid_hierarchy", "invalid hierarchy")
        }
        val rootEl = doc.documentElement ?: throw UiEngineError("invalid_hierarchy", "invalid hierarchy")
        redactElement(rootEl, false)
        return doc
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
            // Start tag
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

    private fun redactElement(el: Element, inPassword: Boolean) {
        val isPwd = inPassword || el.getAttribute("password") == "true"
        if (isPwd) {
            for (k in REDACT_ATTRS) {
                if (el.hasAttribute(k)) el.removeAttribute(k)
            }
        }
        var child: Node? = el.firstChild
        while (child != null) {
            if (child is Element) {
                redactElement(child, isPwd)
            } else if (isPwd && child.nodeType == Node.TEXT_NODE) {
                child.textContent = ""
            }
            child = child.nextSibling
        }
    }

    private fun buildNode(el: Element): UiNode {
        val attrs = LinkedHashMap<String, String>()
        val named = el.attributes
        for (i in 0 until named.length) {
            val item = named.item(i)
            attrs[item.nodeName] = item.nodeValue.orEmpty()
        }
        val children = ArrayList<UiNode>()
        var child: Node? = el.firstChild
        while (child != null) {
            if (child is Element) children.add(buildNode(child))
            child = child.nextSibling
        }
        return UiNode(el.tagName, attrs, children, parseBounds(attrs["bounds"]))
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

    fun summary(pkg: String, activity: String, keyboard: Boolean?, root: UiNode, region: Box? = null,
                controls: List<ControlSignature>? = null): JObj {
        val visibleNodes = root.iter().filter(::visible).toList()
        val focused = visibleNodes.firstOrNull { it.attr("focused") == "true" }
        val interactiveLabeled = ArrayList<JObj>()
        val interactiveOnly = ArrayList<JObj>()
        val labeledOnly = ArrayList<JObj>()
        val numbered = controls?.associateBy { it.box }
        for (n in visibleNodes) {
            if (numbered?.containsKey(n.bounds) == true) continue
            if (region != null) {
                val cx = n.bounds.centerX
                val cy = n.bounds.centerY
                if (cx !in region.left until region.right || cy !in region.top until region.bottom) continue
            }
            val hasLabel = !n.attr("text").isNullOrEmpty() ||
                !n.attr("content-desc").isNullOrEmpty() ||
                !n.attr("hint").isNullOrEmpty() ||
                !n.attr("hintText").isNullOrEmpty()
            val hasFlag = FLAGS.any { n.attr(it) == "true" }
            if (!hasLabel && !hasFlag) continue
            val item = compact(n)
            when {
                hasFlag && hasLabel -> interactiveLabeled.add(item)
                hasFlag -> interactiveOnly.add(item)
                else -> labeledOnly.add(item)
            }
        }
        val total = controls.orEmpty().size + interactiveLabeled.size + interactiveOnly.size + labeledOnly.size
        val actionLimit = TARGET_LIMIT - minOf(15, labeledOnly.size)
        val targets = (controls.orEmpty().asSequence().map { it.item } + interactiveLabeled + interactiveOnly)
            .take(actionLimit).plus(labeledOnly).take(TARGET_LIMIT).toList()
        val hasDialog = visibleNodes.any { n ->
            n.attr("class").orEmpty().contains("dialog", ignoreCase = true) ||
                n.attr("resource-id").orEmpty().endsWith("/alertTitle")
        }
        return jObj(
            "package" to pkg,
            "activity" to activity,
            "keyboard" to keyboard,
            "dialog" to hasDialog,
            "focus" to focused?.let(::compact),
            "targets" to jArrFromList(targets),
            "truncated" to (total > TARGET_LIMIT)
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

    fun match(tree: ParsedHierarchy, selector: SelectorSpec? = null, xpath: String? = null): List<UiNode> {
        if ((selector == null) == (xpath == null)) {
            throw UiEngineError("invalid_selector", "choose one selector or XPath")
        }
        if (xpath != null) {
            val nodeList = try {
                val xp = XPathFactory.newInstance().newXPath()
                xp.evaluate(xpath, tree.document, XPathConstants.NODESET) as? NodeList
                    ?: throw UiEngineError("invalid_xpath", "XPath must return elements")
            } catch (e: UiEngineError) {
                throw e
            } catch (_: Exception) {
                throw UiEngineError("invalid_xpath", "invalid XPath")
            }
            val matched = ArrayList<UiNode>(nodeList.length)
            for (i in 0 until nodeList.length) {
                val item = nodeList.item(i)
                if (item !is Element) {
                    throw UiEngineError("invalid_xpath", "XPath must return elements")
                }
                val uiNode = buildNode(item)
                if (visible(uiNode)) matched.add(uiNode)
            }
            return matched
        }
        val spec = selector!!
        val nodes = tree.root.iter().filter { visible(it) && matchesSelector(it, spec) }.toList()
        val idx = spec.index ?: return nodes
        return if (idx in nodes.indices) listOf(nodes[idx]) else emptyList()
    }

    fun singleNode(tree: ParsedHierarchy, selector: SelectorSpec? = null, xpath: String? = null): UiNode {
        val found = match(tree, selector, xpath)
        if (found.size != 1) {
            if (selector != null) found.singleOrNull(::interactive)?.let { return it }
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
                "matched=${found.size} ${candidates.joinToString(" | ")}. Specify selector.index or indexed XPath"
            )
        }
        if (found[0].attr("enabled") == "false") {
            throw UiEngineError("target_disabled", "target disabled")
        }
        return found[0]
    }

    fun singleCenter(tree: ParsedHierarchy, selector: SelectorSpec? = null, xpath: String? = null): Pair<Int, Int> {
        val node = singleNode(tree, selector, xpath)
        return node.bounds.centerX to node.bounds.centerY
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
            for (child in node.iter()) {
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
        val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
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
        for (node in root.iter()) {
            if (!actionable(node, display)) continue
            val clipped = node.bounds.intersect(display)
            if (clipped.area <= 0 || clipped.area > maxArea) continue
            val item = compact(node).put("bounds", clipped.toJsonArray()).put("center", clipped.centerJson())
            if (!item.has("text") && !item.has("description") && !item.has("hint")) {
                val labels = node.iter().drop(1).filter { visible(it) && it.attr("password") != "true" }
                    .mapNotNull { it.attr("text")?.ifBlank { null } ?: it.attr("content-desc") }
                    .map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(4)
                    .joinToString(" | ").take(160)
                if (labels.isNotEmpty()) item.put("description", labels)
            }
            if (clipped !in items || item.has("text") || item.has("description")) items[clipped] = item
            grouped.getOrPut(clipped) { ArrayList() }.add(node)
        }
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
