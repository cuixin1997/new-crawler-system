package com.crawler.executor

import android.content.Context
import android.content.Intent
import android.os.Handler
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private fun requireThat(condition: Boolean, message: String) = check(condition) { message }
private fun noStart() = requireThat(TaskLoopService.starts.get() == 0, "Service unexpectedly started")
private fun completedStart() {
    Handler.runNext()
    requireThat(TaskLoopService.starts.get() == 1, "Expected exactly one service start")
    requireThat(ExecutorState.ui.value.running && !ExecutorState.ui.value.preparing,
        "Startup did not hand off to the service")
}
private fun holdRoot() {
    RootAccessibility.release = CountDownLatch(1)
    RootAccessibility.ignoreInterrupt = true
}
private fun awaitRoot() = requireThat(RootAccessibility.entered.await(3, TimeUnit.SECONDS), "ROOT never began")

/** Each scenario is launched in a fresh JVM, matching a fresh Android application process. */
fun main(args: Array<String>) {
    val app = Context()
    when (val scenario = args.single()) {
        "missing-config" -> {
            Config.current = Config(serverUrl = "", username = "", taskIds = "not-an-id")
            ExecutorStartup.onAppOpened(app)
            noStart()
            requireThat(RootAccessibility.calls.get() == 0 && !ExecutorState.ui.value.preparing,
                "Incomplete configuration must not request ROOT")
            requireThat(ExecutorState.ui.value.status.contains("服务器"), "Missing configuration is not visible")
            Config.current = Config()
            ExecutorStartup.onConfigSaved(app)
            completedStart()
        }
        "auto-off" -> {
            Config.current = Config(autoStartOnOpen = false)
            ExecutorStartup.onAppOpened(app)
            ExecutorStartup.onConfigSaved(app)
            noStart()
            requireThat(RootAccessibility.calls.get() == 0, "Disabled automatic startup requested ROOT")
            requireThat(ExecutorStartup.requestStart(app), "Automatic startup switch blocked an explicit start")
            completedStart()
        }
        "success" -> {
            holdRoot()
            ExecutorStartup.onAppOpened(app)
            awaitRoot()
            requireThat(ExecutorState.ui.value.preparing, "Preparation is not visible")
            requireThat(!ExecutorStartup.requestStart(app), "Duplicate start was accepted during ROOT preparation")
            requireThat(!ExecutorStartup.enableRootOnly(app), "ROOT button started a concurrent preparation")
            RootAccessibility.release!!.countDown()
            completedStart()
            requireThat(RootAccessibility.calls.get() == 1, "ROOT preparation ran more than once")
            requireThat(ExecutorState.ui.value.rootResult?.connected == true, "ROOT result was not exposed")
            requireThat(!ExecutorStartup.requestStart(app), "Running service accepted another startup")
        }
        "root-failure" -> {
            RootAccessibility.result = RootAccessibility.Result(false, "ROOT 被拒绝")
            ExecutorStartup.onAppOpened(app)
            Handler.runNext()
            noStart()
            requireThat(!ExecutorState.ui.value.preparing && !ExecutorState.ui.value.running,
                "Failed preparation left the executor busy")
            requireThat(ExecutorState.ui.value.status.contains("ROOT 被拒绝"), "ROOT failure is not visible")
            RootAccessibility.result = RootAccessibility.Result(true, "已连接")
            requireThat(ExecutorStartup.requestStart(app), "Explicit retry was not accepted after failure")
            completedStart()
        }
        "cancel-late" -> {
            holdRoot()
            ExecutorStartup.onAppOpened(app)
            awaitRoot()
            ExecutorStartup.stop(app)
            requireThat(ExecutorState.ui.value.preparing, "Cancelled ROOT must remain busy until worker exits")
            requireThat(!ExecutorStartup.requestStart(app), "New preparation overlapped an uncancelled ROOT worker")
            RootAccessibility.release!!.countDown()
            Handler.runNext()
            noStart()
            requireThat(!ExecutorState.ui.value.preparing && !ExecutorState.ui.value.running,
                "Late ROOT result revived the stopped executor")
            ExecutorStartup.onAppOpened(app)
            noStart()
            requireThat(ExecutorStartup.requestStart(app), "Manual start did not recover after cancellation")
            completedStart()
        }
        "cancel-queued" -> {
            ExecutorStartup.onAppOpened(app)
            Handler.awaitQueued()
            ExecutorStartup.stop(app)
            Handler.runNext()
            noStart()
            requireThat(!ExecutorState.ui.value.preparing, "Queued cancellation did not finish")
        }
        "activity-recreation" -> {
            ExecutorStartup.onAppOpened(app)
            completedStart()
            ExecutorStartup.stop(app)
            repeat(5) { ExecutorStartup.onAppOpened(app) }
            requireThat(TaskLoopService.starts.get() == 1 && RootAccessibility.calls.get() == 1,
                "Activity recreation restarted an executor the user stopped")
        }
        "root-only" -> {
            TaskLoopService.running = true
            ExecutorState.update { it.copy(running = true, status = "任务 #633 执行中") }
            val callbackThread = Thread.currentThread()
            var callbackReceived = false
            requireThat(ExecutorStartup.enableRootOnly(app) {
                requireThat(Thread.currentThread() === callbackThread, "ROOT callback did not run on the main queue")
                callbackReceived = it.connected
            }, "Manual ROOT recovery was refused")
            requireThat(ExecutorState.ui.value.status == "任务 #633 执行中", "ROOT preparation overwrote running task status")
            Handler.runNext()
            noStart()
            requireThat(callbackReceived && !ExecutorState.ui.value.preparing, "ROOT-only completion was not delivered")
            requireThat(ExecutorState.ui.value.status == "任务 #633 执行中", "ROOT completion overwrote running task status")
        }
        "http-mode" -> {
            Config.current = Config(autoRootAccessibility = false)
            ExecutorStartup.onAppOpened(app)
            completedStart()
            requireThat(RootAccessibility.calls.get() == 0, "HTTP-only startup requested ROOT")
        }
        "manual-http" -> {
            Config.current = Config(autoStartOnOpen = false)
            ExecutorStartup.onAppOpened(app)
            requireThat(ExecutorStartup.requestStart(app, prepareAccessibility = false), "Manual HTTP start was refused")
            completedStart()
            requireThat(RootAccessibility.calls.get() == 0, "Manual HTTP startup requested ROOT")
        }
        "start-failure" -> {
            TaskLoopService.rejectStart = true
            ExecutorStartup.onAppOpened(app)
            Handler.runNext()
            noStart()
            requireThat(!ExecutorState.ui.value.running && !ExecutorState.ui.value.preparing,
                "Rejected foreground service left a false running status")
            requireThat(ExecutorState.ui.value.status.contains("无法启动"), "System start rejection is not visible")
        }
        "root-exception" -> {
            RootAccessibility.throwFailure = true
            ExecutorStartup.onAppOpened(app)
            Handler.runNext()
            noStart()
            requireThat(!ExecutorState.ui.value.preparing && ExecutorState.ui.value.rootResult?.connected == false,
                "Unexpected ROOT failure did not release preparation state")
        }
        "boot-off" -> {
            Config.current = Config(autoStartOnBoot = false)
            BootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
            requireThat(TaskLoopService.bootStarts.get() == 0, "Disabled boot startup dispatched a service")
            requireThat(RootAccessibility.calls.get() == 0, "Disabled boot startup requested ROOT")
            noStart()
        }
        "boot-missing-config" -> {
            Config.current = Config(serverUrl = "", username = "", taskIds = "invalid")
            BootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
            requireThat(TaskLoopService.bootStarts.get() == 0, "Incomplete boot configuration dispatched a service")
            requireThat(ExecutorState.ui.value.status.contains("配置") ||
                ExecutorState.ui.value.status.contains("服务器"), "Missing boot configuration is not visible")
            noStart()
        }
        "boot-success" -> {
            Config.current = Config(autoStartOnOpen = false, autoStartOnBoot = true)
            BootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
            requireThat(TaskLoopService.bootStarts.get() == 1, "Boot startup incorrectly depended on opening the APP")
            requireThat(RootAccessibility.calls.get() == 0, "Broadcast receiver blocked on ROOT instead of handing off")
            noStart()
        }
        "boot-irrelevant-action" -> {
            val receiver = BootReceiver()
            receiver.onReceive(app, null)
            receiver.onReceive(app, Intent(null))
            receiver.onReceive(app, Intent("unrelated.broadcast"))
            requireThat(TaskLoopService.bootStarts.get() == 0, "Unrelated broadcast triggered boot startup")
            requireThat(RootAccessibility.calls.get() == 0, "Unrelated broadcast requested ROOT")
            noStart()
        }
        else -> error("Unknown scenario: $scenario")
    }
    println("PASS: ${args.single()}")
}
