package com.crawler.executor

import framework.WsServer
import org.json.JSONObject
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Real production WS/HTTP loopback; no database, phone or account data. */
object DeviceControlRegression {
    @JvmStatic fun main(args: Array<String>) {
        val geometry=DebugCoordinateTransform(1000,2000,500,1000)
        check(geometry.imageCrop(JSONObject().put("left",100).put("top",200).put("right",301).put("bottom",601)).contentEquals(intArrayOf(50,100,151,301)))
        val nested=JSONObject("""{"width":500,"height":1000,"x":100,"y":200,"bounds":{"left":1,"top":2,"right":4,"bottom":5},"blocks":[{"lines":[{"elements":[{"bounds":{"left":10,"top":20,"right":15,"bottom":25}}]}]}]}""")
        geometry.visionToDisplay(nested)
        check(nested.getInt("width")==1000&&nested.getInt("height")==2000&&nested.getInt("x")==200&&nested.getInt("y")==400)
        check(nested.getJSONObject("bounds").getInt("right")==8)
        check(nested.getJSONArray("blocks").getJSONObject(0).getJSONArray("lines").getJSONObject(0).getJSONArray("elements").getJSONObject(0).getJSONObject("bounds").getInt("bottom")==50)
        check(runCatching{geometry.imageCrop(JSONObject().put("left",-1).put("top",0).put("right",10).put("bottom",10))}.isFailure)
        check(geometry.imageRegion(null)==null)
        val anisotropic=DebugCoordinateTransform(1000,2000,2000,1000)
        val region=JSONObject(anisotropic.imageRegion(JSONObject().put("left",101).put("top",203).put("right",301).put("bottom",601))!!)
        check(region.getInt("left")==202&&region.getInt("top")==101&&region.getInt("right")==602&&region.getInt("bottom")==301)
        check(runCatching {geometry.imageRegion(JSONObject().put("left",0).put("top",0).put("right",1001).put("bottom",10))}.isFailure)
        check(runCatching {geometry.imageRegion(JSONObject().put("left",10).put("top",0).put("right",10).put("bottom",10))}.isFailure)
        val localized=anisotropic.visionToDisplay(JSONObject("""{"x":400,"y":200,"bounds":{"left":202,"top":101,"right":602,"bottom":301}}"""))
        check(localized.getInt("x")==200&&localized.getInt("y")==400&&localized.getJSONObject("bounds").getInt("top")==202)
        val lease = "fixture_lease_" + "a".repeat(24)
        DeviceOperationArbiter.disconnect()
        val owner = checkNotNull(DeviceOperationArbiter.beginTask())
        DeviceOperationArbiter.taskStarted(owner, 9, 2)
        check(runCatching { DeviceOperationArbiter.acquire(lease, System.currentTimeMillis()+10000) }.isFailure)
        DeviceOperationArbiter.endTask(owner)
        DeviceOperationArbiter.acquire(lease, System.currentTimeMillis()+10000)
        val permit = DeviceOperationArbiter.beginWrite(lease)
        DeviceOperationArbiter.disconnect()
        check(!DeviceOperationArbiter.valid(lease) && DeviceOperationArbiter.beginTask() == null)
        permit.close(); permit.close()
        val after = checkNotNull(DeviceOperationArbiter.beginTask()); DeviceOperationArbiter.endTask(after)
        repeat(100) {
            val start = CountDownLatch(1); val won = AtomicInteger(); var task: Any?=null
            val a=Thread {start.await();task=DeviceOperationArbiter.beginTask();if(task!=null)won.incrementAndGet()}
            val b=Thread {start.await();if(runCatching {DeviceOperationArbiter.acquire(lease,System.currentTimeMillis()+10000)}.isSuccess)won.incrementAndGet()}
            a.start();b.start();start.countDown();a.join();b.join();check(won.get()==1)
            task?.let {DeviceOperationArbiter.endTask(it)};DeviceOperationArbiter.disconnect()
        }
        val logins=AtomicInteger(); val uploads=CountDownLatch(1)
        val http=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        http.createContext("/") { exchange ->
            val service=exchange.requestURI.rawQuery.substringAfter("s=")
            val body=exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val params=body.split('&').filter {it.isNotEmpty()}.associate {val p=it.split('=',limit=2);URLDecoder.decode(p[0],"UTF-8") to URLDecoder.decode(p[1],"UTF-8")}
            if(service=="Auth.Login")logins.incrementAndGet()
            else if(service=="DeviceDebug.Upload") {
                check(exchange.requestMethod=="POST" && exchange.requestHeaders.getFirst("token")=="synthetic-session")
                check(params["device"]=="fixture" && params["uploadToken"]=="fixture-upload")
                val result=JSONObject(params.getValue("result"));check(result.getBoolean("ok") && result.getJSONObject("data").getString("large").length==100000)
                uploads.countDown()
            }
            val bytes=(if(service=="Auth.Login") """{"ret":200,"data":{"token":"synthetic-session"}}""" else """{"ret":200,"data":{"accepted":true}}""").toByteArray()
            exchange.sendResponseHeaders(200,bytes.size.toLong());exchange.responseBody.use{it.write(bytes)}
        }
        http.start()
        val client=CloudClient("http://127.0.0.1:${http.address.port}")
        val loginThreads=(0 until 8).map {Thread {client.login("fixture","synthetic")}.also {it.start()}}
        loginThreads.forEach {it.join()};check(logins.get()==1)
        val socket=WsServer();val connection=AtomicLong();val welcomes=AtomicInteger();val results=AtomicInteger()
        socket.start(0,object:WsServer.Handler {
            override fun onOpen(conn:Long,ip:String){connection.set(conn)}
            override fun onClose(conn:Long){}
            override fun onMessage(conn:Long,text:String){
                val m=JSONObject(text)
                when(m.optString("action")) {
                    "hello"->{check(m.getString("channel")=="device_control" && m.getInt("protocolVersion")==1)
                        val epoch="epoch-${welcomes.incrementAndGet()}"
                        socket.send(conn,JSONObject().put("action","control_welcome").put("protocolVersion",1).put("connectionEpoch",epoch).put("deviceId",3).toString())}
                    "control_result"->results.incrementAndGet()
                }
            }
        })
        val portField=WsServer::class.java.getDeclaredField("serverSocket");portField.isAccessible=true
        val port=(portField.get(socket) as ServerSocket).localPort
        val live=AtomicBoolean(true);val executed=AtomicInteger()
        val channel=DeviceControlChannel("http://127.0.0.1",port,client,"fixture",{live.get()},{JSONObject(DeviceOperationArbiter.state())},{JSONObject()},{ctx->
            executed.incrementAndGet();ctx.check()
            if(ctx.operation=="find_image") {
                val received=ctx.arguments.getJSONObject("region")
                val nativeRegion=JSONObject(anisotropic.imageRegion(received)!!)
                check(nativeRegion.getInt("left")==202&&nativeRegion.getInt("top")==101&&nativeRegion.getInt("bottom")==301)
                JSONObject().put("found",false).put("region",received)
            } else if(ctx.operation=="large")JSONObject().put("large","x".repeat(100000)) else JSONObject().put("done",true)
        })
        fun waitUntil(message:String, test:()->Boolean) {val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);while(!test()&&System.nanoTime()<end)Thread.sleep(10);check(test()){message}}
        fun command(id:String,operation:String,epoch:String="epoch-${welcomes.get()}")=JSONObject().put("action","device_command").put("deviceId",3)
            .put("connectionEpoch",epoch).put("requestId",id).put("nonce","a".repeat(32)).put("deadlineAt",System.currentTimeMillis()+10000)
            .put("operation",operation).put("arguments",JSONObject()).put("uploadToken","fixture-upload")
        try {
            channel.start();waitUntil("welcome") {welcomes.get()==1};Thread.sleep(50)
            val small=command("request_"+"a".repeat(24),"small")
            socket.send(connection.get(),small.toString());waitUntil("small result"){results.get()==1}
            socket.send(connection.get(),small.toString());Thread.sleep(80);check(executed.get()==1)
            socket.send(connection.get(),command("request_"+"b".repeat(24),"large").toString());check(uploads.await(5,TimeUnit.SECONDS));check(executed.get()==2)
            val roiCommand=command("request_"+"e".repeat(24),"find_image").put("arguments",JSONObject().put("region",JSONObject().put("left",101).put("top",203).put("right",301).put("bottom",601)))
            socket.send(connection.get(),roiCommand.toString());waitUntil("region roundtrip"){results.get()==2};check(executed.get()==3)
            DeviceOperationArbiter.acquire(lease,System.currentTimeMillis()+10000)
            socket.send(connection.get(),JSONObject().put("action","control_revoke").put("connectionEpoch","epoch-1").put("leaseId",lease).toString())
            waitUntil("revoke") {!DeviceOperationArbiter.valid(lease)}
            socket.send(connection.get(),command("request_"+"c".repeat(24),"small","stale-epoch").toString())
            waitUntil("reconnect") {welcomes.get()>=2};Thread.sleep(100);check(executed.get()==3)
            socket.send(connection.get(),command("request_"+"a".repeat(24),"small").toString());Thread.sleep(100);check(executed.get()==3)
            val expired=command("request_"+"d".repeat(24),"small").put("deadlineAt",System.currentTimeMillis()-1)
            socket.send(connection.get(),expired.toString());Thread.sleep(100);check(executed.get()==3)
            println("PASS: device task/debug atomic races x100, inflight-write exclusion, one account login x8, real idle control WS, region roundtrip and nonuniform pixel transforms, duplicate/reconnect no replay, revoke, expiry and HTTP large upload")
        } finally {live.set(false);channel.close();socket.stop();http.stop(0);DeviceOperationArbiter.disconnect()}
    }
}
