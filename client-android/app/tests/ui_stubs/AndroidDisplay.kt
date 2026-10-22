package android.view
class WindowManager {val defaultDisplay=Display()}
class Display {val rotation=0;val displayId=0;fun getRealMetrics(metrics:android.util.DisplayMetrics){metrics.widthPixels=1080;metrics.heightPixels=2400}}
