package android.accessibilityservice

import android.graphics.Path
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.NodeData
import java.util.concurrent.Executor

class GestureDescription(val strokes:List<StrokeDescription>) {
    class StrokeDescription(val path:Path,val start:Long,val duration:Long)
    class Builder {val strokes=mutableListOf<StrokeDescription>();fun addStroke(stroke:StrokeDescription)=apply{strokes.add(stroke)};fun build()=GestureDescription(strokes)}
}
open class AccessibilityService : android.content.Context() {
    companion object {const val GLOBAL_ACTION_BACK=1;const val GLOBAL_ACTION_HOME=2;const val ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT=3}
    var root:NodeData?=null
    val rootInActiveWindow:AccessibilityNodeInfo? get()=root?.let{AccessibilityNodeInfo(it)}
    val gestures=mutableListOf<GestureDescription>()
    var gestureDelay=0L
    var omitCallback=false
    var screenshotErrors=mutableListOf<Int>()
    var screenshotCalls=0
    open fun onServiceConnected(){}
    open fun onAccessibilityEvent(event:android.view.accessibility.AccessibilityEvent?){}
    open fun onInterrupt(){}
    open fun onUnbind(intent:android.content.Intent?)=false
    open fun onDestroy(){}
    fun performGlobalAction(action:Int)=true
    open class GestureResultCallback {open fun onCompleted(description:GestureDescription?){};open fun onCancelled(description:GestureDescription?){}}
    fun dispatchGesture(description:GestureDescription,callback:GestureResultCallback,handler:Any?):Boolean {
        gestures.add(description)
        if(!omitCallback) {if(gestureDelay==0L)callback.onCompleted(description) else Thread{Thread.sleep(gestureDelay);callback.onCompleted(description)}.start()}
        return true
    }
    class ScreenshotResult {val hardwareBuffer=android.graphics.TestBuffer();val colorSpace=Any()}
    interface TakeScreenshotCallback {fun onSuccess(screenshot:ScreenshotResult);fun onFailure(errorCode:Int)}
    fun takeScreenshot(display:Int,executor:Executor,callback:TakeScreenshotCallback){
        screenshotCalls++
        executor.execute{if(screenshotErrors.isNotEmpty())callback.onFailure(screenshotErrors.removeAt(0)) else callback.onSuccess(ScreenshotResult())}
    }
}
