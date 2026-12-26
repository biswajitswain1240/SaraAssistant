package com.sara.assistant.tools

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.BatteryManager
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sara.assistant.data.PersonaManager
import com.sara.assistant.data.SaraPreferences
import com.sara.assistant.service.SaraAccessibilityService
import kotlinx.coroutines.delay

class ToolDispatcher(
    private val context: Context,
    private val prefs: SaraPreferences,
    private val onRequestVoiceSwitch: (String) -> Unit,
    private val onRequestSingMode: (Boolean) -> Unit,
    private val onConfirmRiskyAction: suspend (String) -> Boolean
) {
    companion object {
        const val MAX_STEPS_PER_TASK = 25
        const val TASK_TIMEOUT_MS = 60_000L

        private val BLOCKED_KEYWORDS = listOf("password", "pin", "cvv", "otp", "passcode", "secret")
        private val RISKY_KEYWORDS = listOf("pay", "delete", "remove", "transfer", "send money", "purchase", "buy")
    }

    @Volatile
    var isCancelled: Boolean = false
    private var stepCount = 0
    private var taskStartTimeMs = 0L
    private var lastScreenHash = ""
    private var stuckCount = 0

    fun resetTaskBudget() {
        isCancelled = false
        stepCount = 0
        taskStartTimeMs = System.currentTimeMillis()
        lastScreenHash = ""
        stuckCount = 0
    }

    fun cancelCurrentTask() {
        isCancelled = true
    }

    fun buildToolDeclarations(): JsonArray {
        val declarations = JsonArray()
        fun addTool(name: String, desc: String, props: Map<String, Pair<String, String>>, required: List<String> = emptyList()) {
            val fn = JsonObject().apply {
                addProperty("name", name)
                addProperty("description", desc)
                val params = JsonObject().apply {
                    addProperty("type", "OBJECT")
                    val pObj = JsonObject()
                    for ((k, v) in props) {
                        pObj.add(k, JsonObject().apply {
                            addProperty("type", v.first)
                            addProperty("description", v.second)
                        })
                    }
                    add("properties", pObj)
                    if (required.isNotEmpty()) {
                        val reqArr = JsonArray()
                        required.forEach { reqArr.add(it) }
                        add("required", reqArr)
                    }
                }
                add("parameters", params)
            }
            declarations.add(fn)
        }

        addTool("inspect_screen", "Read all interactive UI elements on the current screen with numbered labels.", emptyMap())
        addTool("tap", "Tap an element by its number or label.", mapOf(
            "number" to ("INTEGER" to "Element number from inspect_screen"),
            "label" to ("STRING" to "Element text/description")
        ))
        addTool("type_text", "Type text into a specified element.", mapOf(
            "number" to ("INTEGER" to "Element number"),
            "label" to ("STRING" to "Field label"),
            "text" to ("STRING" to "Text to type"),
            "submit" to ("BOOLEAN" to "Press enter after typing")
        ), listOf("text"))
        addTool("voice_type", "Type dictated text into the currently focused text field.", mapOf(
            "text" to ("STRING" to "Dictated text to type"),
            "submit" to ("BOOLEAN" to "Whether to submit/press enter")
        ), listOf("text"))
        addTool("swipe", "Swipe on screen.", mapOf(
            "direction" to ("STRING" to "up, down, left, right")
        ), listOf("direction"))
        addTool("scroll", "Scroll forward or backward.", mapOf(
            "direction" to ("STRING" to "forward or backward")
        ), listOf("direction"))
        addTool("back", "Press system Back button.", emptyMap())
        addTool("home", "Press system Home button.", emptyMap())
        addTool("recents", "Open recent apps.", emptyMap())
        addTool("open_notifications", "Open notification shade.", emptyMap())
        addTool("open_app", "Launch an installed app by name.", mapOf(
            "app_name" to ("STRING" to "App name, e.g. WhatsApp, YouTube, Settings")
        ), listOf("app_name"))
        addTool("wait", "Wait briefly for UI to settle.", mapOf(
            "ms" to ("INTEGER" to "Milliseconds to wait (max 3000)")
        ))
        addTool("play_game", "Open or play a game conversationally or via screen control.", mapOf(
            "name" to ("STRING" to "Game name"),
            "action" to ("STRING" to "Move or action")
        ), listOf("name"))
        addTool("solve_puzzle", "Solve a math, logic, or word puzzle.", mapOf(
            "description" to ("STRING" to "Puzzle description")
        ), listOf("description"))
        addTool("sing_song", "Sing a song with Auto-Tune vocal processing.", mapOf(
            "title" to ("STRING" to "Song title or theme"),
            "lyrics" to ("STRING" to "Short catchy lyrics to sing"),
            "mood" to ("STRING" to "happy, romantic, playful")
        ), listOf("lyrics"))
        addTool("set_voice", "Switch active ElevenLabs voice ID.", mapOf(
            "voice_id" to ("STRING" to "ElevenLabs voice ID")
        ), listOf("voice_id"))
        addTool("get_battery_status", "Get current phone battery percentage and charging status.", emptyMap())
        addTool("task_done", "Mark the current multi-step phone task complete and revert persona to Default.", mapOf(
            "summary" to ("STRING" to "Short summary of what was completed")
        ))

        return JsonArray().apply {
            add(JsonObject().apply { add("functionDeclarations", declarations) })
        }
    }

    suspend fun dispatch(name: String, args: JsonObject): JsonObject {
        val result = JsonObject()
        if (isCancelled) {
            result.addProperty("error", "Task cancelled by user.")
            return result
        }

        if (taskStartTimeMs == 0L) taskStartTimeMs = System.currentTimeMillis()
        if (System.currentTimeMillis() - taskStartTimeMs > TASK_TIMEOUT_MS) {
            result.addProperty("error", "Task timed out (60s safety limit).")
            PersonaManager.resetToDefault()
            return result
        }

        stepCount++
        if (stepCount > MAX_STEPS_PER_TASK) {
            result.addProperty("error", "Step budget exceeded (25 steps max). Stopping safely.")
            PersonaManager.resetToDefault()
            return result
        }

        // Task-boundary Persona auto-switching
        when (name) {
            "inspect_screen", "tap", "type_text", "open_app" -> {
                if (PersonaManager.current() == PersonaManager.DEFAULT) {
                    PersonaManager.switchTo(PersonaManager.FOCUSED)
                }
            }
            "play_game" -> PersonaManager.switchTo(PersonaManager.PLAYFUL)
            "solve_puzzle" -> PersonaManager.switchTo(PersonaManager.THINKER)
        }

        val acc = SaraAccessibilityService.instance

        return when (name) {
            "inspect_screen" -> {
                if (acc == null) {
                    result.addProperty("error", "Accessibility Service is not enabled. Ask user to enable Sara Accessibility.")
                } else {
                    val dump = acc.dumpScreenElements()
                    val hash = dump.hashCode().toString()
                    if (hash == lastScreenHash) stuckCount++ else stuckCount = 0
                    lastScreenHash = hash
                    if (stuckCount >= 4) {
                        result.addProperty("warning", "Screen hasn't changed for 4 steps (stuck detector).")
                    }
                    result.addProperty("screen", dump)
                }
                result
            }
            "tap" -> {
                if (acc == null) {
                    result.addProperty("error", "Accessibility Service not enabled.")
                } else {
                    val label = args.get("label")?.asString ?: ""
                    if (RISKY_KEYWORDS.any { label.lowercase().contains(it) }) {
                        val ok = onConfirmRiskyAction("Tap '$label'?")
                        if (!ok) {
                            result.addProperty("error", "User declined risky action: $label")
                            return result
                        }
                    }
                    val num = args.get("number")?.asInt ?: -1
                    val success = acc.tapElement(num, label)
                    result.addProperty("success", success)
                }
                result
            }
            "type_text" -> {
                val text = args.get("text")?.asString ?: ""
                val label = args.get("label")?.asString ?: ""
                if (isBlockedInput(label, text)) {
                    result.addProperty("error", "Blocked: never types into password/PIN/CVV fields.")
                    return result
                }
                if (acc == null) {
                    result.addProperty("error", "Accessibility Service not enabled.")
                } else {
                    val num = args.get("number")?.asInt ?: -1
                    val submit = args.get("submit")?.asBoolean ?: false
                    val ok = acc.typeTextIntoElement(num, label, text, submit)
                    result.addProperty("success", ok)
                }
                result
            }
            "voice_type" -> {
                val text = args.get("text")?.asString ?: ""
                val submit = args.get("submit")?.asBoolean ?: false
                if (acc == null) {
                    result.addProperty("error", "Accessibility Service not enabled.")
                } else {
                    val focusedInfo = acc.findFocusedTextFieldInfo()
                    if (focusedInfo == null) {
                        result.addProperty("error", "No text field is currently focused. Ask user to tap a field or repeat.")
                    } else if (focusedInfo.isPassword || isBlockedInput(focusedInfo.label, text)) {
                        result.addProperty("error", "Blocked: focused field is a password/PIN/CVV field.")
                    } else {
                        val ok = acc.typeIntoFocusedNode(text, submit)
                        result.addProperty("success", ok)
                    }
                }
                result
            }
            "swipe" -> {
                val dir = args.get("direction")?.asString ?: "up"
                val ok = acc?.performSwipe(dir) ?: false
                result.addProperty("success", ok)
                result
            }
            "scroll" -> {
                val dir = args.get("direction")?.asString ?: "forward"
                val ok = acc?.performScroll(dir == "forward") ?: false
                result.addProperty("success", ok)
                result
            }
            "back" -> {
                result.addProperty("success", acc?.performGlobal(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK) ?: false)
                result
            }
            "home" -> {
                result.addProperty("success", acc?.performGlobal(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME) ?: false)
                result
            }
            "recents" -> {
                result.addProperty("success", acc?.performGlobal(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS) ?: false)
                result
            }
            "open_notifications" -> {
                result.addProperty("success", acc?.performGlobal(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS) ?: false)
                result
            }
            "open_app" -> {
                val appName = args.get("app_name")?.asString ?: ""
                val ok = launchAppByName(appName)
                result.addProperty("success", ok)
                if (!ok) result.addProperty("error", "Could not find installed app: $appName")
                result
            }
            "wait" -> {
                val ms = (args.get("ms")?.asLong ?: 1000L).coerceIn(100L, 3000L)
                delay(ms)
                result.addProperty("waited_ms", ms)
                result
            }
            "play_game" -> {
                val gameName = args.get("name")?.asString ?: ""
                result.addProperty("status", "ready")
                result.addProperty("note", "Use inspect_screen/tap for on-screen games, or answer conversationally for riddles/word games.")
                result.addProperty("game", gameName)
                result
            }
            "solve_puzzle" -> {
                result.addProperty("status", "ready")
                result.addProperty("note", "Reason through the puzzle and speak the answer in 1-2 short natural sentences.")
                result
            }
            "sing_song" -> {
                onRequestSingMode(true)
                result.addProperty("auto_tune_active", prefs.autoTuneEnabled)
                result.addProperty("lyrics", args.get("lyrics")?.asString ?: "")
                result
            }
            "set_voice" -> {
                val vid = args.get("voice_id")?.asString ?: ""
                if (vid.isNotBlank()) onRequestVoiceSwitch(vid)
                result.addProperty("voice_id", vid)
                result
            }
            "get_battery_status" -> {
                val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                result.addProperty("battery_percent", pct)
                result.addProperty("is_charging", bm.isCharging)
                result
            }
            "task_done" -> {
                PersonaManager.resetToDefault()
                onRequestSingMode(false)
                resetTaskBudget()
                result.addProperty("status", "done")
                result
            }
            else -> {
                result.addProperty("error", "Unknown tool: $name")
                result
            }
        }
    }

    private fun isBlockedInput(label: String, text: String): Boolean {
        val l = label.lowercase()
        return BLOCKED_KEYWORDS.any { l.contains(it) }
    }

    private fun launchAppByName(appName: String): Boolean {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        val target = appName.trim().lowercase()
        val match = apps.firstOrNull {
            it.loadLabel(pm).toString().lowercase().contains(target)
        } ?: return false

        val launchIntent = pm.getLaunchIntentForPackage(match.activityInfo.packageName) ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launchIntent)
        return true
    }
}
