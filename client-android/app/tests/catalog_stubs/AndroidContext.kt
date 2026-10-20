package android.content
class Context(val packageManager: android.content.pm.PackageManager)
class Intent(val action: String) {
    val categories = mutableSetOf<String>()
    fun addCategory(category: String): Intent { categories.add(category); return this }
    companion object { const val ACTION_MAIN = "android.intent.action.MAIN"; const val CATEGORY_LAUNCHER = "android.intent.category.LAUNCHER" }
}
