package io.manoe.agent.access

import android.graphics.*
import android.os.*
import android.view.accessibility.AccessibilityNodeInfo as Node
import io.manoe.agent.Bridge
import io.manoe.agent.core.device.DeviceInfoSnapshot
import io.manoe.agent.core.device.policy.Rejected
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.device.policy.acceptsNodePackage
import io.manoe.agent.core.device.policy.acceptsNodeWindow
import io.manoe.agent.core.device.policy.explicitSensitiveDialog
import io.manoe.agent.core.device.policy.isSystemUiPackage
import io.manoe.agent.core.device.policy.protectedPackage
import io.manoe.agent.core.device.policy.requireSafe
import io.manoe.agent.core.device.policy.safeDiagnosticPackage
import io.manoe.agent.core.device.policy.sensitive
import io.manoe.agent.core.device.policy.shouldMaskNodeBounds
import io.manoe.agent.core.device.vision.ParsedHierarchy
import io.manoe.agent.core.device.vision.UiNode

internal fun Bridge.sanitizeAttr(value: CharSequence?): String {
    if (value.isNullOrEmpty()) return ""
    val capped = if (value.length > 4096) value.substring(0, 4096) else value.toString()
    var needsFilter = false
    for (i in capped.indices) {
        val c = capped[i]
        if (c < ' ' && c != '\t' && c != '\n' && c != '\r') {
            needsFilter = true
            break
        }
    }
    return if (needsFilter) capped.filter { it >= ' ' || it in "\t\n\r" } else capped
}

internal fun Bridge.inspect(s: Surface): Inspection {
    val policy = agent.policy
    val masks = ArrayList<Rect>()
    var count = 0
    var truncated = false
    val maxNodes = 5000
    val maxDepth = 80
    val inSystemUi = isSystemUiPackage(s.screen.pkg)

    fun walk(n: Node, index: Int, depth: Int, inPassword: Boolean): UiNode? {
        if (count >= maxNodes || depth > maxDepth) {
            truncated = true
            return null
        }
        count++
        if (!acceptsNodeWindow(n.windowId, s.root.windowId)) return null
        val nodePkg = n.packageName?.toString()
        if (!acceptsNodePackage(nodePkg, s.screen.pkg, policy)) {
            if (nodePkg != null && protectedPackage(nodePkg, policy)) {
                throw Rejected("protected_package", "package=${safeDiagnosticPackage(nodePkg)}")
            }
            return null
        }
        val supportsInput = n.supportsTextInput()
        val explicitPassword = n.isPassword || n.hasPasswordInputType()
        val nodeSensitive = n.isSensitiveInput(policy, supportsInput)
        val isPwd = inPassword || nodeSensitive
        val rawText = sanitizeAttr(n.text)
        val rawDesc = sanitizeAttr(n.contentDescription)
        val rawHint = sanitizeAttr(n.hintText)
        val redactSensitive = when (policy) {
            SecurityPolicy.BALANCED -> {
                if (isPwd) {
                    true
                } else if (inSystemUi && (sensitive(rawText) || sensitive(rawDesc) || sensitive(rawHint))) {
                    true
                } else if (explicitSensitiveDialog(rawText) || explicitSensitiveDialog(rawDesc) ||
                    explicitSensitiveDialog(rawHint)) {
                    requireSafe(s.contentTarget != null && s.contentTarget == toolPermit.get(),
                        "sensitive_title", "node_content")
                    val mask = n.rect()
                    requireSafe(!mask.isEmpty && mask.intersect(s.bounds), "sensitive_title", "node_content")
                    masks.add(mask)
                    return null
                } else false
            }
            SecurityPolicy.FULL_ACCESS -> isPwd
        }
        val r = n.rect()
        if (isPwd && shouldMaskNodeBounds(r.frame(), s.screen.width, s.screen.height, explicitPassword)) {
            masks.add(r)
        }
        val childInPassword = inPassword || (nodeSensitive && (explicitPassword || supportsInput))
        val childCount = n.childCount
        val children = if (childCount > 0) ArrayList<UiNode>(minOf(childCount, 32)) else null
        for (i in 0 until childCount) {
            if (count >= maxNodes) {
                truncated = true
                break
            }
            val child = n.getChild(i) ?: continue
            val builtChild = walk(child, i, depth + 1, childInPassword)
            if (children != null && builtChild != null) children.add(builtChild)
        }
        val text = if (isPwd || redactSensitive) "" else rawText
        val desc = if (isPwd || redactSensitive) "" else rawDesc
        val hint = if (isPwd || redactSensitive) "" else rawHint
        val attrs = LinkedHashMap<String, String>(16)
        attrs["index"] = index.toString()
        if (text.isNotEmpty()) attrs["text"] = text
        if (hint.isNotEmpty()) attrs["hint"] = hint
        n.viewIdResourceName?.takeIf { it.isNotEmpty() }?.let { attrs["resource-id"] = sanitizeAttr(it) }
        n.className?.takeIf { it.isNotEmpty() }?.let { attrs["class"] = sanitizeAttr(it) }
        attrs["package"] = s.screen.pkg
        if (desc.isNotEmpty()) attrs["content-desc"] = desc
        if (n.isCheckable) attrs["checkable"] = "true"
        if (n.isChecked) attrs["checked"] = "true"
        if (n.isClickable) attrs["clickable"] = "true"
        if (!isPwd && supportsInput) attrs["editable"] = "true"
        if (!n.isEnabled) attrs["enabled"] = "false"
        if (n.isFocusable) attrs["focusable"] = "true"
        if (n.isFocused) attrs["focused"] = "true"
        if (n.isScrollable) attrs["scrollable"] = "true"
        if (n.isLongClickable) attrs["long-clickable"] = "true"
        if (isPwd) attrs["password"] = "true"
        if (n.isSelected) attrs["selected"] = "true"
        if (!n.isVisibleToUser) attrs["visible-to-user"] = "false"
        return UiNode("node", attrs, children ?: emptyList(), r.box())
    }

    val rootNode = try {
        walk(s.root, 0, 0, false)
    } catch (e: Rejected) {
        throw e
    } catch (_: RuntimeException) {
        throw Rejected("not_ready", "node_recycled")
    }
    val wrapper = UiNode(
        "hierarchy", mapOf("rotation" to s.screen.rotation.toString()),
        listOfNotNull(rootNode), s.bounds.box()
    )
    val hierarchy = ParsedHierarchy(wrapper, truncated)
    return Inspection(hierarchy, masks)
}


internal fun Bridge.findFocusedEditor(root: Node): Node? {
    val direct = root.findFocus(Node.FOCUS_INPUT) ?: findFocus(Node.FOCUS_INPUT)
    if (direct != null && direct.windowId == root.windowId && direct.supportsTextInput()) {
        return direct
    }
    val candidates = mutableListOf<Node>()
    var seen = 0
    fun walk(n: Node, depth: Int) {
        if (++seen > 1500 || depth > 50 || candidates.size > 2) return
        if (n.isFocused && n.isVisibleToUser && n.isEnabled && n.supportsTextInput()) {
            candidates.add(n)
            return
        }
        for (i in 0 until n.childCount) {
            val child = n.getChild(i) ?: continue
            walk(child, depth + 1)
        }
    }
    try {
        walk(root, 0)
    } catch (_: RuntimeException) {
        return null
    }
    return candidates.singleOrNull()
}


internal fun Bridge.readTree(deadline: Long, live: () -> Unit): Pair<ParsedHierarchy, DeviceInfoSnapshot> =
    withSurface("tree", deadline, live) { current, dispatch ->
        val tree = inspect(current).tree
        dispatch()
        tree to surfaceInfo(current)
    }
