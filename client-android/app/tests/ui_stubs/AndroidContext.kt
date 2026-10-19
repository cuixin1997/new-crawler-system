package android.content

import java.io.File
import android.net.Uri

open class Context {
    companion object { const val WINDOW_SERVICE = "window" }
    var directory = File(System.getProperty("java.io.tmpdir"), "ui-command-test")
    open val filesDir: File get() = directory
    open val packageManager = PackageManager()
    open val contentResolver = Any()
    open fun getSystemService(name: String): Any = android.view.WindowManager()
    open fun startActivity(intent: Intent) { starts++ }
    var starts = 0
}
class PackageManager { fun getLaunchIntentForPackage(pkg: String): Intent? = Intent() }
class Intent() {
    constructor(action: String, uri: Uri) : this()
    fun addFlags(flags: Int) = this
    fun setPackage(pkg: String) = this
    companion object { const val FLAG_ACTIVITY_NEW_TASK=1;const val FLAG_ACTIVITY_RESET_TASK_IF_NEEDED=2;const val ACTION_VIEW="view" }
}
class ActivityNotFoundException : RuntimeException()
class ComponentName(context: Context, cls: Class<*>) {
    companion object { fun unflattenFromString(value: String): ComponentName? = null }
}
