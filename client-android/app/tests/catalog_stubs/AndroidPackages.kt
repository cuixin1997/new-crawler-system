package android.content.pm
import android.content.Intent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
class ApplicationInfo(val packageName: String, val label: CharSequence)
class ActivityInfo(val packageName: String, val applicationInfo: ApplicationInfo)
class ResolveInfo(val activityInfo: ActivityInfo?)
class PackageManager(val entries: List<ResolveInfo>, val block: CountDownLatch? = null) {
    val entered = CountDownLatch(1)
    val calls = AtomicInteger()
    fun queryIntentActivities(intent: Intent, flags: Int): List<ResolveInfo> {
        check(intent.action == Intent.ACTION_MAIN && Intent.CATEGORY_LAUNCHER in intent.categories && flags == 0)
        calls.incrementAndGet(); entered.countDown()
        check(block?.await(4, TimeUnit.SECONDS) != false)
        return entries
    }
    fun getApplicationLabel(app: ApplicationInfo): CharSequence = app.label
}
