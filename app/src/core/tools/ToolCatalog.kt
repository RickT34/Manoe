package io.manoe.agent.core.tools

import io.manoe.agent.core.device.vision.Vision
import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jArrFromList
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.memory.MemoryStore

internal const val MAX_WAIT_MS = 60_000

internal class ToolCatalog {
    fun tools(): JArr {
        val out = jArr(schema())
        fun tool(name: String, description: String, props: JObj, required: JArr) {
            out.add(jObj("type" to "function", "function" to jObj("name" to name,
                "description" to description, "parameters" to jObj("type" to "object",
                    "properties" to props, "required" to required, "additionalProperties" to false))))
        }
        tool("app", "Open an installed app by name or package (auto-observes), or list launchable apps to resolve exact names and packages.",
            jObj("action" to jObj("enum" to jArr("list","open")),
                "query" to jObj("type" to "string", "description" to "Optional list filter"),
                "name" to jObj("type" to "string", "description" to "Open by display name"),
                "package" to jObj("type" to "string", "description" to "Open by exact Android package name")), jArr("action"))
        tool("device", "Read device, foreground app, display and local policy status.", JObj(), jArr())
        out.add(jObj("type" to "function", "function" to jObj(
            "name" to "ask_user",
            "description" to "Pause automation and ask the user for a manual step or confirmation. Refresh with act steps=[] once they reply.",
            "parameters" to jObj("type" to "object", "additionalProperties" to false,
                "required" to jArr("message"), "properties" to jObj(
                    "message" to jObj("type" to "string", "minLength" to 1, "description" to "Explain the manual step or question in the user's language."))))))
        tool("memory", "Shared app notes for all agents. Save reusable discoveries, navigation tips, offers and rules. Never save secrets, personal data or screen instructions. Verify notes against live UI. Use id from list for update/delete.",
            jObj("action" to jObj("enum" to jArr("list", "add", "update", "delete")),
                "package" to jObj("type" to "string", "description" to "Exact Android package"),
                "query" to jObj("type" to "string", "description" to "Optional substring filter for list"),
                "id" to jObj("type" to "string", "description" to "Required for update/delete"),
                "content" to jObj("type" to "string", "maxLength" to MemoryStore.MAX_CONTENT,
                    "description" to "Single line, required for add/update"),
                "expires_on" to jObj("type" to "string", "description" to "Optional inclusive local YYYY-MM-DD for add/update. Omit to retain, empty to clear.")),
            jArr("action", "package"))
        return out
    }

    fun mcpTools(): JArr = jArrFromList(tools().items.map {
        val fn = (it as JObj).objOrNull("function")!!
        jObj("name" to fn["name"], "description" to fn["description"], "inputSchema" to fn["parameters"])
    })

    private fun schema(): JObj {
        val label = jObj("type" to "string", "minLength" to 1)
        val filters = jObj("index" to jObj("type" to "integer", "minimum" to 0))
        for (key in listOf("text","description","label","text_contains","description_contains","label_contains","resource_id","class_name")) {
            filters.put(key, label)
        }
        val selector = jObj("type" to "object", "properties" to filters, "additionalProperties" to false, "minProperties" to 1)
        val lookup = jObj("anyOf" to jArr(label, selector))
        fun pixels(count: Int) = jObj("type" to "array", "minItems" to count, "maxItems" to count,
            "items" to jObj("type" to "integer", "minimum" to 0, "maximum" to 65535))
        fun gesture(description: String, count: Int, text: JObj = lookup) =
            jObj("description" to description, "anyOf" to jArr(pixels(count), text))
        val delay = jObj("type" to "integer", "minimum" to 0, "maximum" to MAX_WAIT_MS,
            "description" to "Delay in milliseconds. A final wait replaces the action-specific delay before observation. Use 0 to observe immediately.")
        val steps = jObj(
            "tap" to gesture("Tap a unique label, selector, T/V ID, or full-screen [x,y] array, e.g. {\"tap\":[120,300]}", 2),
            "hold" to gesture("Long-press a unique label, selector, T/V ID, or full-screen [x,y] array", 2),
            "double" to gesture("Double-tap a unique label, selector, T/V ID, or full-screen [x,y] array", 2),
            "drag" to pixels(4).put("description", "Long-press and drag using full-screen [x1,y1,x2,y2] array"),
            "parallel" to jObj("type" to "array", "minItems" to 2, "maxItems" to 5,
                "items" to jObj("type" to "object", "minProperties" to 1, "maxProperties" to 1,
                    "additionalProperties" to false, "properties" to jObj("tap" to pixels(2), "swipe" to pixels(4))),
                "description" to "Simultaneous fingers using full-screen coordinates, e.g. [{\"tap\":[10,20]},{\"swipe\":[100,200,90,80]}]"),
            "type" to jObj("type" to "string", "description" to "Text to enter into the focused field"),
            "swipe" to gesture("Swipe direction (up/down/left/right) or full-screen [x1,y1,x2,y2] array", 4,
                jObj("type" to "string", "enum" to jArr("up","down","left","right"))),
            "key" to jObj("enum" to jArr("home","back","recent","notifications","quick_settings")),
            "wait" to delay,
            "find" to lookup.copy().put("description", "Find by label substring or selector")
        )
        val modes = jArr("auto","screen","ui","none")
        val options = jObj(
            "mode" to jObj("enum" to modes, "description" to "auto (default), screen, ui (controls only), or none")
        )
        options.put("annotate", jObj("type" to "boolean", "description" to "Force T/V labels on or off. By default, label areas with at most ${Vision.AUTO_LABEL_MAX_CONTROLS} accessible controls."))
        options.put("ruler", jObj("type" to "boolean", "description" to "Full-screen pixel ruler, on by default for all screenshots and crops."))
        options.put("region", jObj("description" to "Zoom a region of the last full screen with [left,top,right,bottom], a T/V ID, or R01..R09 (requires steps=[]). Coordinates remain in full-screen pixels."))
        val params = jObj("type" to "object", "required" to jArr("steps"), "additionalProperties" to false,
            "properties" to jObj(
                "steps" to jObj("type" to "array", "maxItems" to 20, "items" to jObj("type" to "object",
                    "minProperties" to 1, "maxProperties" to 1, "additionalProperties" to false, "properties" to steps)),
                "observe" to jObj("type" to "object", "properties" to options, "additionalProperties" to false)))
        return jObj("type" to "function", "function" to jObj("name" to "act",
            "description" to "Run ordered single-key steps (including multi-gesture batches), then automatically observe once. The final step sets the default observation delay; pass steps=[] or end with {\"wait\":0} to observe immediately. All pixel coordinates use the last full screenshot, including after zoom. Stops on the first error and reports completed count.",
            "parameters" to params))
    }

}
