package com.crawler.executor

import org.json.JSONObject
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** WS transport is separate from Python and HTTP task discovery/reporting. */
class TaskStatusChannel(
    baseUrl: String, port: Int, private val client: CloudClient, private val device: String,
    private val taskId: Long, private val runCount: Long, private val state: TaskLeaseState,
    private val active: () -> Boolean,
    private val onStatus: (String, Long?) -> Unit = { _, _ -> },
) : AutoCloseable {
    private val endpoint: String
    private val live = AtomicBoolean(true)
    @Volatile private var wire: TaskWebSocket? = null
    private var worker: Thread? = null
    init {
        val uri = URI(baseUrl)
        require(port in 1..65535 && uri.scheme in setOf("http", "https") && uri.host != null && uri.rawUserInfo == null)
        endpoint = URI(if (uri.scheme == "https") "wss" else "ws", null, uri.host, port, "/", null, null).toASCIIString()
    }
    fun start() {
        worker = thread(name="task-status-ws", isDaemon=true) {
            observe("connecting")
            while (live.get() && active() && !state.expired()) {
                try {
                    val connection = TaskWebSocket(endpoint)
                    wire = connection
                    connection.use {
                        it.send(JSONObject().put("action","hello").put("channel","task_progress").put("token",client.token)
                            .put("name",device).put("taskId",taskId).put("runCount",runCount).toString())
                        while(live.get() && active() && !state.expired()) {
                            val m=JSONObject(it.read())
                            when(m.optString("action")) {
                                "progress_welcome", "progress_ack" -> {
                                    require(m.getLong("taskId")==taskId && m.getLong("runCount")==runCount)
                                    state.acknowledge(m.getLong("remainingMs"),m.getString("action")=="progress_welcome")
                                    if (state.ready()) observe("connected")
                                }
                                "progress_query" -> {
                                    require(m.getLong("taskId")==taskId && m.getLong("runCount")==runCount)
                                    val nonce=m.getString("nonce");require(nonce.matches(Regex("[a-f0-9]{32}")))
                                    it.send(state.snapshot().put("action","progress_reply").put("taskId",taskId)
                                        .put("runCount",runCount).put("nonce",nonce).toString())
                                }
                                "task_cancel" -> { state.cancel(); return@thread }
                                else -> error("Unexpected task status message")
                            }
                        }
                    }
                } catch (_: Exception) {
                    // A broken connection never renews the task. Reconnect within the last confirmed deadline.
                } finally {
                    wire?.close(); wire=null
                    observe(if (live.get() && active() && !state.expired()) "reconnecting" else "closed")
                }
                if(live.get() && active() && !state.expired()) try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            }
        }
    }
    fun awaitReady(timeoutMillis: Long = 10_000): Boolean {
        val until=System.nanoTime()+timeoutMillis*1_000_000
        while(live.get() && active() && !state.expired() && System.nanoTime()<until) {
            if(state.ready())return true
            Thread.sleep(50)
        }
        return false
    }
    override fun close() { live.set(false);wire?.close();worker?.interrupt();observe("closed") }

    private fun observe(status: String) {
        try { onStatus(status, if (state.ready()) state.deadlineNanos() else null) }
        catch (_: Exception) { /* Local status readout must not affect WebSocket handling. */ }
    }
}
