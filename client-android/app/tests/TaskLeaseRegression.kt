package com.crawler.executor

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

object TaskLeaseRegression {
 @JvmStatic fun main(args: Array<String>) {
    var now=0L
    val lease=TaskLeaseState(600) { now }
    lease.progress("search",2,10)
    lease.uploaded("one");lease.uploaded("one");lease.detail()
    check(lease.snapshot().getLong("uploads")==1L)
    check(lease.snapshot().getLong("details")==1L)
    lease.progress("search",1,4)
    check(lease.snapshot().getLong("scrolls")==2L && lease.snapshot().getLong("records")==10L)
    lease.acknowledge(60_000,true);check(lease.ready())
    try { lease.acknowledge(60_001);error("Invalid silence window accepted") } catch (_: IllegalArgumentException) {}
    now=50_000_000_000;lease.progress("search",3,20)
    check(lease.remainingMillis()==10_000L) // Local work cannot renew authority.
    lease.acknowledge(60_000);check(lease.remainingMillis()==60_000L)
    now=111_000_000_000;check(lease.expired());lease.acknowledge(60_000);check(lease.expired())
    val cancelled=TaskLeaseState(600);cancelled.acknowledge(60_000,true);cancelled.cancel();check(cancelled.expired())
    var renewNow=0L;val beyondOriginal=TaskLeaseState(1){renewNow}
    beyondOriginal.acknowledge(500,true);renewNow=400_000_000;beyondOriginal.acknowledge(500)
    renewNow=800_000_000;beyondOriginal.acknowledge(500);renewNow=1_100_000_000
    check(!beyondOriginal.expired()) // Still executing after the initial one-second total budget.
    val finishing=TaskLeaseState(600);finishing.finish();finishing.cancel();check(!finishing.expired())
    val guardDeadline=longArrayOf(System.nanoTime()+20_000_000)
    val guard=TaskCallGuard({true},guardDeadline[0],{guardDeadline[0]})
    guardDeadline[0]=System.nanoTime()+2_000_000_000;check(guard.remainingMillis()>1000)
    val deadline=AtomicLong(System.nanoTime()+100_000_000)
    val result=CompletableFuture<String>()
    val worker=Thread { Thread.sleep(20);deadline.set(System.nanoTime()+1_000_000_000);Thread.sleep(150);result.complete("continued") }
    worker.start()
    check(TaskAwait.await(result,100,{},remainingMillis={((deadline.get()-System.nanoTime())/1_000_000).coerceAtLeast(0)})=="continued")
    worker.join()
    try{TaskAwait.await(CompletableFuture<String>(),600_000,{},remainingMillis={0L});error("Expired lease waited") }catch(_:TimeoutException){}
    check(TaskAwait.await(CompletableFuture.completedFuture("fast-result"),600_000,{},remainingMillis={0L})=="fast-result")
    println("PASS: lease counters, duplicate upload, server-only renewal, no revival, dynamic guard/wait, cancellation")
 }
}
