package com.crawler.executor

/** All executor services share the account session: Auth.Login replaces the prior account session. */
internal object ExecutorSession {
    private var config: Config? = null
    private var client: CloudClient? = null
    @Synchronized fun client(cfg: Config): CloudClient {
        val previous = config
        if (client == null || previous?.serverUrl != cfg.serverUrl || previous.username != cfg.username || previous.password != cfg.password) {
            config = cfg
            client = CloudClient(cfg.serverUrl)
        }
        return client!!
    }
}
