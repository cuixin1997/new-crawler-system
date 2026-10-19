package android.content

import com.crawler.executor.Config
import java.io.File

class SharedPreferences(val config: Config)

class Context(val filesDir: File, val config: Config) {
    fun getSharedPreferences(name: String, mode: Int) = SharedPreferences(config)
    companion object { const val MODE_PRIVATE = 0 }
}
