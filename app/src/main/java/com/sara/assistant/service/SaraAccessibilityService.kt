package com.sara.assistant.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

data class FocusedFieldInfo(
    val label: String,
    val isPassword: Boolean
)

class SaraAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: SaraAccessibilityService? = null
            private set
    }

    private val indexedNodes = mutableListOf<AccessibilityNodeInfo>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Passive listener; screen is inspected on-demand by ToolDispatcher
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }

    fun performGlobal(action: Int): Boolean {
        return performGlobalAction(action)
    }

    fun dumpScreenElements(): String {
        val root = rootInActiveWindow ?: return "No active window."
        indexedNodes.clear()
        val sb = StringBuilder()
        collectNodes(root, sb)
        return if (sb.isEmpty()) "Screen has no readable elements." else sb.toString()
    }

    private fun collectNodes(node: AccessibilityNodeInfo, sb: StringBuilder) {
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val hint = node.hintText?.toString()?.trim().orEmpty()
        val label = listOf(text, desc, hint).firstOrNull { it.isNotEmpty() } ?: ""

        if (node.isClickable || node.isEditable || node.isScrollable || label.isNotEmpty()) {
            if (node.isClickable || node.isEditable) {
                val idx = indexedNodes.size + 1
                indexedNodes.add(node)
                val typeTag = when {
                    node.isPassword -> "[PASSWORD]"
                    node.isEditable -> "[INPUT]"
                    node.isClickable -> "[BTN]"
                    else -> "[TEXT]"
                }
                sb.append("$idx. $typeTag \"$label\"\n")
            } else if (label.isNotEmpty()) {
                sb.append("   \"$label\"\n")
            }
        }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collectNodes(it, sb) }
        }
    }

    fun tapElement(number: Int, label: String): Boolean {
        val target = resolveNode(number, label) ?: return false
        if (target.isClickable) {
            return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        var parent = target.parent
        while (parent != null) {
            if (parent.isClickable) {
                return parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            parent = parent.parent
        }
        val rect = Rect()
        target.getBoundsInScreen(rect)
        return tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
    }

    fun typeTextIntoElement(number: Int, label: String, text: String, submit: Boolean): Boolean {
        val target = resolveNode(number, label) ?: return false
        if (target.isPassword) return false
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok && submit) {
            target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return ok
    }

    fun findFocusedTextFieldInfo(): FocusedFieldInfo? {
        val root = rootInActiveWindow ?: return null
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
        val label = focused.hintText?.toString()
            ?: focused.contentDescription?.toString()
            ?: focused.text?.toString()
            ?: ""
        return FocusedFieldInfo(label = label, isPassword = focused.isPassword)
    }

    fun typeIntoFocusedNode(text: String, submit: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (focused.isPassword) return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok && submit) {
            focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return ok
    }

    fun performScroll(forward: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val scrollable = findScrollable(root) ?: return false
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        return scrollable.performAction(action)
    }

    private fun findScrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val found = node.getChild(i)?.let { findScrollable(it) }
            if (found != null) return found
        }
        return null
    }

    fun performSwipe(direction: String): Boolean {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val cy = dm.heightPixels / 2f
        val dist = dm.heightPixels * 0.30f
        val (x1, y1, x2, y2) = when (direction.lowercase()) {
            "up" -> listOf(cx, cy + dist, cx, cy - dist)
            "down" -> listOf(cx, cy - dist, cx, cy + dist)
            "left" -> listOf(cx + dm.widthPixels * 0.3f, cy, cx - dm.widthPixels * 0.3f, cy)
            else -> listOf(cx - dm.widthPixels * 0.3f, cy, cx + dm.widthPixels * 0.3f, cy)
        }
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 280))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    private fun tapAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    private fun resolveNode(number: Int, label: String): AccessibilityNodeInfo? {
        if (number in 1..indexedNodes.size) {
            return indexedNodes[number - 1]
        }
        val q = label.trim().lowercase()
        if (q.isEmpty()) return null
        return indexedNodes.firstOrNull { node ->
            val t = node.text?.toString()?.lowercase().orEmpty()
            val d = node.contentDescription?.toString()?.lowercase().orEmpty()
            t.contains(q) || d.contains(q)
        }
    }
}
