package com.crawler.executor

import android.app.Application

/** Starts the single process-local ROOT decision for UI, boot and service cold starts. */
class ExecutorApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        RequestLimiter.init(this)
        RootMode.start(this)
        TargetAccountDetector.start(this)
    }
}
