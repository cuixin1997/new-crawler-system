package com.crawler.executor

import framework.WsServer
import org.json.JSONObject
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

object TaskStatusChannelRegression {
 @JvmStatic fun main(args: Array<String>) {
    val socket=WsServer()
    val connectionId=AtomicLong()
    val seen=CountDownLatch(1)
    val serverErrors=mutableListOf<String>()
    socket.start(0,object:WsServer.Handler {
        override fun onOpen(conn: Long, ip: String) { connectionId.set(conn) }
        override fun onClose(conn: Long) {}
        override fun onMessage(conn: Long, text: String) {
            try {
                val m=JSONObject(text)
                if(m.getString("action")=="hello") {
                    check(m.getString("channel")=="task_progress" && m.getString("name")=="fixture")
                    socket.send(conn,JSONObject().put("action","progress_welcome").put("taskId",1).put("runCount",2).put("remainingMs",1500).toString())
                } else {
                    check(m.getString("action")=="progress_reply" && m.getLong("taskId")==1L && m.getLong("runCount")==2L)
                    check(m.getString("nonce")=="a".repeat(32) && m.getLong("scrolls")==7L && m.getLong("records")==42L)
                    socket.send(conn,JSONObject().put("action","progress_ack").put("taskId",1).put("runCount",2).put("remainingMs",1500).toString())
                    seen.countDown()
                }
            }catch(e:Exception){synchronized(serverErrors){serverErrors.add(e.javaClass.simpleName)}}
        }
    })
    val portField=WsServer::class.java.getDeclaredField("serverSocket");portField.isAccessible=true
    val port=(portField.get(socket) as ServerSocket).localPort
    val state=TaskLeaseState(2)
    val observations = java.util.Collections.synchronizedList(mutableListOf<Pair<String,Long?>>())
    val connected = CountDownLatch(1)
    val channel=TaskStatusChannel("http://127.0.0.1:8080",port,CloudClient("http://127.0.0.1:1"),"fixture",1,2,state,{true},
        onStatus = { status, deadline ->
            observations.add(status to deadline)
            if (status == "connected") { connected.countDown(); error("synthetic observer failure") }
        })
    try {
        channel.start();check(channel.awaitReady(1000))
        check(connected.await(1,TimeUnit.SECONDS))
        check(observations.first() == ("connecting" to null))
        check(observations.any { it.first == "connected" && it.second != null })
        state.progress("search",7,42)
        socket.send(connectionId.get(),JSONObject().put("action","progress_query").put("taskId",1).put("runCount",2).put("nonce","a".repeat(32)).toString())
        check(seen.await(1,TimeUnit.SECONDS));check(synchronized(serverErrors){serverErrors.isEmpty()})
        socket.send(connectionId.get(),JSONObject().put("action","task_cancel").toString())
        val until=System.nanoTime()+1_000_000_000
        while(!state.expired() && System.nanoTime()<until)Thread.sleep(10)
        check(state.expired())
        println("PASS: actual Android TaskStatusChannel/WsServer handshake, progress response, ack, cancellation and observation-only connection state")
    }finally{channel.close();socket.stop()}
 }
}
