package io.manoe.agent.access

import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as WindowParams
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import io.manoe.agent.Bridge
import io.manoe.agent.core.device.policy.ReviewChoice
import io.manoe.agent.core.device.policy.ReviewTarget
import io.manoe.agent.core.device.policy.WIN_SYSTEM
import io.manoe.agent.ui.kit.Palette
import io.manoe.agent.ui.kit.UiKit

internal val reviewTools = mapOf(
    "ui_tree" to "读取页面控件", "find" to "查找控件",
    "screenshot" to "截取屏幕", "click" to "点击屏幕",
    "swipe" to "滑动屏幕", "input_text" to "输入文字", "key" to "执行系统按键",
    "app" to "访问应用", "gesture" to "执行多指手势"
)

/** Local, touch-modal consent. No model-authored labels or input values. */
internal class WindowReview(private val service: Bridge, private val target: ReviewTarget,
                            private val tool: String, private val respond: (ReviewChoice) -> Unit) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val root = FrameLayout(service)

    fun dismiss() {
        if (root.parent != null) wm.removeViewImmediate(root)
    }

    fun show() {
        val kit = UiKit(service)
        root.setBackgroundColor(0x55000000)
        root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        root.filterTouchesWhenObscured = true
        val region = target.frame
        val outline = View(service).apply { background = kit.shape(0x12FFBB00, 6, Palette.AMBER, 3) }
        root.addView(outline, FrameLayout.LayoutParams(region.width, region.height).apply {
            gravity = Gravity.LEFT or Gravity.TOP
            leftMargin = region.left
            topMargin = region.top
        })
        val card = kit.card(strokeColor = Palette.BORDER_BRIGHT)
        val kind = if (target.type == WIN_SYSTEM) "系统类型窗口" else "应用窗口"
        card.addView(kit.text("Manoe  ·  平衡模式  /  窗口授权", 12f, Palette.AMBER, bold = true))
        card.addView(kit.text("允许 AI ${reviewTools.getValue(tool)}吗？", 19f, bold = true).apply {
            setPadding(0, kit.dp(6), 0, kit.dp(8))
        })
        val explanation = if (target.contentOnly) {
            card.addView(kit.text("当前应用  ${target.screen.pkg}", 13f))
            "页面文字可能涉及安全验证。确认是普通页面后再允许读取，命中的区域会遮盖，其余内容会发送给模型。会话授权只限本轮对当前窗口的读取。"
        } else {
            card.addView(kit.text("当前应用  ${target.screen.pkg}\n遮挡来源  ${target.owner}", 13f))
            card.addView(kit.text("$kind  #${target.blockerId}  ·  覆盖 ${target.coverage}%  ·  $tool",
                12f, Palette.AMBER))
            "允许后，模型可能读取屏幕内容，触摸可能落在黄框内的窗口上。会话授权包括本轮对该窗口的后续读取和操作。"
        }
        card.addView(kit.text(explanation + "拒绝后本轮不再询问。", 13f, Palette.TEXT_SECONDARY).apply {
            setPadding(0, kit.dp(6), 0, kit.dp(4))
        })
        fun option(label: String, choice: ReviewChoice, bg: Int, fg: Int) {
            card.addView(kit.button(label, bg, fg) { respond(choice) },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = kit.dp(6) })
        }
        option("仅允许一次", ReviewChoice.ONCE, Palette.EMERALD, Palette.EMERALD_INK)
        option("允许该会话", ReviewChoice.SESSION, Palette.SURFACE_ALT, Palette.TEXT_PRIMARY)
        option("拒绝", ReviewChoice.DENY, Palette.CRIMSON_BG, Palette.CRIMSON)
        val sheet = ScrollView(service).apply { addView(card) }
        var bottom = region.top + region.bottom <= target.screen.height
        fun placeCard() {
            sheet.layoutParams = FrameLayout.LayoutParams(
                minOf(kit.dp(440), target.screen.width - kit.dp(24)), -2,
                Gravity.CENTER_HORIZONTAL or if (bottom) Gravity.BOTTOM else Gravity.TOP
            ).apply { setMargins(0, kit.dp(42), 0, kit.dp(48)) }
        }
        placeCard()
        root.addView(sheet)
        root.setOnClickListener { bottom = !bottom; placeCard() }
        wm.addView(root, WindowParams(-1, -1, WindowParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowParams.FLAG_SECURE or WindowParams.FLAG_NOT_FOCUSABLE or WindowParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply {
            title = "ManoeWindowReview"
            setFitInsetsTypes(0)
        })
    }
}
