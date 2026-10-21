package com.crawler.executor

import android.content.Context
import android.content.pm.*
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

object InstalledAppsRegression {
    private var checks = 0
    private fun verify(value: Boolean, message: String) { checks++; check(value) { message } }
    private fun until(message: String, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        while (!predicate() && System.nanoTime() < deadline) Thread.sleep(10)
        verify(predicate(), message)
    }
    private fun entry(pkg: String, label: String) = ResolveInfo(ActivityInfo(pkg, ApplicationInfo(pkg, label)))
    @JvmStatic fun main(args: Array<String>) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.executor = executor
        val beats = AtomicInteger()
        val reports = AtomicInteger()
        val failFirst = AtomicBoolean(true)
        val received = AtomicReference<JSONArray?>(null)
        server.createContext("/") { exchange ->
            try {
                val service = exchange.requestURI.rawQuery.substringAfter("s=").substringBefore('&')
                val body = when (service) {
                    "Auth.Login" -> """{"ret":200,"data":{"token":"fixture-session"}}"""
                    "Task.DeviceHeartbeat" -> { beats.incrementAndGet(); """{"ret":200,"data":{"device":"phone","online":true}}""" }
                    "Device.ReportApps" -> {
                        check(exchange.requestMethod == "POST" && exchange.requestHeaders.getFirst("token") == "fixture-session")
                        val form = exchange.requestBody.readBytes().toString(Charsets.UTF_8).split('&').associate {
                            val pair=it.split('=',limit=2);URLDecoder.decode(pair[0],"UTF-8") to URLDecoder.decode(pair[1],"UTF-8")
                        }
                        check(form["device"] == "phone")
                        received.set(JSONArray(form.getValue("apps"))); reports.incrementAndGet()
                        if (failFirst.getAndSet(false)) """{"ret":500,"msg":"catalog-only failure"}"""
                        else """{"ret":200,"data":{"count":2}}"""
                    }
                    else -> error("Unexpected service")
                }.toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200,body.size.toLong());exchange.responseBody.use { it.write(body) }
            } catch (_: Exception) { exchange.close() }
        }
        server.start()
        val client=CloudClient("http://127.0.0.1:${server.address.port}")
        val block=CountDownLatch(1)
        val pm=PackageManager(listOf(entry("com.xingin.xhs","小红书\n"),entry("com.xingin.xhs","小红书"),entry("com.example.browser","浏览器")),block)
        val catalog=InstalledAppCatalog(Context(pm),client,"phone")
        val presence=DevicePresence(client,"fixture","not-live","phone",{true},{_,_->},
            onHeartbeat={catalog.schedule(it)},intervalMillis=50,timeoutMillis=1500)
        try {
            presence.start()
            verify(pm.entered.await(2,TimeUnit.SECONDS),"Online registration did not schedule application enumeration")
            until("Package manager blocked device heartbeats") { beats.get()>=4 }
            verify(presence.isOnline()&&reports.get()==0,"Catalog scanning blocked online state or reported incomplete inventory")
            block.countDown()
            until("Failed optional catalog upload was not retried") { reports.get()>=2 }
            verify(presence.isOnline(),"Optional application catalog failure marked device offline")
            val apps=received.get()!!
            verify(apps.length()==2,"Multiple launcher aliases were not deduplicated")
            verify(apps.getJSONObject(0).getString("packageName")=="com.example.browser"&&apps.getJSONObject(1).getString("label")=="小红书","Application names/Unicode/control filtering/stable sort failed")
            verify((0 until apps.length()).all{apps.getJSONObject(it).keySet()==setOf("label","packageName")},"Application report included private fields")
            val uploaded=reports.get();val heartbeats=beats.get()
            until("Online heartbeats stopped after application upload") { beats.get()>=heartbeats+4 }
            verify(reports.get()==uploaded,"Unchanged application catalog uploaded on every heartbeat")
            presence.close()
            val cancelBlock=CountDownLatch(1)
            val cancelPm=PackageManager(listOf(entry("com.example.app","Test")),cancelBlock)
            val cancelled=InstalledAppCatalog(Context(cancelPm),client,"phone")
            val second=DevicePresence(client,"fixture","not-live","phone",{true},{_,_->},
                onHeartbeat={cancelled.schedule(it)},intervalMillis=50,timeoutMillis=1500)
            try {
                second.start();verify(cancelPm.entered.await(2,TimeUnit.SECONDS),"Cancellation fixture was not reached")
                second.close();cancelBlock.countDown();Thread.sleep(200)
                verify(reports.get()==uploaded,"Stopped executor uploaded a late application inventory")
            } finally {second.close();cancelBlock.countDown()}
            println("Installed application catalog: $checks checks passed; production enumeration code + launcher stubs + real loopback HTTP")
        } finally {presence.close();block.countDown();server.stop(0);executor.shutdownNow()}
    }
}
