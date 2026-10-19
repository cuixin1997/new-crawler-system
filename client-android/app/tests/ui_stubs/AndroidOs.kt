package android.os

object Build { object VERSION { var SDK_INT = 35 } }
class Bundle { fun putCharSequence(key: String, value: CharSequence) {} }
class Looper {
    companion object {
        var main = false
        private val instance = Looper()
        fun myLooper(): Looper? = if (main) instance else null
        fun getMainLooper() = instance
    }
}
object SystemClock { fun elapsedRealtime() = System.nanoTime() / 1_000_000L }
