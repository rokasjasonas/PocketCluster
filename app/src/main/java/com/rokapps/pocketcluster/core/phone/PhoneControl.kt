package com.rokapps.pocketcluster.core.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Turns the accessibility tree into a numbered text list the model can read, and performs
 * actions on it: tap / type / scroll / keys / open an app. Every action returns the screen as it
 * looks afterwards, which saves the model a round trip (and small models forget to look).
 */
class PhoneControl(private val ctx: Context) {

    private data class Element(val node: AccessibilityNodeInfo, val bounds: Rect)
    private var elements = listOf<Element>()
    private var elementsPkg: CharSequence? = null

    val enabled: Boolean get() = PhoneService.instance != null

    fun isServiceOn(): Boolean {
        val want = ComponentName(ctx, PhoneService::class.java).flattenToString()
        val on = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        return on.split(':').any { it.equals(want, ignoreCase = true) }
    }

    /** Read-only actions run without approval once the user switched phone control on. */
    fun mutates(action: String) = action !in setOf("screen", "list_apps")

    suspend fun run(a: JSONObject): String {
        val svc = PhoneService.instance
            ?: return "error: phone control is off. Ask the user to enable \"PocketCluster agent\" in Settings › Accessibility."
        return when (val action = a.optString("action")) {
            "screen" -> screen(svc)
            "list_apps" -> listApps()
            "tap", "long_press" -> {
                stale(svc, a)?.let { return it }
                val (x, y) = target(a) ?: return "error: give index (from the last screen) or x and y"
                val el = a.optInt("index", -1).let { elements.getOrNull(it) }
                val clicked = el != null && runCatching {
                    el.node.refresh()
                    clickable(el.node)?.performAction(
                        if (action == "tap") AccessibilityNodeInfo.ACTION_CLICK else AccessibilityNodeInfo.ACTION_LONG_CLICK)
                }.getOrNull() == true
                if (!clicked) gesture(svc, x, y, x, y, if (action == "tap") 60 else 800)
                after(svc)
            }
            "type" -> {
                stale(svc, a)?.let { return it }
                val el = a.optInt("index", -1).let { elements.getOrNull(it) }?.node
                    ?: svc.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?: return "error: no text field focused; tap one first or pass its index"
                el.refresh()
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, a.optString("text"))
                }
                if (!el.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return "error: that element does not accept text"
                if (a.optBoolean("submit") && Build.VERSION.SDK_INT >= 30) {
                    el.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
                after(svc)
            }
            "scroll" -> {
                val m = ctx.resources.displayMetrics
                val w = m.widthPixels.toFloat(); val h = m.heightPixels.toFloat()
                // Direction is where the content moves into view: "down" shows what is below.
                when (a.optString("direction", "down")) {
                    "up" -> gesture(svc, w / 2, h * 0.3f, w / 2, h * 0.75f, 350)
                    "left" -> gesture(svc, w * 0.2f, h / 2, w * 0.85f, h / 2, 300)
                    "right" -> gesture(svc, w * 0.85f, h / 2, w * 0.2f, h / 2, 300)
                    else -> gesture(svc, w / 2, h * 0.75f, w / 2, h * 0.3f, 350)
                }
                after(svc)
            }
            "key" -> {
                val g = when (a.optString("key")) {
                    "back" -> AccessibilityService.GLOBAL_ACTION_BACK
                    "home" -> AccessibilityService.GLOBAL_ACTION_HOME
                    "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
                    "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
                    "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
                    else -> return "error: key must be back, home, recents, notifications or quick_settings"
                }
                svc.performGlobalAction(g)
                after(svc)
            }
            "open_app" -> {
                val want = a.optString("app").trim()
                val app = launchable().firstOrNull { it.second.equals(want, true) || it.first.equals(want, true) }
                    ?: launchable().firstOrNull { it.first.contains(want, true) }
                    ?: return "error: no app matching \"$want\"; use list_apps"
                val intent = ctx.packageManager.getLaunchIntentForPackage(app.second)
                    ?: return "error: ${app.first} has no launcher activity"
                svc.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                delay(1200)
                after(svc)
            }
            else -> "error: unknown action \"$action\""
        }
    }

    /**
     * An index only means something on the screen it came from. If another app is in front now
     * (or the element is gone), refuse and hand back the current screen instead of tapping blind
     * at old coordinates — seen in testing: a stale "Alarm" index landed on a different app's tab.
     */
    private fun stale(svc: PhoneService, a: JSONObject): String? {
        if (!a.has("index")) return null
        val el = elements.getOrNull(a.optInt("index")) ?: return "error: no element ${a.opt("index")} on the last screen.\n" + screen(svc)
        val now = svc.rootInActiveWindow?.packageName
        if (now != null && elementsPkg != null && now != elementsPkg || !el.node.refresh()) {
            return "error: the screen changed since you last looked; here is the current screen, pick again.\n" + screen(svc)
        }
        return null
    }

    private suspend fun after(svc: PhoneService): String {
        delay(900) // let animations and the next screen settle
        return screen(svc)
    }

    private fun target(a: JSONObject): Pair<Float, Float>? {
        if (a.has("index")) elements.getOrNull(a.optInt("index"))?.let { return it.bounds.exactCenterX() to it.bounds.exactCenterY() }
        if (a.has("x") && a.has("y")) return a.optDouble("x").toFloat() to a.optDouble("y").toFloat()
        return null
    }

    private fun clickable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = n
        repeat(6) { if (cur == null || cur!!.isClickable) return cur; cur = cur!!.parent }
        return null
    }

    private suspend fun gesture(svc: PhoneService, x1: Float, y1: Float, x2: Float, y2: Float, ms: Long) =
        suspendCancellableCoroutine { cont ->
            val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
            val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build()
            val ok = svc.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { if (cont.isActive) cont.resume(true) }
                override fun onCancelled(d: GestureDescription?) { if (cont.isActive) cont.resume(false) }
            }, null)
            if (!ok && cont.isActive) cont.resume(false)
        }

    /** Numbered list of what is visible: "[3] Button "Send" (tap) @980,2050". */
    private fun screen(svc: PhoneService): String {
        val roots = runCatching { svc.windows.mapNotNull { it.root } }.getOrDefault(emptyList())
            .ifEmpty { listOfNotNull(svc.rootInActiveWindow) }
        if (roots.isEmpty()) return "Screen is not readable right now (locked, or a secure window)."
        val found = mutableListOf<Element>()
        val lines = mutableListOf<String>()
        val pkg = svc.rootInActiveWindow?.packageName ?: roots.first().packageName
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || found.size >= MAX_ELEMENTS || !n.isVisibleToUser) return
            val text = (n.text ?: n.contentDescription ?: n.hintText)?.toString()?.replace('\n', ' ')?.trim().orEmpty()
            val flags = buildList {
                if (n.isClickable) add("tap")
                if (n.isEditable) add("edit")
                if (n.isScrollable) add("scroll")
                if (n.isCheckable) add(if (n.isChecked) "on" else "off")
                if (n.isFocused) add("focused")
            }
            if (text.isNotEmpty() || n.isEditable || (n.isClickable && n.childCount == 0)) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (!r.isEmpty) {
                    val type = n.className?.toString()?.substringAfterLast('.') ?: "View"
                    lines += "[${found.size}] $type" + (if (text.isNotEmpty()) " \"${text.take(80)}\"" else "") +
                        (if (flags.isNotEmpty()) " (${flags.joinToString(",")})" else "") + " @${r.centerX()},${r.centerY()}"
                    found += Element(n, r)
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        roots.forEach { walk(it, 0) }
        elements = found
        elementsPkg = pkg
        return "App: $pkg\n" + lines.joinToString("\n").ifEmpty { "(nothing readable on screen)" } +
            if (found.size >= MAX_ELEMENTS) "\n… more elements not shown; scroll or be more specific" else ""
    }

    private fun launchable(): List<Pair<String, String>> {
        val pm = ctx.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(main, 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }.sortedBy { it.first.lowercase() }
    }

    private fun listApps() = launchable().joinToString("\n") { "${it.first} (${it.second})" }

    companion object {
        private const val MAX_ELEMENTS = 150

        val schema: JSONObject = JSONObject("""
            {"type":"object","properties":{
              "action":{"type":"string","enum":["screen","tap","long_press","type","scroll","key","open_app","list_apps"],
                "description":"screen = list what is visible as numbered elements; tap/long_press an element by index (or x,y); type text into a field (index or the focused one); scroll up/down/left/right; key back/home/recents/notifications; open_app by name"},
              "index":{"type":"integer","description":"Element number from the latest screen"},
              "x":{"type":"number"},"y":{"type":"number"},
              "text":{"type":"string","description":"Text for type"},
              "submit":{"type":"boolean","description":"Press enter after typing"},
              "direction":{"type":"string","enum":["up","down","left","right"]},
              "key":{"type":"string","enum":["back","home","recents","notifications","quick_settings"]},
              "app":{"type":"string","description":"App name or package for open_app"}
            },"required":["action"]}
        """.trimIndent())
    }
}
