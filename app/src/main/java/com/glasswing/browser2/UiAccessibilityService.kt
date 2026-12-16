package com.glasswing.browser2

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * v1.5: fast, ref-addressed UI control on the live accessibility tree —
 * NO uiautomator dump (~20-50 ms instead of seconds) and NO coordinate taps.
 *
 * This is the on-phone port of refbridge.py's stable-ref contract:
 *   key = parent_path/class|resource-id|label[:40]   (bounds NOT in the key)
 *   collision -> same key gets a stable "#occurrence" index
 *   list rows -> the row label is folded into the child key so that the
 *                "Delete" of "Rahul" != the "Delete" of "Amit"
 * A session-wide RefTable maps key -> ref (r1, r2, ...), so the same node
 * keeps the same ref across snaps even when lists reorder.
 *
 * Commands (routed by CommandBus, exposed over the existing long-poll):
 *   ui.snap                 -> [{ref,class,text,desc,label,bounds,clickable,editable}]
 *   ui.tap    {ref}         -> walk up to the nearest clickable ancestor ->ACTION_CLICK
 *   ui.type   {ref,text}    -> ACTION_SET_TEXT
 *   ui.back / ui.home       -> performGlobalAction
 */
class UiAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        info.packageNames = null // observe all apps
        serviceInfo = info
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) { /* stateless: we snap on demand */ }
    override fun onInterrupt() {}
    override fun onDestroy() { instance = null; super.onDestroy() }

    // ---------------- stable-ref table (Kotlin port of refbridge.RefTable) ----------------
    private val k2r = LinkedHashMap<String, String>()
    private val r2k = HashMap<String, String>()
    private var counter = 0

    private fun refFor(key: String): String {
        k2r[key]?.let { return it }
        counter += 1
        val r = "r$counter"
        k2r[key] = r
        r2k[r] = key
        return r
    }

    private fun nodeKey(n: AccessibilityNodeInfo, parentPath: String, rowLabel: String): String {
        val rid = n.viewIdResourceName ?: ""
        val lab = ((n.text?.toString() ?: n.contentDescription?.toString() ?: "").trim()).take(40)
        val cls = (n.className?.toString() ?: "").split(".").last()
        var key = "$parentPath/$cls|$rid|$lab"
        if (rowLabel.isNotEmpty()) key = "$key/$rowLabel"
        return key
    }

    private fun rowLabelOf(n: AccessibilityNodeInfo): String {
        n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it.take(40) }
        n.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it.take(40) }
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            val v = (c.text?.toString() ?: c.contentDescription?.toString() ?: "").trim()
            if (v.isNotEmpty()) return v.take(40)
        }
        return ""
    }

    private fun isInteractive(n: AccessibilityNodeInfo): Boolean =
        n.isClickable || n.isLongClickable || n.isCheckable ||
            (n.className?.toString()?.endsWith("EditText") == true)

    private fun boundsOf(n: AccessibilityNodeInfo): String {
        val r = Rect(); n.getBoundsInScreen(r)
        return "[${r.left},${r.top}][${r.right},${r.bottom}]"
    }

    private fun centerOf(n: AccessibilityNodeInfo): Pair<Int, Int> {
        val r = Rect(); n.getBoundsInScreen(r)
        return (r.left + r.right) / 2 to (r.top + r.bottom) / 2
    }

    /** Walk the live tree into ref-addressed element list. */
    fun snap(): JSONArray {
        val root = rootInActiveWindow ?: return JSONArray()
        val out = JSONArray()
        val used = HashMap<String, Int>()
        walk(root, "", out, used)
        return out
    }

    private fun walk(node: AccessibilityNodeInfo, parentPath: String, out: JSONArray, used: HashMap<String, Int>) {
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val cls = (child.className?.toString() ?: "node").split(".").last()
            val childPath = "$parentPath/$cls"
            if (isInteractive(child)) {
                var key = nodeKey(child, childPath, if (child.viewIdResourceName.isNullOrEmpty() || cls == "Button") rowLabelOf(node) else "")
                val n = used[key]
                if (n != null) { used[key] = n + 1; key = "$key#$n" } else { used[key] = 0 }
                val (cx, cy) = centerOf(child)
                out.put(JSONObject()
                    .put("ref", refFor(key))
                    .put("key", key)
                    .put("class", cls)
                    .put("text", child.text?.toString() ?: "")
                    .put("desc", child.contentDescription?.toString() ?: "")
                    .put("label", (child.text ?: child.contentDescription ?: "").toString())
                    .put("clickable", child.isClickable)
                    .put("editable", child.className?.toString()?.endsWith("EditText") == true)
                    .put("bounds", boundsOf(child))
                    .put("center", JSONArray().put(cx).put(cy)))
            }
            walk(child, childPath, out, used)
        }
    }

    /** Find the node currently mapped to ref by re-walking the live tree. */
    private fun findByRef(ref: String): AccessibilityNodeInfo? {
        val key = r2k[ref] ?: return null
        val root = rootInActiveWindow ?: return null
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, String>>()
        stack.addLast(root to "")
        while (stack.isNotEmpty()) {
            val (node, path) = stack.removeLast()
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val cls = (child.className?.toString() ?: "node").split(".").last()
                val childPath = "$path/$cls"
                if (isInteractive(child)) {
                    val k = nodeKey(child, childPath, if (child.viewIdResourceName.isNullOrEmpty() || cls == "Button") rowLabelOf(node) else "")
                    if (k == key) return child
                }
                stack.addLast(child to childPath)
            }
        }
        return null
    }

    fun snapJson(): String = snap().toString()

    /** ACTION_CLICK on the nearest clickable ancestor; no coordinates unless forced. */
    fun tapRef(ref: String): JSONObject {
        val n = findByRef(ref)
            ?: return JSONObject().put("ok", false).put("stale", r2k.containsKey(ref)).put("ref", ref)
                .put("error", "ref $ref not found")
        var c: AccessibilityNodeInfo? = n
        while (c != null && !c.isClickable) c = c.parent
        val target = c ?: n
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val (cx, cy) = centerOf(n) // reported for logging only
        return JSONObject().put("ok", ok).put("ref", ref).put("was", n.text ?: n.contentDescription ?: "")
            .put("center", JSONArray().put(cx).put(cy))
            .put("via", if (c != null) "ACTION_CLICK" else "none")
    }

    /** ACTION_SET_TEXT with the live node. */
    fun typeRef(ref: String, text: String): JSONObject {
        val n = findByRef(ref)
            ?: return JSONObject().put("ok", false).put("stale", r2k.containsKey(ref)).put("ref", ref).put("error", "ref $ref not found")
        // focus then set text
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        val ok = n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return JSONObject().put("ok", ok).put("ref", ref).put("typed", text)
    }

    fun global(action: String): JSONObject {
        val g = when (action) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            else -> return JSONObject().put("ok", false).put("error", "unknown global action $action")
        }
        return JSONObject().put("ok", performGlobalAction(g)).put("action", action)
    }

    companion object {
        @Volatile var instance: UiAccessibilityService? = null
        val isRunning: Boolean get() = instance != null
    }
}
