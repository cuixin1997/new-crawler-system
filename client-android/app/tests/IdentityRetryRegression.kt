package com.crawler.executor

import java.util.concurrent.CancellationException

object IdentityRetryRegression {
    @JvmStatic fun main(args: Array<String>) {
        var checks = 0
        fun verify(value: Boolean) { check(value); checks++ }
        var now = 0L; var attempts = 0; var waits = 0; var terminal = 0; var active = true
        fun reset() { now=0; attempts=0; waits=0; terminal=0; active=true }
        fun execute(reason: String = "ACCOUNT_UNAVAILABLE", recover: Int = 3, budget: Long = 20_000_000_000L,
                    mayWait: Boolean = true, onSleep: () -> Unit = {}): Boolean = IdentityRetry.run(
            active={active}, deadline={budget}, mayWait={mayWait}, waiting={waits++}, terminal={terminal++},
            clock={now}, sleep={now+=it*1_000_000L;onSleep()}, waitMillis=800,
            check={attempts++;if(attempts<recover)throw RequestLimitException("fixture",reason);true})
        reset(); verify(execute()); verify(attempts==3 && waits==1 && terminal==0)
        reset(); verify(execute("ACCOUNT_DETECTING")); verify(terminal==0)
        reset()
        try {execute(recover=100);error("unbounded wait")} catch(e:RequestLimitException){verify(e.reason=="ACCOUNT_UNAVAILABLE")}
        verify(now==800_000_000L && terminal==1)
        for(reason in listOf("ACCOUNT_CHANGED","ACCOUNT_SWITCHING","ACCOUNT_LOGGED_OUT","DAILY_LIMIT","COOLDOWN")) {
            reset();try{execute(reason);error("hard restriction retried")}catch(e:RequestLimitException){verify(e.reason==reason)}
            verify(attempts==1 && waits==0 && now==0L)
        }
        reset();try{execute(mayWait=false);error("main callback waited")}catch(_:RequestLimitException){verify(now==0L && terminal==0)}
        reset();try{execute(onSleep={active=false});error("cancel ignored")}catch(_:CancellationException){verify(attempts==1)}
        reset();try{execute(budget=2_000_000L);error("operation budget ignored")}catch(_:CancellationException){verify(now==2_000_000L)}
        reset();try{execute(onSleep={Thread.currentThread().interrupt()});error("interrupt ignored")}
        catch(_:CancellationException){verify(Thread.currentThread().isInterrupted)}finally{Thread.interrupted()}
        reset();try{IdentityRetry.run(active={true},deadline={Long.MAX_VALUE},clock={now},sleep={now+=1_000_000L},waitMillis=8,
            check={attempts++;throw RequestLimitException("fixture",if(attempts==1)"ACCOUNT_UNAVAILABLE" else "ACCOUNT_CHANGED")});error("account switch admitted")}
        catch(e:RequestLimitException){verify(e.reason=="ACCOUNT_CHANGED" && attempts==2)}
        for(line in listOf("[INFO] 执行开始：超时 600s", "开始任务：#1（业务 A0002，超时 600s）", "[PROGRESS] 剩余时间", "[SUCCESS] 已恢复异常后的任务"))
            verify(!ExecutorLogSeverity.isProblem(line))
        for(line in listOf("[ERROR] 执行超时", "[WARN] 正在重试", "任务结束：#1 fail", "连接超时", "连接超时 10s", "执行器已停止，任务中断"))
            verify(ExecutorLogSeverity.isProblem(line))
        println("PASS: $checks identity retry and log severity checks")
    }
}
