package com.zaswix.agent.voice

import android.content.Context
import android.os.Build
import com.zaswix.agent.Settings
import com.zaswix.agent.accessibility.JarvisAccessibilityService
import org.json.JSONArray
import org.json.JSONObject

/**
 * Exposes Zaswix's Android Accessibility actions & screen vision directly to Gemini Live Call
 * via native `BidiGenerateContent` function calling (no local MCP server required).
 */
class LiveToolsDispatcher(
    private val context: Context,
    private val onPushImage: (ByteArray) -> Unit = {},
    private val onStep: (String) -> Unit = {},
    private val canAct: () -> Boolean = { LiveCallManager.isActive },
) {
    private val settings by lazy { Settings(context.applicationContext) }

    fun execute(name: String, args: JSONObject): String {
        val a11y = JarvisAccessibilityService.instance
            ?: return "Zaswix phone control (Accessibility) is turned OFF. Ask the user to enable Zaswix phone control in Settings."
        return runCatching {
            when (name) {
                "look_at_screen" -> {
                    onStep("Looking at screen…")
                    val snap = a11y.readScreen(MAX_LIVE_ELEMENTS)
                    val shotNote = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && settings.allowScreenshots) {
                        runCatching {
                            val (jpeg, _) = a11y.screenshot(maxWidth = 640)
                            onPushImage(jpeg)
                            "Screenshot attached."
                        }.getOrElse { "Screenshot unavailable (${it.message})." }
                    } else {
                        "UI list only (screenshot unavailable on this device/setting)."
                    }
                    "$shotNote\n${snap.text.take(MAX_TREE_CHARS)}"
                }
                "open_app" -> {
                    val appName = args.optString("name").trim()
                    if (appName.isEmpty()) return "Missing app name."
                    onStep("Opening $appName…")
                    a11y.openApp(appName)
                }
                "tap_element" -> {
                    val id = args.optInt("element_id", -1)
                    if (id <= 0) return "Pass a valid element_id from look_at_screen."
                    val confirmed = !settings.confirmSensitive
                    onStep("Tapping [$id]…")
                    a11y.tap(id, canAct = canAct, confirmed = confirmed)
                }
                "tap_text" -> {
                    val text = args.optString("text").trim()
                    if (text.isEmpty()) return "Missing button text."
                    onStep("Tapping \"$text\"…")
                    val snap = a11y.readScreen(MAX_LIVE_ELEMENTS)
                    val q = text.lowercase()
                    val match = snap.elements.entries.firstOrNull { (_, n) ->
                        (n.text ?: n.contentDescription)?.toString()?.trim()?.equals(text, ignoreCase = true) == true
                    } ?: snap.elements.entries.firstOrNull { (_, n) ->
                        val label = (n.text ?: n.contentDescription)?.toString()?.lowercase().orEmpty()
                        label.isNotEmpty() && label.contains(q)
                    } ?: return "Could not find \"$text\" on screen. Call look_at_screen first."
                    a11y.tap(match.key, canAct = canAct, confirmed = true)
                }
                "tap_point" -> {
                    val xNorm = args.optDouble("x", -1.0)
                    val yNorm = args.optDouble("y", -1.0)
                    if (xNorm < 0 || yNorm < 0) return "Pass x and y between 0 and 1000."
                    val metrics = context.resources.displayMetrics
                    val (px, py) = normToPixels(xNorm, yNorm, metrics.widthPixels, metrics.heightPixels)
                    onStep("Tapping screen…")
                    a11y.tapPoint(px, py)
                }
                "type_text" -> {
                    val text = args.optString("text")
                    val id = args.optInt("element_id", -1).takeIf { it > 0 }
                    val submit = args.optBoolean("submit", false)
                    onStep("Typing…")
                    a11y.typeText(id, text, submit = submit, confirmed = !settings.confirmSensitive)
                }
                "scroll" -> {
                    val dir = args.optString("direction", "down").lowercase()
                    onStep("Scrolling $dir…")
                    a11y.scroll(null, dir)
                }
                "press_key" -> {
                    val key = args.optString("key").lowercase()
                    onStep("Pressing $key…")
                    a11y.pressKey(key)
                }
                else -> "Unknown tool '$name'."
            }
        }.getOrElse { "Action failed: ${it.message ?: it.javaClass.simpleName}" }
    }

    companion object {
        private const val MAX_LIVE_ELEMENTS = 120
        private const val MAX_TREE_CHARS = 4000

        /** Converts Gemini's 0..1000 normalized screen coordinates into pixel coordinates. */
        internal fun normToPixels(xNorm: Double, yNorm: Double, widthPx: Int, heightPx: Int): Pair<Float, Float> {
            val x = (xNorm.coerceIn(0.0, 1000.0) / 1000.0 * widthPx).toFloat()
            val y = (yNorm.coerceIn(0.0, 1000.0) / 1000.0 * heightPx).toFloat()
            return x to y
        }

        /** Quick check whether a spoken transcript is asking about the screen or asking to tap something. */
        internal fun isScreenQuery(text: String): Boolean {
            val low = text.lowercase()
            return SCREEN_HINTS.any { low.contains(it) }
        }

        private val SCREEN_HINTS = listOf(
            "screen", "स्क्रीन", "dekho", "देखो", "kya dikh", "kya chal", "kya hai",
            "what's on", "whats on", "what do you see", "look at", "tap ", "click ", "dabao", "क्लिक", "टैप",
        )

        /** Gemini `BidiGenerateContent` `tools` JSON array with phone-control declarations. */
        fun buildToolsPayload(): JSONArray {
            val declarations = JSONArray()
                .put(fn("look_at_screen", "Captures a screenshot and numbered UI element list of the user's current Android screen. Always call this before describing what is on screen or tapping an element_id."))
                .put(
                    fn(
                        "open_app",
                        "Opens an installed Android app by its visible name or package name (e.g., YouTube, WhatsApp, Settings, Camera).",
                        props = JSONObject().put("name", strProp("Visible app name or package name.")),
                        required = listOf("name"),
                    ),
                )
                .put(
                    fn(
                        "tap_element",
                        "Taps a UI element by its numeric element_id returned from look_at_screen.",
                        props = JSONObject().put("element_id", intProp("Numeric [id] from look_at_screen.")),
                        required = listOf("element_id"),
                    ),
                )
                .put(
                    fn(
                        "tap_text",
                        "Taps a visible button or item whose label matches text (e.g., Play, Search, Skip, Settings).",
                        props = JSONObject().put("text", strProp("Exact or partial visible text on screen.")),
                        required = listOf("text"),
                    ),
                )
                .put(
                    fn(
                        "tap_point",
                        "Taps normalized screen coordinates (0 to 1000 for both x and y, where 0,0 is top-left and 1000,1000 is bottom-right).",
                        props = JSONObject()
                            .put("x", numProp("Normalized X coordinate (0-1000)."))
                            .put("y", numProp("Normalized Y coordinate (0-1000).")),
                        required = listOf("x", "y"),
                    ),
                )
                .put(
                    fn(
                        "type_text",
                        "Types text into the focused field or element_id. Set submit=true only for search boxes.",
                        props = JSONObject()
                            .put("text", strProp("Text to type."))
                            .put("element_id", intProp("Optional element_id from look_at_screen."))
                            .put("submit", JSONObject().put("type", "BOOLEAN").put("description", "Press Enter after typing.")),
                        required = listOf("text"),
                    ),
                )
                .put(
                    fn(
                        "scroll",
                        "Scrolls the current screen.",
                        props = JSONObject().put(
                            "direction",
                            JSONObject()
                                .put("type", "STRING")
                                .put("enum", JSONArray().put("down").put("up").put("left").put("right"))
                                .put("description", "Scroll direction."),
                        ),
                        required = listOf("direction"),
                    ),
                )
                .put(
                    fn(
                        "press_key",
                        "Presses an Android global navigation or system action.",
                        props = JSONObject().put(
                            "key",
                            JSONObject()
                                .put("type", "STRING")
                                .put("enum", JSONArray().put("back").put("home").put("recents").put("notifications").put("quick_settings").put("screenshot").put("lock"))
                                .put("description", "System key name."),
                        ),
                        required = listOf("key"),
                    ),
                )
            return JSONArray().put(JSONObject().put("functionDeclarations", declarations))
        }

        private fun fn(
            name: String,
            description: String,
            props: JSONObject? = null,
            required: List<String> = emptyList(),
        ): JSONObject = JSONObject()
            .put("name", name)
            .put("description", description)
            .apply {
                if (props != null) {
                    val params = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", props)
                    if (required.isNotEmpty()) params.put("required", JSONArray(required))
                    put("parameters", params)
                }
            }

        private fun strProp(desc: String) = JSONObject().put("type", "STRING").put("description", desc)
        private fun intProp(desc: String) = JSONObject().put("type", "INTEGER").put("description", desc)
        private fun numProp(desc: String) = JSONObject().put("type", "NUMBER").put("description", desc)
    }
}
