package com.crawler.executor

import android.app.Activity
import android.app.Instrumentation
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

object NativeControlsSmoke {
    fun run(runner: Instrumentation) {
        val app = runner.targetContext.applicationContext
        val report = JSONObject().put("started", System.currentTimeMillis())
        val checks = JSONArray()
        val logs = JSONArray()
        var directory: File? = null
        var failed = 0
        fun check(name: String, success: Boolean) {
            checks.put(JSONObject().put("name", name).put("passed", success))
            if (!success) failed++
        }
        try {
            runner.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            val stop = SystemClock.elapsedRealtime() + 10_000
            while (AccessibilityBridge.instance() == null && SystemClock.elapsedRealtime() < stop) Thread.sleep(100)
            check("accessibility.connected", AccessibilityBridge.instance() != null)
            require(AccessibilityBridge.instance() != null) { "Restore the pre-existing accessibility binding first" }
            val ui = UiBridge(app)
            app.startActivity(Intent().setClassName(app.packageName,
                "com.crawler.executor.NativeControlsFixtureActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val buttonSelector = JSONObject().put("desc", "fixture-button").toString()
            val button = ui.wait_for(buttonSelector, 10)?.let { JSONObject(it) }
            require(button != null) { "Test fixture button did not appear" }
            Thread.sleep(500)
            val screenshot = File(ui.screenshot("controls-fixture"))
            directory = File(app.cacheDir, "native-controls-${UUID.randomUUID()}").apply { require(mkdir()) }
            try {
                val bitmap = BitmapFactory.decodeFile(screenshot.absolutePath)
                require(bitmap != null) { "Fixture screenshot could not be decoded" }
                try {
                    val bounds = button.getJSONObject("bounds")
                    val left = bounds.getInt("left") + 8; val top = bounds.getInt("top") + 8
                    val width = bounds.getInt("right") - left - 8
                    val height = bounds.getInt("bottom") - top - 8
                    val crop = Bitmap.createBitmap(bitmap, left, top, width, height)
                    try { File(directory, "button.png").outputStream().use { crop.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                    finally { crop.recycle() }
                } finally { bitmap.recycle() }
            } finally { screenshot.delete() }
            File(directory, "button.json").writeText(JSONObject().put("image_base64",
                android.util.Base64.encodeToString(File(directory, "button.png").readBytes(), android.util.Base64.NO_WRAP)).toString())
            File(directory, "controls_probe.py").writeText(PROBE, Charsets.UTF_8)
            Capability.init(app)
            PyRunner.init(app)
            val ctx = RunContext(0, "native_controls_probe", "{}", 180, setOf("accessibility", "hook"),
                { if (logs.length() < 50) logs.put(it.take(500)) }, { _, _, _, _ -> error("No cloud tasks in this probe") })
            HookReceiver.start()
            val result = PyRunner.runTask(directory, directory, "controls_probe.py", ctx, 180)
            report.put("python", result)
            check("python.completed", result.optBoolean("ok"))
            val detail = result.optJSONObject("result")
            if (detail != null) {
                val iterator = detail.keys()
                while (iterator.hasNext()) {
                    val key = iterator.next()
                    if (detail.opt(key) is Boolean) check("python.$key", detail.getBoolean(key))
                }
            }
            var cancelled = false
            try { ctx.sleepSeconds(.1) } catch (_: Throwable) { cancelled = true }
            check("expired.sleepRejected", cancelled)
            var staleUi = false
            try { UiBridge(app, null, { !ctx.timeoutReached() }).tap(10, 10, 0) }
            catch (_: java.util.concurrent.CancellationException) { staleUi = true }
            check("expired.uiRejected", staleUi)
        } catch (failure: Throwable) {
            failed++
            report.put("exception", failure.javaClass.simpleName + ": " + failure.message.orEmpty().take(1800))
        } finally {
            // Delete only known files from our UUID directory; never recurse over a computed path.
            if (!PyRunner.isBusy()) directory?.let { dir ->
                File(dir, "button.png").delete(); File(dir, "button.json").delete(); File(dir, "controls_probe.py").delete()
                val templates = File(dir, ".vision-templates")
                templates.listFiles()?.filter { it.name.matches(Regex("[0-9a-f]{64}\\.png")) }?.forEach { it.delete() }
                templates.delete()
                val bytecode = File(dir, "__pycache__")
                bytecode.listFiles()?.filter { it.name.matches(Regex("controls_probe\\.cpython-[0-9]+\\.pyc")) }
                    ?.forEach { it.delete() }
                bytecode.delete(); dir.delete()
            }
            report.put("checks", checks).put("logs", logs).put("failedChecks", failed)
                .put("passed", failed == 0).put("finished", System.currentTimeMillis())
            File(app.filesDir, "native-controls-smoke.json").writeText(report.toString(2), Charsets.UTF_8)
            runner.finish(if (failed == 0) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
                putString("stream", "Native controls smoke: ${if (failed == 0) "PASS" else "FAIL"}; $failed failed checks.\n")
            })
        }
    }

    private val PROBE = """
        import json
        from base_task import BaseTask

        class ControlsProbe(BaseTask):
            def run(self):
                ui = self.ui
                result = {}
                button = {"desc": "fixture-button"}
                node = ui.wait_for(button, timeout=5)
                result["selector"] = bool(node and ui.find_all(button))
                result["textInput"] = ui.set_text({"editable": True}, "输入验证")
                result["inputObserved"] = bool(ui.wait_for({"text": "输入验证", "editable": True}, timeout=3))
                result["gestureClick"] = ui.click_center(button, jitter_px=3)
                state = ui.wait_for({"desc": "touch-status", "text_contains": "downs"}, timeout=3)
                touch = json.loads(state["text"].split(":", 1)[1])
                result["rawTouchReceived"] = touch["downs"] == 1 and touch["taps"] == 1
                rect = node["bounds"]
                x = (rect["left"] + rect["right"] - 1) // 2
                y = (rect["top"] + rect["bottom"] - 1) // 2
                result["clickOffsetBounded"] = abs(touch["x"] - x) <= 3 and abs(touch["y"] - y) <= 3
                result["longPress"] = ui.long_press(x, y, duration_ms=650, jitter_px=3)
                state = ui.wait_for({"desc": "touch-status", "text_contains": '"longs":1'}, timeout=3)
                touch = json.loads(state["text"].split(":", 1)[1])
                result["rawLongPressReceived"] = touch["longs"] == 1 and touch["duration"] >= 500
                area = ui.find_all({"desc": "fixture-swipe"})[0]["bounds"]
                sx = (area["left"] + area["right"]) // 2
                sy = area["bottom"] - 45
                ey = area["top"] + 45
                result["swipe"] = ui.swipe(sx, sy, sx, ey, duration_ms=400, jitter_px=3)
                state = ui.wait_for({"desc": "swipe-status", "text_contains": "moves"}, timeout=3)
                swipe = json.loads(state["text"].split(":", 1)[1])
                result["rawSwipeReceived"] = swipe["moves"] > 2 and swipe["startY"] > swipe["endY"]
                result["swipeOffsetBounded"] = abs(swipe["startX"]-sx) <= 3 and abs(swipe["endX"]-sx) <= 3 and abs(swipe["startY"]-sy) <= 3 and abs(swipe["endY"]-ey) <= 3
                self.sleep(.5)
                hit = self.vision.find_image("button.png", threshold=.97)
                result["templateMatched"] = bool(hit and hit["score"] >= .97)
                result["imageClick"] = self.vision.click_image("button.json", threshold=.97)
                ocr = self.vision.ocr()
                result["ocrChinese"] = "中文" in ocr["text"] or "触屏" in ocr["text"]
                result["ocrLatin"] = "SWIPE" in ocr["text"].upper()
                found = self.vision.find_text("中文", contains=True)
                result["findText"] = bool(found and found["bounds"]["right"] > found["bounds"]["left"])
                result["ocrClick"] = self.vision.click_text("触屏", contains=True)
                state = ui.wait_for({"desc": "touch-status", "text_contains": '"taps":3'}, timeout=3)
                result["visionClicksReceived"] = bool(state)
                result["hookPollEmpty"] = self.hook.poll("invalid.example", "/none", timeout=0) is None
                self.sleep(.01)
                result["sleep"] = True
                return result

        TaskClass = ControlsProbe
    """.trimIndent()
}
