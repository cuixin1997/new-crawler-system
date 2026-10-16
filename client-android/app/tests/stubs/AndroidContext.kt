package android.content

class SharedPreferences

abstract class BroadcastReceiver {
    abstract fun onReceive(context: Context, intent: Intent?)
}

class Intent(val action: String?) {
    companion object { const val ACTION_BOOT_COMPLETED = "android.intent.action.BOOT_COMPLETED" }
}

open class Context {
    val applicationContext: Context get() = this
    fun getSharedPreferences(name: String, mode: Int) = SharedPreferences()
    companion object { const val MODE_PRIVATE = 0 }
}
