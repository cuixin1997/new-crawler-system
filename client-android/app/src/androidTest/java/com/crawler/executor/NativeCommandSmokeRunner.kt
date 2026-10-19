package com.crawler.executor

import android.app.Activity
import android.app.Instrumentation
import android.app.UiAutomation
import android.os.Bundle
import android.os.SystemClock
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * On-device smoke check under the executor's UID, including the real Chaquopy/BaseTask bridge.
 *
 * Build: gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
 * Run after installing both APKs and confirming that no cloud task is running:
 * adb shell am instrument -w -e targetPackage com.xingin.xhs -e requireAccessibility true \
 *   com.crawler.executor.test/com.crawler.executor.NativeCommandSmokeRunner
 *
 * Stops/reopens only the named target. Never edits settings, clears app data, or creates tasks.
 * Instrumentation can restart the executor process; its normal UI/service is restored externally.
 */
class NativeCommandSmokeRunner : Instrumentation() {
    private var options = Bundle()
    private var requireAccessibility = false
    private val checks = JSONArray()
    private val messages = JSONArray()
    private val report = JSONObject()
    private var failed = 0

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        options = arguments ?: Bundle()
        requireAccessibility = options.getString("requireAccessibility").equals("true", ignoreCase = true)
        start()
    }

    override fun onStart() {
        if (options.getString("mode") == "controls") {
            NativeControlsSmoke.run(this)
            return
        }
        val appContext = targetContext.applicationContext
        val pkg = options.getString("targetPackage") ?: "com.xingin.xhs"
        val bridge = AppCommands(appContext, { true }, { recordLog(it) }, null)
        val reportFile = File(appContext.filesDir, "native-command-smoke.json")
        var probeDir: File? = null
        var mayOpenTarget = false
        report.put("schemaVersion", 1)
            .put("targetPackage", pkg)
            .put("executorPackage", appContext.packageName)
            .put("executorUid", android.os.Process.myUid())
            .put("startedAtEpochMillis", System.currentTimeMillis())
            .put("accessibilityConnectedAtStart", AccessibilityBridge.instance() != null)
            .put("requireAccessibility", requireAccessibility)
            .put("checks", checks)
            .put("logs", messages)
        try {
            RootMode.awaitReady(appContext)
            // Instrumentation's automation connection must not suppress the bridge being tested.
            val automation = getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            report.put("uiAutomationFlags", UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                .put("uiAutomationConnected", automation != null)
            checkResult("runner.uiAutomationConnected", automation != null)
            val bindStarted = SystemClock.elapsedRealtime()
            while (AccessibilityBridge.instance() == null && SystemClock.elapsedRealtime() - bindStarted < 10_000L) {
                Thread.sleep(100L)
            }
            val accessibilityConnected = AccessibilityBridge.instance() != null
            report.put("accessibilityBindWaitMillis", SystemClock.elapsedRealtime() - bindStarted)
                .put("accessibilityConnectedAfterWait", accessibilityConnected)
            if (requireAccessibility) checkResult("runner.accessibilityConnected", accessibilityConnected)

            require(PACKAGE.matches(pkg)) { "targetPackage must be a valid package name" }
            require(pkg != appContext.packageName && pkg != "com.crawler.executor.hook") {
                "The executor and its companion module cannot be smoke-test targets"
            }
            checkResult("native.isInstalled", bridge.isInstalled(pkg))
            val info = JSONObject(bridge.appInfo(pkg))
            report.put("nativeInfo", info)
            checkResult("native.info", info.optBoolean("ok") && info.optBoolean("installed"))
            require(info.optBoolean("installed") && info.optBoolean("launchable")
                && !info.optBoolean("systemApp") && !info.optBoolean("updatedSystemApp")) {
                "Target must be an installed, launchable, non-system app"
            }
            mayOpenTarget = true
            var rejectedInvalid = false
            try {
                bridge.stopApp("invalid.package;command", 1)
            } catch (_: IllegalArgumentException) {
                rejectedInvalid = true
            }
            checkResult("native.invalidPackageRejected", rejectedInvalid)
            val selfStop = JSONObject(bridge.stopApp(appContext.packageName, 1))
            checkResult("native.selfStopRejected",
                !selfStop.optBoolean("ok") && selfStop.optString("code") == "PROTECTED_APP", selfStop)
            val connectedBeforeQuery = AccessibilityBridge.instance() != null
            val foreground = bridge.foregroundPackage()
            val connectedAfterQuery = AccessibilityBridge.instance() != null
            report.put("nativeForeground", foreground)
            if (!connectedBeforeQuery && !connectedAfterQuery) {
                checkResult("native.noAccessibilityMeansUnknownForeground", foreground.isEmpty())
            }

            Capability.init(appContext)
            PyRunner.init(appContext)
            check(!PyRunner.isBusy()) { "Python is already running; smoke check cannot continue" }
            probeDir = File(appContext.cacheDir, "native-command-smoke-${UUID.randomUUID()}")
            check(probeDir.mkdir()) { "Cannot create isolated smoke script directory" }
            File(probeDir, "native_commands_probe.py").writeText(PROBE, Charsets.UTF_8)
            val context = RunContext(
                taskId = 0,
                bizCode = "native_builtin_probe",
                paramsJson = JSONObject().put("package", pkg).toString(),
                timeoutSeconds = 120,
                capabilities = emptySet(),
                onLog = { recordLog(it) },
                onSpawn = { _, _, _, _ -> error("Smoke script must never create cloud tasks") },
            )
            val python = PyRunner.runTask(probeDir, probeDir, "native_commands_probe.py", context, 120)
            report.put("python", python)
            checkResult("python.taskCompleted", python.optBoolean("ok"))
            val result = python.optJSONObject("result")
            if (result == null) {
                checkResult("python.resultObject", false)
            } else {
                checkResult("python.isInstalled", result.optBoolean("installed"))
                val pythonInfo = result.optJSONObject("info")
                checkResult("python.info", pythonInfo?.optBoolean("installed") == true)
                checkResult("python.cachedFacade", result.optBoolean("cachedFacade"))
                checkResult("python.foregroundType", result.opt("foreground") is String)
                checkResult("python.waitForegroundType", result.opt("waitForeground") is Boolean)
                val opened = result.optJSONObject("open")
                validateOpen("python.open", opened)
                if (opened?.optBoolean("foregroundConfirmed") == true) {
                    checkResult("python.foregroundEvidence", result.optString("foreground") == pkg
                        && result.optBoolean("waitForeground"))
                }
                val stopped = result.optJSONObject("stop")
                checkResult("python.stop", stopped?.optBoolean("ok") == true
                    && stopped.optBoolean("stoppedConfirmed")
                    && stopped.optString("evidence") == "packageStoppedFlag", stopped)
                val restarted = result.optJSONObject("restart")
                validateOpen("python.restart", restarted)
                checkResult("python.restartStopEvidence", restarted?.optBoolean("stoppedConfirmed") == true
                    && restarted.optString("stopEvidence") == "packageStoppedFlag")
                validateOpen("python.restore", result.optJSONObject("restore"))
            }
        } catch (failure: Throwable) {
            checkResult("runner.exception", false, JSONObject()
                .put("type", failure.javaClass.simpleName)
                .put("message", failure.message.orEmpty().take(1200)))
        } finally {
            // Independent of a task's expired guard; leave the target open even after a failed probe.
            if (mayOpenTarget) {
                try {
                    val restored = JSONObject(bridge.openApp(pkg, 15))
                    report.put("finalRestore", restored)
                    validateOpen("native.finalRestore", restored)
                } catch (failure: Throwable) {
                    checkResult("native.finalRestore", false, JSONObject()
                        .put("type", failure.javaClass.simpleName)
                        .put("message", failure.message.orEmpty().take(500)))
                }
            }
            // No recursive deletion: remove only this runner's script and its Python bytecode.
            probeDir?.let { dir ->
                if (!PyRunner.isBusy()) {
                    val scriptRemoved = File(dir, "native_commands_probe.py").let { !it.exists() || it.delete() }
                    val bytecodeDir = File(dir, "__pycache__")
                    bytecodeDir.listFiles()?.filter {
                        it.isFile && it.name.matches(Regex("native_commands_probe\\.cpython-[0-9]+\\.pyc"))
                    }?.forEach { it.delete() }
                    if (bytecodeDir.exists()) bytecodeDir.delete()
                    val directoryRemoved = dir.delete()
                    report.put("temporaryScriptRemoved", scriptRemoved)
                        .put("temporaryDirectoryRemoved", directoryRemoved)
                    checkResult("runner.temporaryCleanup", scriptRemoved && directoryRemoved)
                } else {
                    report.put("temporaryScriptRemoved", false)
                        .put("temporaryCleanupDeferred", "Python has not exited")
                    checkResult("python.workerExited", false)
                }
            }
            report.put("accessibilityConnectedAtEnd", AccessibilityBridge.instance() != null)
                .put("finishedAtEpochMillis", System.currentTimeMillis())
                .put("failedChecks", failed)
                .put("passed", failed == 0)
            var saved = false
            try {
                val atomic = AtomicFile(reportFile)
                val output = atomic.startWrite()
                try {
                    output.write(report.toString(2).toByteArray(Charsets.UTF_8))
                    atomic.finishWrite(output)
                    saved = true
                } catch (failure: Throwable) {
                    atomic.failWrite(output)
                    throw failure
                }
            } catch (_: Throwable) {
                failed++
            }
            finish(if (failed == 0 && saved) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply {
                    putBoolean("passed", failed == 0 && saved)
                    putInt("failedChecks", failed)
                    putString("reportFile", if (saved) reportFile.absolutePath else "report write failed")
                    putString("stream", "Native commands smoke: ${if (failed == 0 && saved) "PASS" else "FAIL"}; " +
                        "$failed failed checks. Target: $pkg. Report: ${reportFile.absolutePath}\n")
                })
        }
    }

    private fun validateOpen(name: String, result: JSONObject?) {
        checkResult(name, result?.optBoolean("ok") == true
            && result.optBoolean("requestAccepted")
            && (!requireAccessibility || result.optBoolean("foregroundConfirmed")), result)
        if (result == null) return
        val code = result.optString("code")
        checkResult("$name.confirmationMeaning",
            (!result.optBoolean("foregroundConfirmed") || result.optBoolean("requestAccepted"))
                && (code != "REQUESTED" || !result.optBoolean("foregroundConfirmed"))
                && (code != "OPENED" || result.optBoolean("foregroundConfirmed")))
        if (options.getString("requireRootLaunch").equals("true", ignoreCase = true)) {
            checkResult("$name.rootLaunch", result.optString("launchMethod") == "ROOT"
                && !result.has("rootFallbackReason"))
        }
    }

    private fun checkResult(name: String, passed: Boolean, details: JSONObject? = null) {
        if (!passed) failed++
        checks.put(JSONObject().put("name", name).put("passed", passed).apply {
            if (details != null) put("details", details)
        })
    }

    @Synchronized
    private fun recordLog(line: String) {
        if (messages.length() < 100) messages.put(line.take(400))
    }

    companion object {
        private val PACKAGE = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")
        private val PROBE = """
            from base_task import BaseTask

            class NativeBuiltinProbe(BaseTask):
                def run(self):
                    pkg = self.params["package"]
                    app = self.app
                    result = {"cachedFacade": self.app is app}

                    def capture(name, action):
                        try:
                            result[name] = action()
                        except Exception as error:
                            result[name] = {"error": type(error).__name__ + ": " + str(error)[:800]}

                    try:
                        capture("installed", lambda: bool(app.is_installed(pkg)))
                        capture("info", lambda: app.info(pkg))
                        capture("open", lambda: app.open(pkg, timeout=15))
                        capture("foreground", lambda: str(app.foreground_package()))
                        capture("waitForeground", lambda: bool(app.wait_foreground(pkg, timeout=5)))
                        capture("stop", lambda: app.stop(pkg, timeout=10))
                        capture("restart", lambda: app.restart(pkg, timeout=20))
                    finally:
                        capture("restore", lambda: app.open(pkg, timeout=15))
                    return result

            TaskClass = NativeBuiltinProbe
        """.trimIndent()
    }
}
