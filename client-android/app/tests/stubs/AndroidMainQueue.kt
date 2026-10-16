package android.os

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class Looper private constructor() {
    companion object { fun getMainLooper() = Looper() }
}

class Handler(looper: Looper) {
    fun post(action: Runnable): Boolean = callbacks.offer(action)

    companion object {
        private val callbacks = LinkedBlockingQueue<Runnable>()
        fun runNext() {
            val action = callbacks.poll(3, TimeUnit.SECONDS)
                ?: error("Startup never posted its completion to the main thread")
            action.run()
        }
        fun awaitQueued() {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (callbacks.isEmpty() && System.nanoTime() < deadline) Thread.yield()
            check(!callbacks.isEmpty()) { "Startup completion was not queued" }
        }
    }
}
