package com.crawler.executor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/** Bounded, typed command facade: no Python eval, arbitrary shell, raw hooks or device file paths. */
internal class DeviceDebugEngine(private val context: Context) : AutoCloseable {
    private data class Snapshot(val id: String, val file: File?, val metadata: JSONObject, val tree: JSONObject, val until: Long)
    private data class Template(val file: File, val until: Long)
    private val root = File(context.cacheDir, "device-debug").apply { mkdirs() }
    init { root.listFiles()?.forEach { if (it.isFile) it.delete() } }
    private val snapshots = linkedMapOf<String, Snapshot>()
    private val templates = linkedMapOf<String, Template>()
    private val operations = listOf("snapshot", "screenshot", "ui_tree", "ui_query", "ui_action", "app_state", "app_open",
        "app_stop", "app_restart", "ocr", "find_image", "template_register", "hook_status", "debug_acquire", "debug_release")
    private val writes = setOf("ui_action", "app_open", "app_stop", "app_restart", "template_register")

    fun capabilities(): JSONObject = JSONObject().put("protocolVersion", 1).put("operations", JSONArray(operations))
        .put("screenshotSupported", Build.VERSION.SDK_INT >= 30).put("maxNodes", 400).put("maxDepth", 25)
        .put("maxTemplateBytes", 32768).put("maxSnapshots", 4).put("snapshotTtlMs", 120000)
        .put("coordinateSpace", "display_pixels").put("passwordRedaction", "known_accessibility_password_regions")
        .put("visionRegionSupported", true)

    fun state(): JSONObject = JSONObject(DeviceOperationArbiter.state()).put("accessibilityReady", AccessibilityBridge.ready(context).first)
        .put("accessibilityReason", AccessibilityBridge.ready(context).second).put("hookReceiverReady", HookReceiver.started)
        .put("collectionRunning", TaskLoopService.running).put("pythonBusy", PyRunner.isBusy())
        .put("rootReady", RootMode.current().success).put("rootStatus", RootMode.current().code)

    @Synchronized fun execute(ctx: DeviceDebugContext): JSONObject {
        ctx.check(); clean()
        check(ctx.operation in operations) { "UNSUPPORTED_OPERATION" }
        if (ctx.operation == "debug_acquire") {
            check(!PyRunner.isBusy()) { "DEVICE_BUSY" }
            DeviceOperationArbiter.acquire(ctx.arguments.getString("leaseId"), ctx.arguments.getLong("expiresAt"))
            return JSONObject().put("leaseId", ctx.arguments.getString("leaseId")).put("expiresAt", ctx.arguments.getLong("expiresAt"))
        }
        if (ctx.operation == "debug_release") {
            DeviceOperationArbiter.release(ctx.arguments.optString("leaseId", ctx.leaseId))
            return JSONObject().put("released", true)
        }
        val permit = if (ctx.operation in writes) DeviceOperationArbiter.beginWrite(ctx.leaseId) else null
        try {
            val active = { ctx.active() && (permit == null || DeviceOperationArbiter.valid(ctx.leaseId)) }
            val ui = UiBridge(context, null, active)
            val app = AppCommands(context, { active() }, { /* Arguments/results may be private; do not log them. */ }, null)
            val vision = NativeVision(context, { active() }, { ui.screenshot("debug-vision") })
            val args = ctx.arguments
            return when (ctx.operation) {
                "snapshot", "screenshot", "ui_tree" -> capture(ctx, ui)
                "ui_query" -> query(ctx, ui)
                "ui_action" -> action(ctx, ui)
                "app_state" -> if (args.optString("packageName").isEmpty()) JSONObject().put("foregroundPackage", app.foregroundPackage())
                    else JSONObject(app.appInfo(args.getString("packageName"))).put("foregroundPackage", app.foregroundPackage())
                "app_open", "app_stop", "app_restart" -> {
                    val timeout = ((args.optInt("timeoutMs", 15000) + 999) / 1000).coerceIn(1, 30)
                    val pkg = args.getString("packageName")
                    AppCommands.validatePackage(pkg)
                    JSONObject(when (ctx.operation) {
                        "app_open" -> if (args.has("url")) app.openUrl(pkg, args.getString("url"), timeout) else app.openApp(pkg, timeout)
                        "app_stop" -> app.stopApp(pkg, timeout)
                        else -> app.restartApp(pkg, timeout)
                    })
                }
                "ocr" -> {
                    val snap = imageSnapshot(ctx, ui)
                    val region = if (args.has("region")) args.getJSONObject("region") else null
                    val coordinates = transform(snap)
                    coordinates.visionToDisplay(JSONObject(vision.ocr(requireNotNull(snap.file) { "SNAPSHOT_HAS_NO_IMAGE" }.absolutePath, coordinates.imageRegion(region))))
                        .put("snapshotId", snap.id).put("region", region ?: JSONObject.NULL)
                }
                "find_image" -> {
                    val snap = snapshot(args.getString("snapshotId"))
                    val template = templates[args.getString("templateId")] ?: error("TEMPLATE_EXPIRED_OR_UNKNOWN")
                    val threshold = args.optDouble("threshold", .9)
                    require(threshold.isFinite() && threshold in 0.0..1.0) { "INVALID_THRESHOLD" }
                    val region = if (args.has("region")) args.getJSONObject("region") else null
                    val coordinates = transform(snap)
                    val found = vision.findImage(template.file.absolutePath, requireNotNull(snap.file) { "SNAPSHOT_HAS_NO_IMAGE" }.absolutePath, threshold, coordinates.imageRegion(region))
                    if(found == "null") JSONObject().put("found",false).put("snapshotId",snap.id).put("coordinateSpace","display_pixels").put("region", region ?: JSONObject.NULL)
                    else coordinates.visionToDisplay(JSONObject(found)).put("found",true).put("snapshotId", snap.id).put("region", region ?: JSONObject.NULL)
                }
                "template_register" -> registerTemplate(args)
                "hook_status" -> {
                    val pkg = args.optString("packageName").ifEmpty { null }
                    if (pkg != null) AppCommands.validatePackage(pkg)
                    val raw = JSONObject(HookBridge(pkg, active).stats())
                    // Only readiness/counters. Never expose hosts, payloads, headers or consume task buffers.
                    JSONObject().put("started", raw.optBoolean("started")).put("buffered", raw.optInt("buffered"))
                        .put("dropped", raw.optInt("dropped")).put("targetApp", pkg ?: JSONObject.NULL)
                        .put("targetReady", raw.optBoolean("targetReady")).put("lastPingAt", raw.optLong("lastPingAt"))
                }
                else -> error("UNSUPPORTED_OPERATION")
            }.also { ctx.check() }
        } finally { permit?.close() }
    }

    private fun snapshot(id: String): Snapshot = snapshots[id]?.takeIf { it.until > System.currentTimeMillis() }
        ?: error("SNAPSHOT_EXPIRED_OR_UNKNOWN")

    private fun transform(snap: Snapshot) = DebugCoordinateTransform(snap.metadata.getInt("displayWidth"),snap.metadata.getInt("displayHeight"),
        snap.metadata.getInt("sourceImageWidth"),snap.metadata.getInt("sourceImageHeight"))

    private fun imageSnapshot(ctx: DeviceDebugContext, ui: UiBridge): Snapshot {
        if (ctx.arguments.optString("snapshotId").isNotEmpty()) return snapshot(ctx.arguments.getString("snapshotId"))
        val result = capture(ctx, ui, forceImage = true)
        return snapshot(result.getString("snapshotId"))
    }

    private fun capture(ctx: DeviceDebugContext, ui: UiBridge, forceImage: Boolean = false): JSONObject {
        val args = ctx.arguments
        val withImage = forceImage || (ctx.operation != "ui_tree" && args.optBoolean("includeScreenshot", true))
        val withTree = ctx.operation != "screenshot" && args.optBoolean("includeUiTree", true)
        val maxNodes = args.optInt("maxNodes", 400); val maxDepth = args.optInt("maxDepth", 25)
        val maxEdge = args.optInt("maxEdge", 1600)
        require(maxNodes in 1..400 && maxDepth in 0..25 && maxEdge in 320..2000) { "INVALID_SNAPSHOT_LIMIT" }
        val start = System.currentTimeMillis()
        val before = ui.debugDisplay()
        val id = UUID.randomUUID().toString()
        // Capture extra nodes for known password regions, independently of public response truncation.
        val allTree = ui.debugTree(2000, 25)
        val sourceNodes = allTree.optJSONArray("nodes") ?: JSONArray()
        val publicNodes = JSONArray()
        var nodeBytes = 0
        for (i in 0 until sourceNodes.length()) {
            val node = sourceNodes.getJSONObject(i)
            val size = node.toString().toByteArray(Charsets.UTF_8).size
            if (nodeBytes + size > 210 * 1024) break
            if (node.optInt("depth") <= maxDepth && publicNodes.length() < maxNodes && nodeBytes + size <= 210 * 1024) {
                publicNodes.put(node); nodeBytes += size
            }
        }
        val reasons = linkedSetOf<String>()
        val sourceReasons = allTree.optJSONArray("reasons") ?: JSONArray()
        for (i in 0 until sourceReasons.length()) reasons.add(sourceReasons.getString(i))
        if (publicNodes.length() < sourceNodes.length()) reasons.add("requestedLimit")
        val tree = if (allTree.has("nodes")) JSONObject().put("nodes", publicNodes).put("visitedCount", allTree.optInt("visitedCount"))
            .put("returnedCount", publicNodes.length()).put("truncated", reasons.isNotEmpty()).put("reasons", JSONArray(reasons.toList())) else allTree
        var fullImage: File? = null
        val result = JSONObject(before.toString()).put("snapshotId", id).put("captureStartedAt", start)
            .put("coordinateSpace", "display_pixels").put("taskRunning", DeviceOperationArbiter.state()["taskRunning"])
            .put("redactionLimitations", "Masks only password nodes reported by accessibility; custom-drawn sensitive content cannot be identified automatically.")
        if (withTree) result.put("tree", tree)
        if (withImage) {
            try {
                ctx.check()
                val raw = File(ui.screenshot("debug"))
                try {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(raw.absolutePath, bounds)
                    check(bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outWidth.toLong() * bounds.outHeight <= 8_000_000) { "SCREENSHOT_PIXEL_LIMIT" }
                    val bitmap = requireNotNull(BitmapFactory.decodeFile(raw.absolutePath, BitmapFactory.Options().apply { inMutable = true })) { "SCREENSHOT_DECODE_FAILED" }
                    try {
                        val canvas = Canvas(bitmap); val paint = Paint().apply { color = Color.BLACK }
                        val coordinates = DebugCoordinateTransform(before.getInt("displayWidth"),before.getInt("displayHeight"),bitmap.width,bitmap.height)
                        val sx = coordinates.scaleX.toFloat(); val sy = coordinates.scaleY.toFloat()
                        result.put("sourceImageWidth",bitmap.width).put("sourceImageHeight",bitmap.height)
                        var masked = 0
                        for (i in 0 until sourceNodes.length()) {
                            val node = sourceNodes.getJSONObject(i)
                            if (node.optBoolean("password")) {
                                val b = node.getJSONArray("bounds_px")
                                canvas.drawRect(b.getInt(0) * sx, b.getInt(1) * sy, b.getInt(2) * sx, b.getInt(3) * sy, paint); masked++
                            }
                        }
                        fullImage = File(root, "$id.png")
                        fullImage!!.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                        var left = 0; var top = 0; var right = bitmap.width; var bottom = bitmap.height
                        if (args.has("crop")) {
                            val crop = coordinates.imageCrop(args.getJSONObject("crop"))
                            left = crop[0]; top = crop[1]; right = crop[2]; bottom = crop[3]
                        }
                        val cropped = Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
                        try {
                            val ratio = minOf(1.0, maxEdge.toDouble() / maxOf(cropped.width, cropped.height))
                            val scaled = Bitmap.createScaledBitmap(cropped, maxOf(1, (cropped.width * ratio).toInt()), maxOf(1, (cropped.height * ratio).toInt()), true)
                            try {
                                val bytes = ByteArrayOutputStream().also { check(scaled.compress(Bitmap.CompressFormat.JPEG, 85, it)) }.toByteArray()
                                check(bytes.size <= 2 * 1024 * 1024) { "SCREENSHOT_BYTE_LIMIT" }
                                result.put("imageWidth", scaled.width).put("imageHeight", scaled.height)
                                result.put("screenshot", JSONObject().put("artifactId", "screenshot").put("mimeType", "image/jpeg")
                                    .put("width", scaled.width).put("height", scaled.height).put("passwordRegionsMasked", masked)
                                    .put("crop_px", JSONArray(listOf(left / sx, top / sy, right / sx, bottom / sy)))
                                    .put("sourceCrop_px", JSONArray(listOf(left, top, right, bottom)))
                                    .put("imageToDisplayScaleX", (right - left).toDouble() / scaled.width / sx)
                                    .put("imageToDisplayScaleY", (bottom - top).toDouble() / scaled.height / sy)
                                    .put("displayOffsetX", left / sx).put("displayOffsetY", top / sy))
                                result.put("artifacts", JSONArray().put(JSONObject().put("artifactId", "screenshot").put("mimeType", "image/jpeg")
                                    .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)).put("width", scaled.width).put("height", scaled.height)))
                            } finally { if (scaled !== cropped) scaled.recycle() }
                        } finally { if (cropped !== bitmap) cropped.recycle() }
                    } finally { bitmap.recycle() }
                } finally { raw.delete() }
            } catch (error: Exception) {
                fullImage?.delete(); fullImage = null
                ctx.check()
                result.put("screenshot", JSONObject().put("status", "unavailable").put("error", (error.message ?: "SCREENSHOT_FAILED").take(200)))
            }
        }
        val after = ui.debugDisplay()
        val stable = listOf("foregroundPackage", "activeWindowId", "rotation", "displayWidth", "displayHeight", "windowSequence")
            .all { before.opt(it) == after.opt(it) }
        result.put("stable", stable).put("captureFinishedAt", System.currentTimeMillis())
        val metadata = JSONObject(result.toString()).apply { remove("artifacts") }
        snapshots[id] = Snapshot(id, fullImage, metadata, tree, System.currentTimeMillis() + 120_000)
        while (snapshots.size > 4) snapshots.remove(snapshots.keys.first())?.file?.delete()
        return result
    }

    private fun query(ctx: DeviceDebugContext, ui: UiBridge): JSONObject {
        val selector = normalizeSelector(ctx.arguments.getJSONObject("selector"))
        val packageName = selector.optString("packageName"); selector.remove("packageName")
        val timeout = ctx.arguments.optInt("timeoutMs", 0)
        require(timeout in 0..10000) { "INVALID_QUERY_TIMEOUT" }
        val until = System.currentTimeMillis() + timeout
        while (true) {
            ctx.check()
            val tree = ui.debugTree(400, 25)
            val nodes = tree.optJSONArray("nodes") ?: JSONArray(); val found = JSONArray()
            for (i in 0 until nodes.length()) {
                val node = nodes.getJSONObject(i)
                val match = JSONObject(node.toString()).put("id", node.optString("resourceId")).put("desc", node.optString("description"))
                    .put("class_name", node.optString("className"))
                if ((packageName.isEmpty() || node.optString("packageName") == packageName) && UiCommandSupport.matches(selector, match)
                    && found.toString().length + node.toString().length < 60000) found.put(node)
            }
            if (found.length() > 0 || System.currentTimeMillis() >= until) return JSONObject().put("nodes", found).put("count", found.length())
                .put("truncated", tree.optBoolean("truncated"))
            Thread.sleep(100)
        }
    }

    private fun action(ctx: DeviceDebugContext, ui: UiBridge): JSONObject {
        val args = ctx.arguments; val verb = args.getString("action")
        val display = ui.debugDisplay()
        val expected = args.optString("targetPackage")
        if (expected.isNotEmpty()) check(display.optString("foregroundPackage") == expected) { "FOREGROUND_CHANGED" }
        val snap = args.optString("snapshotId").takeIf { it.isNotEmpty() }?.let { snapshot(it) }
        if (snap != null) {
            check(snap.metadata.optBoolean("stable")) { "SNAPSHOT_UNSTABLE" }
            check(System.currentTimeMillis() - snap.metadata.getLong("captureFinishedAt") <= 15000) { "SNAPSHOT_STALE" }
            check(listOf("foregroundPackage", "activeWindowId", "rotation", "windowSequence").all { display.opt(it) == snap.metadata.opt(it) }) { "SNAPSHOT_STALE" }
        }
        var x = args.optInt("x", -1); var y = args.optInt("y", -1)
        var selector = args.optJSONObject("selector")?.let { normalizeSelector(it) }
        if (selector?.has("packageName") == true) {
            check(display.optString("foregroundPackage") == selector.optString("packageName")) { "FOREGROUND_CHANGED" }
            selector.remove("packageName")
        }
        if (args.has("nodeId")) {
            check(snap != null) { "SNAPSHOT_REQUIRED" }
            val nodes = snap.tree.getJSONArray("nodes")
            val node = (0 until nodes.length()).map { nodes.getJSONObject(it) }.firstOrNull { it.optString("nodeId") == args.getString("nodeId") }
                ?: error("NODE_UNKNOWN")
            check(node.optBoolean("visible") && node.optBoolean("enabled")) { "NODE_NOT_ACTIONABLE" }
            val b = node.getJSONArray("bounds_px"); x = (b.getInt(0) + b.getInt(2) - 1) / 2; y = (b.getInt(1) + b.getInt(3) - 1) / 2
            if (verb == "set_text") {
                check(node.optBoolean("editable") && node.optString("resourceId").isNotEmpty()) { "EDITABLE_SELECTOR_REQUIRED" }
                selector = JSONObject().put("id", node.optString("resourceId")).put("editable", true)
                check(JSONArray(ui.find_all(selector.toString())).length() == 1) { "AMBIGUOUS_EDITABLE_SELECTOR" }
            }
        }
        fun point(px: Int, py: Int) { require(px in 0 until display.getInt("displayWidth") && py in 0 until display.getInt("displayHeight")) { "INVALID_COORDINATES" } }
        val duration = args.optInt("duration", if (verb == "long_press") 600 else 300)
        require(duration in 1..10000) { "INVALID_DURATION" }
        ctx.check()
        val ok = when (verb) {
            "tap", "click", "long_press" -> if (selector != null && verb != "long_press") ui.click_center(selector.toString(), 0, 0)
                else { check(snap != null) { "SNAPSHOT_REQUIRED" }; point(x, y); if (verb == "long_press") ui.long_press(x, y, duration, 0) else ui.tap(x, y, 0) }
            "swipe" -> { check(snap != null) { "SNAPSHOT_REQUIRED" }; val x1=args.getInt("x1"); val y1=args.getInt("y1"); val x2=args.getInt("x2"); val y2=args.getInt("y2"); point(x1,y1);point(x2,y2);ui.swipe(x1,y1,x2,y2,duration,0) }
            "set_text" -> { require(args.getString("text").length <= 4000) { "TEXT_TOO_LONG" }; check(selector != null) { "SELECTOR_REQUIRED" }; ui.set_text(selector.toString(),args.getString("text"),0) }
            "back" -> { ui.back(); true }
            "home" -> { ui.home(); true }
            "scroll_up" -> ui.scroll_up(0)
            "scroll_down" -> ui.scroll_down(0)
            else -> error("UNSUPPORTED_UI_ACTION")
        }
        return JSONObject().put("action", verb).put("performed", ok).put("ok", ok).put("verificationRequired", true)
            .also { if (!ok) it.put("code", "UI_ACTION_NOT_PERFORMED") }
    }

    private fun registerTemplate(args: JSONObject): JSONObject {
        require(args.optString("mimeType") in setOf("image/png", "image/jpeg")) { "INVALID_TEMPLATE_MIME" }
        val encoded = args.getString("data"); require(encoded.length <= 44000) { "TEMPLATE_TOO_LARGE" }
        val bytes = Base64.decode(encoded, Base64.DEFAULT); require(bytes.size in 1..32768) { "TEMPLATE_TOO_LARGE" }
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(bytes,0,bytes.size,info)
        require(info.outWidth > 0 && info.outHeight > 0 && info.outWidth.toLong()*info.outHeight <= 1_000_000) { "INVALID_TEMPLATE" }
        val id = args.optString("templateId").ifEmpty { UUID.randomUUID().toString() }
        require(id.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "INVALID_TEMPLATE_ID" }
        check(templates.containsKey(id) || templates.size < 8) { "TEMPLATE_LIMIT" }
        val file = File(root,"template-${UUID.randomUUID()}.image"); file.writeBytes(bytes)
        val until = System.currentTimeMillis()+600000
        templates.put(id,Template(file,until))?.file?.delete()
        return JSONObject().put("templateId",id).put("width",info.outWidth).put("height",info.outHeight).put("expiresAt",until)
    }

    private fun normalizeSelector(input: JSONObject): JSONObject {
        val result = JSONObject()
        val aliases = mapOf("textContains" to "text_contains", "descContains" to "desc_contains", "className" to "class_name",
            "resourceId" to "id", "description" to "desc", "descriptionContains" to "desc_contains")
        for (key in input.keys()) result.put(aliases[key] ?: key, input.get(key))
        val pkg = result.opt("packageName"); result.remove("packageName")
        UiCommandSupport.selector(result.toString())
        if (pkg != null) { require(pkg is String) { "INVALID_SELECTOR_PACKAGE" }; result.put("packageName", pkg) }
        return result
    }

    private fun clean() {
        val now=System.currentTimeMillis()
        snapshots.entries.removeAll { if(it.value.until<=now) {it.value.file?.delete();true} else false }
        templates.entries.removeAll { if(it.value.until<=now) {it.value.file.delete();true} else false }
    }
    @Synchronized fun purgeExpired() = clean()
    @Synchronized override fun close() { snapshots.values.forEach { it.file?.delete() };templates.values.forEach {it.file.delete()};snapshots.clear();templates.clear() }
}
