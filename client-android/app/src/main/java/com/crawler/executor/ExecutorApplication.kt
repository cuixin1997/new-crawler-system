package com.crawler.executor

import android.app.Application

/** Initialize local policy metadata; connection startup must not wait for ROOT or target apps. */
class ExecutorApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        RequestLimiter.init(this)
    }
}
