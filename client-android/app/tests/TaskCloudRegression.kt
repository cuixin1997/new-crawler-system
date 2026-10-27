package com.crawler.executor

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Exercises real production HttpURLConnection and the exact RunContext body against a loopback fixture. */
object TaskCloudRegression {
    private const val MAX_UPLOAD_BYTES = 20 * 1024 * 1024
    private var checks = 0
    private fun verify(ok: Boolean, message: String) { checks++; check(ok) { message } }
    private inline fun <reified T : Throwable> fails(block: () -> Unit) {
        try { block() } catch (error: Throwable) { verify(error is T, "Expected ${T::class.java.simpleName}, got $error"); return }
        error("Expected ${T::class.java.simpleName}")
    }
    private fun guard(seconds: Long = 5, active: AtomicBoolean = AtomicBoolean(true)) =
        TaskCallGuard({ active.get() }, System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds))
    private fun params(raw: String): Map<String, String> = raw.split('&').filter { it.isNotEmpty() }.associate {
        val pieces = it.split('=', limit = 2)
        URLDecoder.decode(pieces[0], "UTF-8") to URLDecoder.decode(pieces.getOrElse(1) { "" }, "UTF-8")
    }
    private fun reply(exchange: HttpExchange, data: String) {
        val body = data.toByteArray(Charsets.UTF_8)
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
    @JvmStatic fun main(args: Array<String>) {
        val handlers = ConcurrentHashMap<String, (HttpExchange, Map<String, String>) -> Unit>()
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val uploadStreamStarted = AtomicReference<CountDownLatch?>(null)
        val httpThreads = Executors.newCachedThreadPool { runnable -> Thread(runnable, "task-http-fixture").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = httpThreads
        server.createContext("/") { exchange ->
            try {
                val query = params(exchange.requestURI.rawQuery.orEmpty())
                val service = query.getValue("s")
                counts.computeIfAbsent(service) { AtomicInteger() }.incrementAndGet()
                val streaming = uploadStreamStarted.get()
                if (service == "Task.UploadData" && streaming != null) {
                    exchange.requestBody.read()
                    streaming.countDown()
                    val buffer = ByteArray(8192)
                    while (exchange.requestBody.read(buffer) >= 0) { }
                    exchange.close()
                    return@createContext
                }
                val body = if (exchange.requestMethod == "POST") params(exchange.requestBody.readBytes().toString(Charsets.UTF_8)) else emptyMap()
                handlers.getValue(service)(exchange, query + body)
            } catch (_: Exception) { exchange.close() }
        }
        server.start()
        try {
            val client = CloudClient("http://127.0.0.1:${server.address.port}")
            handlers["Auth.Login"] = { exchange, _ -> reply(exchange, """{"ret":200,"data":{"token":"fixture-session"},"msg":""}""") }
            client.login("fixture", "not-a-live-password")
            handlers["Auth.CheckCredentials"] = { exchange, input ->
                verify(exchange.requestMethod == "POST", "connection check posts credentials")
                verify(exchange.requestURI.rawQuery?.contains("password") != true, "credential check keeps password out of URL")
                verify(exchange.requestHeaders.getFirst("token") == null, "credential check does not reuse a task token")
                verify(input["username"] == "fixture", "credential check carries username")
                reply(exchange, if (input["password"] == "correct-fixture")
                    """{"ret":200,"data":{"ok":true,"username":"fixture"},"msg":""}"""
                    else """{"ret":401,"data":null,"msg":"synthetic invalid credentials"}""")
            }
            verify(client.checkCredentials("fixture", "correct-fixture").getBoolean("ok"), "successful connection check")
            verify(client.token == "fixture-session", "successful credential check preserves current token")
            fails<CloudApiException> { client.checkCredentials("fixture", "invalid-fixture") }
            verify(client.token == "fixture-session", "invalid credentials do not erase the active client session")
            handlers["Auth.CheckCredentials"] = { exchange, _ -> reply(exchange, """{"ret":404,"msg":"old server"}""") }
            fails<CloudApiException> { client.checkCredentials("fixture", "correct-fixture") }
            verify(counts["Auth.Login"]!!.get() == 1, "old backend never falls back to session-replacing login")
            handlers["Task.ChildrenPage"] = { exchange, input ->
                verify(input["parentTaskId"] == "9" && input["includeAncestors"] == "1", "child parent/traversal missing")
                verify(input["limit"] == "100", "children page size missing")
                val cursor = input.getValue("afterId").toLong()
                reply(exchange, if (cursor == 0L)
                    """{"ret":200,"data":{"items":[],"nextCursor":100,"hasMore":true}}"""
                else """{"ret":200,"data":{"items":[{"taskId":101}],"nextCursor":101,"hasMore":false}}""")
            }
            val emptyChildren = client.childrenPage(9)
            verify(emptyChildren.getJSONArray("items").length() == 0 && emptyChildren.getBoolean("hasMore"), "empty child page lost continuation")
            val childTail = client.childrenPage(9, emptyChildren.getLong("nextCursor"))
            verify(childTail.getJSONArray("items").getJSONObject(0).getLong("taskId") == 101L && !childTail.getBoolean("hasMore"), "child cursor continuation failed")
            for (service in listOf("Task.Report", "Task.AddLog", "Task.Spawn")) {
                handlers[service] = { exchange, input ->
                    verify(exchange.requestMethod == "POST" && input["runCount"] == "7", "execution identity missing from $service")
                    verify(input["device"] == "phone", "execution device missing from $service")
                    reply(exchange, """{"ret":200,"data":{"taskId":99},"msg":""}""")
                }
            }
            client.report(9, "success", "fixture", "phone", 7)
            client.addLog(9, listOf("fixture"), "phone", 7)
            verify(client.spawn(9, "phone", "child", "sample", "{}", 0, 7) == 99L, "spawn reply")
            handlers["Task.DeviceSync"] = { exchange, input ->
                verify(exchange.requestMethod == "GET", "device sync uses GET")
                verify(exchange.requestHeaders.getFirst("token") == "fixture-session", "device sync carries session")
                verify(input["device"] == "测试手机" && input["afterAt"] == "123" && input["afterId"] == "456", "device sync preserves identity and cursor")
                reply(exchange, """{"ret":200,"data":{"bizCodes":["sample"],"taskIds":[9],"taskHints":[{"taskId":9,"bizCode":"sample","targetApp":"com.example.target"}],"bizTargets":[{"bizCode":"sample","targetApp":"com.example.target"}],"afterAt":0,"afterId":0,"hasMore":false},"msg":""}""")
            }
            val discovery = client.deviceSync("测试手机", 123, 456)
            verify(discovery.getJSONArray("taskIds").getLong(0) == 9L, "device sync parses real HTTP response")
            val discoveryHints = TaskDiscoveryHints.parse(discovery)
            verify(discoveryHints.targetsByTask == mapOf(9L to "com.example.target"), "task target hints survive the real HTTP envelope and production parser")
            verify(discoveryHints.targetsByBusiness == mapOf("sample" to "com.example.target"), "bound business targets survive the real HTTP envelope and production parser")
            verify(discoveryHints.allBoundTargets == setOf("com.example.target"), "complete bound-target proof is available only after real HTTP discovery parsing")
            handlers["Task.QueryByBiz"] = { exchange, input ->
                verify(exchange.requestMethod == "GET", "query must be read-only GET")
                verify(exchange.requestHeaders.getFirst("token") == "fixture-session", "session stays in the native header")
                verify(input["bizCode"] == "测试业务" && input["level"] == "0" && input["afterId"] == "7", "query UTF-8/level/cursor mapping")
                reply(exchange, """{"ret":200,"data":{"items":[{"taskId":9}],"nextCursor":9,"hasMore":false},"msg":""}""")
            }
            verify(client.queryTasks("测试业务", 0, "", 7, 100, guard()).getJSONArray("items").length() == 1, "query parses real HTTP response")
            handlers["Task.CreateDetail"] = { exchange, input ->
                verify(exchange.requestMethod == "POST", "detail creation uses POST")
                verify(input["sourceTaskId"] == "23" && input["runCount"] == "4" && input["device"] == "fixture-device", "write identity mapped once")
                verify(input["detailId"] == "note-1" && input["sourceWord"] == "沙发", "detail fields preserve Unicode")
                reply(exchange, """{"ret":409,"data":null,"msg":"stale run"}""")
            }
            fails<CloudApiException> { client.createDetail(23, 4, "fixture-device", "note-1", 11, "", "", "{}", "沙发", guard()) }
            verify(counts["Task.CreateDetail"]!!.get() == 1, "a failed write is not retried")
            val sourceUrl = "https://api.example.com/feed/list?private=fixture#fragment"
            handlers["Task.UploadData"] = { exchange, input ->
                verify(input["taskId"] == "23" && input["recordKey"] == "stable-key" && input["resourceId"] == "resource-1", "upload identity/key mapping")
                verify(JSONObject(input.getValue("data")).getString("标题") == "中文", "upload data is JSON, not a token/client object")
                verify(exchange.requestMethod == "POST" && exchange.requestURI.rawQuery == "s=Task.UploadData",
                    "source URL and its query stay out of the HTTP request URL")
                verify(input["sourceUrl"] == sourceUrl, "sourceUrl travels intact only inside the POST body")
                reply(exchange, """{"ret":200,"data":{"confirmed":true,"messageId":"fixture-message"},"msg":""}""")
            }
            verify(client.uploadData(23, 4, "fixture-device", "resource-1", "stable-key", """{"标题":"中文"}""", "沙发", guard(), sourceUrl).getBoolean("confirmed"), "queue result unwrapped only after successful API response")
            val validUploadCalls = counts["Task.UploadData"]!!.get()
            for (invalidUrl in listOf("https://api.example.com/" + "x".repeat(4096),
                    "https://api.example.com/x?private=fixture\n", "ftp://api.example.com/x",
                    "https://user:secret@api.example.com/x")) {
                try {
                    client.uploadData(23, 4, "fixture-device", "resource-1", "stable-key", "{}", "", guard(), invalidUrl)
                    error("Expected URL validation failure")
                } catch (failure: IllegalArgumentException) {
                    verify(!failure.message.orEmpty().contains(invalidUrl) && !failure.message.orEmpty().contains("private=fixture"),
                        "URL validation errors never echo a source URL or its query")
                }
            }
            verify(counts["Task.UploadData"]!!.get() == validUploadCalls, "invalid source URLs never reach HTTP")

            // Escaped quotation marks make the data JSON 20 MiB, its enclosing JSON string nearly
            // 40 MiB, and the existing URL-encoded HTTP form nearly 60 MiB. None may be truncated.
            val escapedJson = "{\"x\":\"" + "\\\"".repeat((MAX_UPLOAD_BYTES - 8) / 2) + "\"}"
            verify(escapedJson.toByteArray(Charsets.UTF_8).size == MAX_UPLOAD_BYTES, "fixture is exactly 20 MiB of JSON data")
            verify(JSONObject().put("data", escapedJson).toString().toByteArray(Charsets.UTF_8).size > 39 * 1024 * 1024,
                "fixture exercises an enclosing escaped JSON string near 40 MiB")
            handlers["Task.UploadData"] = { exchange, input ->
                verify(input.getValue("data") == escapedJson, "maximum escaped upload arrives intact")
                val wireBytes = exchange.requestHeaders.getFirst("Content-Length").toLong()
                verify(wireBytes > 59 * 1024 * 1024 && wireBytes <= 64 * 1024 * 1024,
                    "UploadData alone accepts the URL-encoded form within the 64 MiB transport budget")
                reply(exchange, """{"ret":200,"data":{"confirmed":true},"msg":""}""")
            }
            verify(client.uploadData(23, 4, "fixture-device", "", "maximum", escapedJson, "", guard(30)).getBoolean("confirmed"),
                "maximum business JSON is accepted by the real HTTP transport")
            val maximumCalls = counts["Task.UploadData"]!!.get()
            fails<IllegalArgumentException> {
                client.uploadData(23, 4, "fixture-device", "", "over-limit", escapedJson + " ", "", guard(30))
            }
            verify(counts["Task.UploadData"]!!.get() == maximumCalls, "20 MiB plus one byte never reaches HTTP")
            fails<IllegalArgumentException> {
                client.uploadData(23, 4, "x".repeat(5 * 1024 * 1024), "", "wire-over-limit", escapedJson, "", guard(30))
            }
            verify(counts["Task.UploadData"]!!.get() == maximumCalls, "encoded HTTP requests remain bounded by 64 MiB")
            fails<IllegalArgumentException> {
                client.createDetail(23, 4, "fixture-device", "id", 11, "", "x".repeat(2 * 1024 * 1024), "{}", "", guard(30))
            }
            verify(counts["Task.CreateDetail"]!!.get() == 1, "small task requests retain their 2 MiB budget")
            val encodingChecks = AtomicInteger()
            fails<CancellationException> {
                client.uploadData(23, 4, "fixture-device", "", "cancel-encoding", escapedJson, "",
                    TaskCallGuard({ encodingChecks.incrementAndGet() < 8 }, System.nanoTime() + TimeUnit.SECONDS.toNanos(30)))
            }
            verify(counts["Task.UploadData"]!!.get() == maximumCalls, "cancellation during chunk encoding starts no request")
            val uploadEntered = CountDownLatch(1)
            uploadStreamStarted.set(uploadEntered)
            val writing = AtomicBoolean(true)
            val uploadWorker = Executors.newSingleThreadExecutor { job -> Thread(job, "upload-cancel-fixture").apply { isDaemon = true } }
            try {
                val cancelled = uploadWorker.submit<Boolean> {
                    try { client.uploadData(23, 4, "fixture-device", "", "cancel-writing", escapedJson, "", guard(30, writing)); false }
                    catch (_: CancellationException) { true }
                }
                verify(uploadEntered.await(5, TimeUnit.SECONDS), "large upload started its output stream")
                writing.set(false)
                verify(cancelled.get(3, TimeUnit.SECONDS), "cancellation interrupts a real in-flight upload")
            } finally {
                uploadStreamStarted.set(null)
                uploadWorker.shutdownNow()
            }

            val boundaryText = "x".repeat(4095) + "\uD83D\uDE00中 +%&="
            handlers["Task.UploadData"] = { exchange, input ->
                verify(JSONObject(input.getValue("data")).getString("x") == boundaryText,
                    "chunk boundaries preserve supplementary Unicode and URL form punctuation")
                verify(input["sourceWord"] == boundaryText, "metadata form encoding is unchanged")
                reply(exchange, """{"ret":200,"data":{"confirmed":true},"msg":""}""")
            }
            client.uploadData(23, 4, "fixture-device", "", "unicode", JSONObject().put("x", boundaryText).toString(), boundaryText, guard())

            val active = AtomicBoolean(false)
            val before = counts["Task.UploadData"]!!.get()
            fails<CancellationException> { client.uploadData(23, 4, "fixture-device", "", "stable-key", "{}", "", guard(active = active)) }
            verify(counts["Task.UploadData"]!!.get() == before, "cancelled request never reaches the server")

            handlers["Task.QueryByBiz"] = { exchange, _ ->
                reply(exchange, """{"ret":200,"data":{"blob":"""" + "x".repeat(4 * 1024 * 1024) + """"},"msg":""}""")
            }
            fails<IllegalStateException> { client.queryTasks("demo", -1, "", 0, 1, guard()) }

            val entered = CountDownLatch(1)
            handlers["Task.QueryByBiz"] = { exchange, _ ->
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.write("{".toByteArray()); exchange.responseBody.flush()
                entered.countDown()
                Thread.sleep(10_000)
                exchange.close()
            }
            val requestWorker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "guarded-client-fixture").apply { isDaemon = true } }
            try {
                val live = AtomicBoolean(true)
                val request = requestWorker.submit<Boolean> {
                    try { client.queryTasks("demo", -1, "", 0, 1, guard(15, live)); false }
                    catch (_: CancellationException) { true }
                }
                verify(entered.await(2, TimeUnit.SECONDS), "stalled response started")
                live.set(false)
                verify(request.get(3, TimeUnit.SECONDS), "cancellation disconnects an in-flight read")
            } finally { requestWorker.shutdownNow() }
            val deadlineStarted = System.nanoTime()
            var deadlineFailed = false
            try {
                client.queryTasks("demo", -1, "", 0, 1,
                    TaskCallGuard({ true }, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250)))
            } catch (_: CancellationException) { deadlineFailed = true }
            catch (_: java.net.SocketTimeoutException) { deadlineFailed = true }
            verify(deadlineFailed && System.nanoTime() - deadlineStarted < TimeUnit.SECONDS.toNanos(2),
                "remaining task budget bounds a stalled HTTP response")

            var queryCalls = 0
            var identityOk = true
            var identityWrites = 0
            val identityCtx = RunContext(23, "demo", "{}", 30, emptySet(), {}, { _, _, _, _ -> identityWrites++; 1L },
                runCount = 4,
                onDataUpload = { _, _, _, _, _, _ -> identityWrites++; "{}" },
                onDetailCreate = { _, _, _, _, _, _, _ -> identityWrites++; "{}" },
                beforeAction = { throw RequestLimitException("com.example.app", "DAILY_LIMIT") },
                beforeIdentityWrite = { if (!identityOk) throw RequestLimitException("com.example.app", "ACCOUNT_CHANGED") })
            identityCtx.uploadTaskData("{}", "", "quota-final-upload", "")
            verify(identityWrites == 1, "quota still permits final upload under same identity")
            identityOk = false
            fails<RequestLimitException> { identityCtx.uploadTaskData("{}", "", "wrong-account-upload", "") }
            fails<RequestLimitException> { identityCtx.createDetailTask("id", 0, "", "", "{}", "") }
            fails<RequestLimitException> { identityCtx.spawnChild("", "", "{}", 0) }
            verify(identityWrites == 1, "identity change stops uploads and all child creation before cloud callbacks")
            val ctx = RunContext(23, "demo", "{}", 30, emptySet(), {}, { _, _, _, _ -> 1L },
                runCount = 4, level = 1, parentTaskId = 10,
                onTaskList = { biz, level, _, _, _, guard ->
                    guard.check(); queryCalls++; verify(biz == "demo" && level == 0, "RunContext resolves fixed current business and preserves level zero")
                    "{}"
                })
            ctx.listTasks("", 0, "", 0, 100)
            verify(queryCalls == 1 && ctx.runCount == 4L && ctx.parentTaskId == 10L, "context metadata")
            ctx.expire()
            fails<CancellationException> { ctx.listTasks("demo", 0, "", 0, 1) }
            verify(queryCalls == 1, "cached context cannot run after expiry")
            val legacy = RunContext(1, "demo", "{}", 30, emptySet(), {}, { _, _, _, _ -> 1L })
            fails<IllegalStateException> { legacy.createDetailTask("detail", 0, "", "", "{}", "") }
            fails<IllegalStateException> { legacy.uploadTaskData("{}", "", "stable", "") }
            fails<IllegalStateException> { legacy.listTasks("demo", 0, "", 0, 1) }
            lateinit var expiring: RunContext
            expiring = RunContext(2, "demo", "{}", 30, emptySet(), {}, { _, _, _, _ -> 1L }, runCount = 2,
                onDataUpload = { _, _, _, _, _, _ -> expiring.expire(); "{}" })
            fails<CancellationException> { expiring.uploadTaskData("{}", "", "stable", "") }
            var uploadSource = "not-called"
            var nativeUploads = 0
            val uploader = RunContext(23, "demo", "{}", 30, emptySet(), {}, { _, _, _, _ -> 1L }, runCount = 4,
                onDataUpload = { _, _, _, _, url, uploadGuard ->
                    uploadGuard.check(); nativeUploads++; uploadSource = url; "{}"
                })
            uploader.uploadTaskData("{}", "", "stable", "", sourceUrl)
            verify(uploadSource == sourceUrl, "RunContext forwards sourceUrl with the bound task callback")
            uploader.uploadTaskData("{}", "", "stable", "")
            verify(uploadSource.isEmpty(), "legacy four-argument native upload keeps fixed-queue compatibility")
            fails<IllegalArgumentException> { uploader.uploadTaskData("{}", "", "stable", "", "https://api.example.com/\u0000") }
            verify(nativeUploads == 2, "RunContext rejects control characters before invoking cloud callbacks")
            val exactAscii = "{\"x\":\"" + "x".repeat(MAX_UPLOAD_BYTES - 8) + "\"}"
            val exactChinese = "{\"x\":\"" + "中".repeat((MAX_UPLOAD_BYTES - 8) / 3) + "\"}"
            for (data in listOf(exactAscii, exactChinese)) {
                uploader.uploadTaskData(data, "", "twenty-mib", "")
                verify(data.toByteArray(Charsets.UTF_8).size == MAX_UPLOAD_BYTES, "RunContext accepts the exact UTF-8 data boundary")
                val beforeOversize = nativeUploads
                fails<IllegalArgumentException> { uploader.uploadTaskData(data + " ", "", "one-byte-over", "") }
                verify(nativeUploads == beforeOversize, "RunContext rejects one extra UTF-8 byte before its cloud callback")
            }
            val paused = RunContext(3, "demo", "{}", 30, emptySet(), {}, { _, _, _, _ -> 1L },
                beforeAction = { throw IllegalStateException("quota reached") })
            fails<IllegalStateException> { paused.actionAllowed() }
            val cooldownChecks = AtomicInteger()
            val retryAt = System.currentTimeMillis() + 160
            val cooling = RunContext(3, "demo", "{}", 3, emptySet(), {}, { _, _, _, _ -> 1L },
                beforeAction = {
                    if (cooldownChecks.incrementAndGet() == 1)
                        throw RequestLimitException("com.example.app", "COOLDOWN", retryAt)
                })
            var started = System.nanoTime()
            verify(cooling.actionAllowed() && cooldownChecks.get() == 2, "cooldown rechecks and continues the same action")
            verify(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) in 100..1500,
                "cooldown waits until retryAt without a busy loop")
            val expiringRest = RunContext(3, "demo", "{}", 10, emptySet(), {}, { _, _, _, _ -> 1L },
                beforeAction = { throw RequestLimitException("com.example.app", "COOLDOWN", System.currentTimeMillis() + 5000) })
            val expiry = Thread { Thread.sleep(150); expiringRest.expire() }.apply { start() }
            started = System.nanoTime()
            fails<CancellationException> { expiringRest.actionAllowed() }
            expiry.join()
            verify(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1000, "expiry cancels cooldown promptly")
            val originalBudget = RunContext(3, "demo", "{}", 1, emptySet(), {}, { _, _, _, _ -> 1L },
                beforeAction = { throw RequestLimitException("com.example.app", "COOLDOWN", System.currentTimeMillis() + 5000) })
            started = System.nanoTime()
            fails<CancellationException> { originalBudget.actionAllowed() }
            verify(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) in 800..1800,
                "cooldown uses the original task deadline")
            val enteredRest = CountDownLatch(1)
            val interruptedFailure = AtomicReference<Throwable?>()
            val restWorker = Thread {
                val interruptible = RunContext(3, "demo", "{}", 10, emptySet(), {}, { _, _, _, _ -> 1L },
                    beforeAction = {
                        enteredRest.countDown()
                        throw RequestLimitException("com.example.app", "COOLDOWN", System.currentTimeMillis() + 5000)
                    })
                try { interruptible.actionAllowed() } catch (error: Throwable) { interruptedFailure.set(error) }
            }.apply { start() }
            check(enteredRest.await(1, TimeUnit.SECONDS))
            restWorker.interrupt()
            restWorker.join(1000)
            verify(!restWorker.isAlive && interruptedFailure.get() is CancellationException && restWorker.isInterrupted,
                "thread interruption exits cooldown and preserves interrupt status")
            val daily = RunContext(3, "demo", "{}", 10, emptySet(), {}, { _, _, _, _ -> 1L },
                beforeAction = { throw RequestLimitException("com.example.app", "DAILY_LIMIT") })
            started = System.nanoTime()
            fails<RequestLimitException> { daily.actionAllowed() }
            verify(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 200, "daily quota fails without waiting")
            android.os.Looper.setMainForTest(true)
            try {
                val mainCallback = RunContext(3, "demo", "{}", 10, emptySet(), {}, { _, _, _, _ -> 1L },
                    beforeAction = { throw RequestLimitException("com.example.app", "COOLDOWN", System.currentTimeMillis() + 5000) })
                started = System.nanoTime()
                verify(!mainCallback.actionAllowed(), "main-thread callback rejects cooldown action")
                verify(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 200,
                    "main-thread callback never waits for cooldown")
            } finally { android.os.Looper.setMainForTest(false) }
            val preparationReady = AtomicBoolean(false)
            val identityAttempts = AtomicInteger()
            val identityTerminal = AtomicInteger()
            val identityRecovering = RunContext(3, "demo", "{}", 3, emptySet(), {}, { _, _, _, _ -> 1L },
                beforeAction = { if (identityAttempts.incrementAndGet() == 1) throw RequestLimitException("com.example.app", "ACCOUNT_UNAVAILABLE") },
                onIdentityFailure = { identityTerminal.incrementAndGet() })
            verify(identityRecovering.actionAllowed() && identityAttempts.get() == 2 && identityTerminal.get() == 0,
                "transient identity blocks action until rechecked, recovered retry does not latch failure")
            android.os.Looper.setMainForTest(true)
            try {
                val mainIdentity = RunContext(3, "demo", "{}", 3, emptySet(), {}, { _, _, _, _ -> 1L },
                    beforeAction = { throw RequestLimitException("com.example.app", "ACCOUNT_DETECTING") },
                    onIdentityFailure = { identityTerminal.incrementAndGet() })
                verify(!mainIdentity.actionAllowed() && identityTerminal.get() == 0, "main callback denies unknown identity without sleeping or latching a failure")
            } finally { android.os.Looper.setMainForTest(false) }
            val identityCommandBudget = RunContext(3, "demo", "{}", 10, emptySet(), {}, { _, _, _, _ -> 1L },
                beforeAppPreparation = { throw RequestLimitException("com.example.app", "ACCOUNT_UNAVAILABLE") })
            started = System.nanoTime()
            fails<CancellationException> { identityCommandBudget.appPreparationAllowed(started + 150_000_000L) }
            verify(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) in 100..450, "identity retry respects shorter native app command budget")
            val preparingContext = RunContext(3, "demo", "{}", 3, emptySet(), {}, { _, _, _, _ -> 1L },
                beforeAction = { if (!preparationReady.get()) throw RequestLimitException("com.example.app", "COUNTER_NOT_READY") },
                beforeAppPreparation = { preparationReady.get() })
            verify(preparingContext.appPreparationAllowed() && !preparingContext.appPreparationReady(),
                "transient cold-start meter permits only preparation, without claiming readiness")
            fails<RequestLimitException> { preparingContext.actionAllowed() }
            preparationReady.set(true)
            verify(preparingContext.appPreparationReady() && preparingContext.actionAllowed(), "ordinary guard restores only after meter readiness")
            preparingContext.expire()
            verify(!preparingContext.appPreparationAllowed(), "preparation respects cancelled task")
            fails<CancellationException> { preparingContext.appPreparationReady() }
            val prepRetry = AtomicInteger()
            val prepRetryAt = System.currentTimeMillis() + 150
            val prepCooling = RunContext(3, "demo", "{}", 3, emptySet(), {}, { _, _, _, _ -> 1L },
                beforeAppPreparation = {
                    if (prepRetry.incrementAndGet() == 1) throw RequestLimitException("com.example.app", "COOLDOWN", prepRetryAt)
                    true
                })
            started = System.nanoTime()
            verify(prepCooling.appPreparationAllowed() && prepRetry.get() == 2, "preparation preserves cooldown and rechecks")
            verify(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) in 100..1500, "preparation cooldown does not busy loop")
            val prepDenied = RunContext(3, "demo", "{}", 3, emptySet(), {}, { _, _, _, _ -> 1L },
                beforeAppPreparation = { throw RequestLimitException("com.example.app", "DAILY_LIMIT") })
            fails<RequestLimitException> { prepDenied.appPreparationAllowed() }
            val prepExpires = RunContext(3, "demo", "{}", 1, emptySet(), {}, { _, _, _, _ -> 1L },
                beforeAppPreparation = { throw RequestLimitException("com.example.app", "COOLDOWN", System.currentTimeMillis() + 5000) })
            started = System.nanoTime()
            fails<CancellationException> { prepExpires.appPreparationReady() }
            verify(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) in 800..1800, "preparation does not extend original task deadline")
            val prepCommandBudget = RunContext(3, "demo", "{}", 10, emptySet(), {}, { _, _, _, _ -> 1L },
                beforeAppPreparation = { throw RequestLimitException("com.example.app", "COOLDOWN", System.currentTimeMillis() + 5000) })
            started = System.nanoTime()
            verify(!prepCommandBudget.appPreparationAllowed(started + 150_000_000L), "preparation also respects the shorter app command deadline")
            verify(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) in 100..400, "command deadline bounds preparation cooldown")
            val localProgress = mutableListOf<String>()
            val noWsContext = RunContext(5, "demo", "{}", 3, emptySet(), {}, { _, _, _, _ -> 1L },
                onProgress = { stage, scrolls, records -> localProgress.add("$stage:$scrolls:$records") })
            noWsContext.reportProgress("note", 4, 9)
            verify(localProgress == listOf("note:4:9"), "progress observation works without a WS lease")
            val failedProgress = RunContext(5, "demo", "{}", 3, emptySet(), {}, { _, _, _, _ -> 1L },
                onProgress = { _, _, _ -> error("synthetic readout failure") })
            failedProgress.reportProgress("search", 2, 3)
            verify(!failedProgress.timeoutReached(), "a failed observation does not stop the script")
            noWsContext.expire()
            fails<CancellationException> { noWsContext.reportProgress("note", 5, 10) }
            verify(localProgress.size == 1, "expired contexts cannot publish later progress")
            println("Task cloud regression: $checks checks passed")
        } finally { server.stop(0); httpThreads.shutdownNow() }
    }
}
