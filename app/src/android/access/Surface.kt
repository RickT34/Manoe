package io.manoe.agent.access

import android.graphics.*
import android.os.*
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.inputmethod.EditorInfo
import io.manoe.agent.core.device.policy.Frame
import io.manoe.agent.core.device.policy.ReviewTarget
import io.manoe.agent.core.device.policy.SecurityPolicy
import io.manoe.agent.core.device.policy.TargetScreen
import io.manoe.agent.core.device.policy.WindowKey
import io.manoe.agent.core.device.policy.isSensitiveInputNode
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.device.vision.ParsedHierarchy

internal fun Rect.frame() = Frame(left, top, right, bottom)
internal fun Frame.rect() = Rect(left, top, right, bottom)
internal fun Rect.box() = Box(left, top, right, bottom)
internal class Surface(val root: Node, val screen: TargetScreen, val bounds: Rect, val ime: Rect?,
                  window: Rect, generation: Long, val contentTarget: ReviewTarget?) {
val key = WindowKey(screen, root.windowId, generation, bounds.frame(), ime?.frame(), window.frame())
}
internal class Inspection(val tree: ParsedHierarchy, val masks: List<Rect>)
internal fun Node.rect() = Rect().also(::getBoundsInScreen)
internal fun Node.hasPasswordInputType(): Boolean {
val type = inputType and (EditorInfo.TYPE_MASK_CLASS or EditorInfo.TYPE_MASK_VARIATION)
return type == 0x81 || type == 0x91 || type == 0xe1 || type == 0x12
}
internal fun Node.supportsTextInput(): Boolean =
isEditable || actionList.any { it.id == Node.ACTION_SET_TEXT }
internal fun Node.isSensitiveInput(policy: SecurityPolicy, supportsInput: Boolean): Boolean = isSensitiveInputNode(
isPassword = isPassword,
passwordInputType = hasPasswordInputType(),
accessibilityDataSensitive = Build.VERSION.SDK_INT >= 34 && isAccessibilityDataSensitive,
supportsTextInput = supportsInput,
hasChildren = childCount > 0,
resourceId = viewIdResourceName.orEmpty(),
className = className?.toString().orEmpty(),
hintText = hintText?.toString().orEmpty(),
policy = policy
)
