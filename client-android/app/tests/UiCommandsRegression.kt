package com.crawler.executor

import android.graphics.Rect
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.NodeData
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

private fun noHandles() = check(AccessibilityNodeInfo.outstanding == 0) { "Leaked node handles: ${AccessibilityNodeInfo.outstanding}" }
private inline fun <reified T : Throwable> rejected(action: () -> Unit) {
    try { action(); error("Expected ${T::class.java.simpleName}") }
    catch (failure: Throwable) { check(failure is T) { "Unexpected $failure" } }
}

fun main(args: Array<String>) {
    val service = AccessibilityBridge()
    service.directory = File(args[0]).apply { mkdirs() }
    service.onServiceConnected()
    val ui = UiBridge(service)
    val launchActive = AtomicBoolean(true)
    val launchLines = mutableListOf<String>()
    val launcher = UiBridge(service, "com.xingin.xhs", active = { launchActive.get() }, onLog = { launchLines.add(it) })
    val activitiesBefore = service.starts
    check(launcher.launch_app("com.example.target"))
    val appCall = AppCommands.calls.last()
    check(appCall.method == "openApp" && appCall.pkg == "com.example.target" && appCall.url == null)
    check(appCall.context === service && appCall.hookTarget == "com.xingin.xhs" && appCall.active())
    val link = "xhsdiscover://user/abc_123-ef"
    check(launcher.open_xhs_deeplink(link))
    val urlCall = AppCommands.calls.last()
    check(urlCall.method == "openUrl" && urlCall.pkg == "com.xingin.xhs" && urlCall.url == link)
    check(urlCall.context === service && urlCall.hookTarget == "com.xingin.xhs")
    check(service.starts == activitiesBefore) // Both legacy entries must use the shared launch policy.
    AppCommands.result = "{\"ok\":false,\"code\":\"HOOK_NOT_READY\",\"message\":\"fixture reason\",\"requestAccepted\":true,\"foregroundConfirmed\":true,\"hookReady\":false}"
    check(!launcher.launch_app("com.example.target") && !launcher.open_xhs_deeplink(link))
    check(launchLines.any { it.contains("openUrl com.xingin.xhs：HOOK_NOT_READY") && it.contains("fixture reason") &&
        it.contains("requestAccepted=true") && it.contains("foregroundConfirmed=true") && it.contains("hookReady=false") && it.contains("ms") })
    check(launchLines.none { it.contains(link) || it.contains("abc_123-ef") })
    val preparation = object : AppCommands.LaunchPreparation {
        override fun allowed(): Boolean {
            check(AppCommands.inCommand) { "preparation guard ran outside the native command's bounded scope" }
            return true
        }
        override fun ready() = false
    }
    val preparingUi = UiBridge(service, "com.xingin.xhs", active = { error("ordinary action must stay gated") },
        onLog = {}, launchPreparation = preparation)
    check(!preparingUi.launch_app("com.xingin.xhs")) // A failure result does not require a ready meter to report failure.
    rejected<IllegalStateException> { preparingUi.open_xhs_deeplink(link) }
    rejected<IllegalStateException> { preparingUi.launch_app("com.example.other") }
    val throwingLogger = UiBridge(service, onLog = { error("diagnostic failure") })
    check(!throwingLogger.open_xhs_deeplink(link)) // A logging failure cannot change the command result.
    AppCommands.result = "{\"ok\":true}"
    AppCommands.failure = CancellationException("cancel from command")
    rejected<CancellationException> { launcher.launch_app("com.example.target") }
    rejected<CancellationException> { launcher.open_xhs_deeplink(link) }
    check(launchLines.any { it.contains("openUrl com.xingin.xhs 异常：CancellationException") })
    AppCommands.failure = null
    val callsBeforeExpired = AppCommands.calls.size
    launchActive.set(false)
    check(!appCall.active() && !urlCall.active()) // Forward a live supplier, never a captured Boolean.
    rejected<CancellationException> { launcher.launch_app("com.example.target") }
    rejected<CancellationException> { launcher.open_xhs_deeplink(link) }
    check(AppCommands.calls.size == callsBeforeExpired)
    launchActive.set(true)
    AppCommands.beforeResult = { launchActive.set(false) }
    rejected<CancellationException> { launcher.launch_app("com.example.target") }
    launchActive.set(true)
    rejected<CancellationException> { launcher.open_xhs_deeplink(link) }
    AppCommands.beforeResult = null
    launchActive.set(true)
    val callsBeforeInvalid = AppCommands.calls.size
    rejected<IllegalArgumentException> { launcher.launch_app("com.example;id") }
    rejected<IllegalArgumentException> { launcher.open_xhs_deeplink("xhsdiscover://item/demo?extra=1") }
    rejected<IllegalArgumentException> { launcher.open_xhs_deeplink("https://example.com/item/demo") }
    check(AppCommands.calls.size == callsBeforeInvalid)
    Looper.main = true
    try {
        rejected<IllegalStateException> { launcher.launch_app("com.example.target") }
        rejected<IllegalStateException> { launcher.open_xhs_deeplink(link) }
    } finally { Looper.main = false }
    check(AppCommands.calls.size == callsBeforeInvalid)
    val label = NodeData(text="Name", id="fixture:id/label", bounds=Rect(10,10,100,40))
    val input = NodeData(text="Name", id="fixture:id/input", editable=true, className="android.widget.EditText", bounds=Rect(200,100,500,180))
    val clipped = NodeData(id="fixture:id/clipped", desc="clipped", bounds=Rect(-20,2195,60,2300))
    val hidden = NodeData(id="fixture:id/hidden", visible=false)
    val root = NodeData(className="android.widget.ScrollView", scrollable=true, bounds=Rect(0,0,1080,2200))
        .add(label).add(input).add(clipped).add(hidden)
    service.root = root
    val secret=NodeData(text="fixture password",desc="private",editable=true).apply {password=true}
        .add(NodeData(text="secret child",desc="private child"))
    service.root=NodeData(text="root").add(secret).add(NodeData(text="public"))
    val debug=ui.debugTree(400,25);val debugNodes=debug.getJSONArray("nodes")
    check(debugNodes.length()==4 && !debug.getBoolean("truncated"))
    check(debugNodes.getJSONObject(1).getString("parentId")==debugNodes.getJSONObject(0).getString("nodeId"))
    check(debugNodes.getJSONObject(2).getString("parentId")==debugNodes.getJSONObject(1).getString("nodeId"))
    for(i in 1..2)check(debugNodes.getJSONObject(i).getBoolean("password")&&debugNodes.getJSONObject(i).getString("text").isEmpty()&&debugNodes.getJSONObject(i).getString("description").isEmpty())
    check(ui.debugTree(2,25).getBoolean("truncated"));check(ui.debugTree(400,0).getBoolean("truncated"));noHandles()
    val sequence=ui.debugDisplay().getLong("windowSequence")
    service.onAccessibilityEvent(android.view.accessibility.AccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED))
    check(ui.debugDisplay().getLong("windowSequence")>sequence)
    service.root=null;check(ui.debugTree().getString("status")=="unavailable");check(ui.debugDisplay().getInt("activeWindowId")==-1);noHandles()
    service.root=root

    val nodes = JSONArray(ui.find_all("{\"editable\":true,\"enabled\":true,\"visible\":true}"))
    check(nodes.length() == 1 && nodes.getJSONObject(0).getString("id") == input.id)
    check(nodes.getJSONObject(0).getJSONObject("bounds").getInt("left") == 200)
    val dump = JSONArray(ui.dump())
    check(dump.getJSONObject(0).get("bounds") is String)
    check(dump.getJSONObject(0).getJSONObject("bounds_px").getInt("bottom") == 2200)
    noHandles()
    check(JSONObject(ui.wait_for("{\"id\":\"fixture:id/input\"}", 0)!!).getBoolean("editable"))
    check(ui.wait_for("{\"id\":\"missing\"}", 0) == null)
    check(!ui.wait_gone_text("Name", 0))
    check(ui.wait_gone_text("not present", 0))
    rejected<IllegalArgumentException> { ui.find_all("{\"text_contians\":\"Name\"}") }
    noHandles()

    check(ui.set_text_by_text("Name", "Changed", false, 0))
    check(label.actions.isEmpty() && input.actions == listOf(AccessibilityNodeInfo.ACTION_SET_TEXT))
    rejected<IllegalArgumentException> { ui.set_text("{\"editable\":false}", "No") }
    check(!ui.set_text("{\"id\":\"fixture:id/hidden\"}", "No"))
    check(ui.click_text("Name", false, 0, 0))
    check(service.gestures.last().strokes.single().path.points.single() == (54f to 24f))
    check(ui.click_center("{\"id\":\"fixture:id/clipped\"}", 0, 64))
    val point = service.gestures.last().strokes.single().path.points.single()
    check(point.first >= 0 && point.first < 60 && point.second >= 2195 && point.second < 2200)
    val before = service.gestures.size
    check(!ui.click_id("fixture:id/hidden"))
    check(service.gestures.size == before)
    check(root.actions.isEmpty() && label.actions.isEmpty() && clipped.actions.isEmpty())
    check(ui.tap(20, 30, 0))
    check(service.gestures.last().strokes.single().path.points.single() == (20f to 30f))
    check(!ui.tap(-1, 0))
    check(ui.swipe(-100, -100, 9999, 9999, 345, 0))
    val swipe = service.gestures.last().strokes.single()
    check(swipe.duration == 345L && swipe.path.points == listOf(0f to 0f, 1079f to 2399f))
    check(swipe.path.controls.isEmpty())
    check(ui.swipe(100,200,300,400,300,3))
    val curved = service.gestures.last().strokes.single().path
    check(curved.controls.size == 1 && curved.controls.single().first in 194f..206f
        && curved.controls.single().second in 294f..306f)
    check(ui.long_press(30, 40, 700, 0))
    check(service.gestures.last().strokes.single().duration == 700L)
    check(service.gestures.last().strokes.single().path.controls.isEmpty())
    check(ui.scroll_down(0) && ui.scroll_up(0))
    check(service.gestures.last().strokes.single().path.controls.isEmpty())
    check(ui.scroll_down())
    check(service.gestures.last().strokes.single().path.controls.size == 1)
    check(root.actions.isEmpty())
    noHandles()

    // Real XHS geometry: the comment RecyclerView extends behind a fixed bar at y=2116.
    val comments = NodeData(className="androidx.recyclerview.widget.RecyclerView",scrollable=true,bounds=Rect(0,1509,1080,2400))
    service.root = NodeData(className="android.widget.FrameLayout",bounds=Rect(0,0,1080,2400))
        .add(comments).add(NodeData(className="android.widget.FrameLayout",bounds=Rect(0,2116,1080,2400)))
    check(ui.scroll_down(0))
    val commentSwipe = service.gestures.last().strokes.single().path.points
    check(commentSwipe.first()==539f to 2043f && commentSwipe.last()==539f to 1687f)
    check(commentSwipe.all { it.second in 1509f..2115f })
    check(ui.scroll_up(0))
    check(service.gestures.last().strokes.single().path.points.first().second==1687f)
    noHandles()
    service.root=root

    Looper.main = true
    try { rejected<IllegalStateException> { ui.tap(20, 20) } }
    finally { Looper.main = false }
    val active = AtomicBoolean(true)
    val cached = UiBridge(service, null, active = { active.get() })
    active.set(false)
    val beforeCancelled = service.gestures.size
    rejected<CancellationException> { cached.tap(20,20) }
    rejected<CancellationException> { cached.find_all("{}") }
    check(service.gestures.size == beforeCancelled)
    active.set(true)
    Thread { Thread.sleep(40); active.set(false) }.start()
    val waitingAt = System.nanoTime()
    rejected<CancellationException> { cached.wait_for("{\"id\":\"missing\"}", 10) }
    check((System.nanoTime() - waitingAt) / 1_000_000L < 500)
    noHandles()
    active.set(true)
    service.gestureDelay = 200
    Thread { Thread.sleep(30); active.set(false) }.start()
    rejected<CancellationException> { cached.tap(20,20) }
    val delivered = service.gestures.size
    Thread.sleep(250)
    check(service.gestures.size == delivered) // Late callback must never initiate another gesture.
    service.gestureDelay = 0
    service.omitCallback = true
    check(!ui.tap(20,20))
    service.omitCallback = false

    val wide = NodeData(bounds=Rect(0,0,1080,2200))
    repeat(3000) { wide.add(NodeData(id="n$it")) }
    service.root = wide
    check(JSONArray(ui.find_all("{}")).length() == 400)
    check(!ui.wait_gone_text("unseen beyond traversal limit", 0))
    noHandles()
    service.root = null
    check(!ui.wait_gone_text("Name", 0))
    service.root = root
    service.screenshotErrors.add(3)
    val shot = File(ui.screenshot("regression"))
    check(shot.isFile && service.screenshotCalls == 2)
    shot.delete()
    service.screenshotErrors.add(9)
    val callsBeforeFailure = service.screenshotCalls
    rejected<IllegalStateException> { ui.screenshot("fail") }
    check(service.screenshotCalls == callsBeforeFailure + 1)
    noHandles()
    service.onDestroy()
    val callsBeforeDisconnected = AppCommands.calls.size
    rejected<IllegalStateException> { launcher.launch_app("com.example.target") }
    rejected<IllegalStateException> { launcher.open_xhs_deeplink(link) }
    check(AppCommands.calls.size == callsBeforeDisconnected)
    println("PASS: production UiBridge selectors, editable targeting, gesture dispatch, clipping, cancellation, node recycling and screenshot retry")
}
