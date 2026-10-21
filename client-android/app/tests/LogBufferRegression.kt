package com.crawler.executor

import org.json.JSONArray

object LogBufferRegression {
    @JvmStatic fun main(args: Array<String>) {
        val received = mutableListOf<String>()
        var batches = 0
        val buffer = LogBuffer { batch ->
            check(batch.size <= 50 && JSONArray(batch).toString().length <= 8000)
            received.addAll(batch); batches++
        }
        repeat(50) { buffer.add("x".repeat(2000)) }
        buffer.flush()
        check(received.size == 50 && batches > 1 && received.all { it.length == 2000 })
        val controls = "\u0000".repeat(2000)
        val controlLines = mutableListOf<String>()
        val escaped = LogBuffer { batch -> check(JSONArray(batch).toString().length <= 8000);controlLines.addAll(batch) }
        escaped.add(controls);escaped.flush()
        check(controlLines.joinToString("") == controls)
        val longTrace = "[ERROR] Traceback\n" + "line 中文 😀\n".repeat(1000)
        val traceLines = mutableListOf<String>()
        val trace = LogBuffer { batch -> check(batch.all { it.length <= 2000 }); traceLines.addAll(batch) }
        trace.add(longTrace); trace.flush()
        check(traceLines.joinToString("") == longTrace)
        var fail = true
        val retried = mutableListOf<String>()
        val retry = LogBuffer { batch -> if (fail) error("synthetic transport failure") else retried.addAll(batch) }
        retry.add("preserve");retry.flush();check(retried.isEmpty());fail=false;retry.flush()
        check(retried == listOf("preserve"));retry.flush();check(retried.size == 1)
        println("PASS: log JSON budgets, escaping, lossless splitting, failed-batch retention and single acknowledgement")
    }
}
