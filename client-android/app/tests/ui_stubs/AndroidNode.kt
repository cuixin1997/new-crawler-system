package android.view.accessibility

import android.graphics.Rect

class AccessibilityEvent(val eventType:Int=0) {
    companion object {const val TYPE_WINDOW_STATE_CHANGED=32;const val TYPE_WINDOWS_CHANGED=4194304;const val TYPE_WINDOW_CONTENT_CHANGED=2048}
}
class NodeData(var text:String="",var id:String="",var desc:String="",var className:String="android.widget.TextView",
    var editable:Boolean=false,var enabled:Boolean=true,var selected:Boolean=false,var clickable:Boolean=true,
    var visible:Boolean=true,var scrollable:Boolean=false,var bounds:Rect=Rect(10,10,100,100)) {
    var parent:NodeData?=null
    var password:Boolean=false
    val children=mutableListOf<NodeData>()
    var actions=mutableListOf<Int>()
    fun add(node:NodeData):NodeData {node.parent=this;children.add(node);return this}
}
class AccessibilityNodeInfo(val data:NodeData) {
    companion object {const val ACTION_SET_TEXT=2097152;const val ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE="text";var outstanding=0}
    init {outstanding++}
    val text:CharSequence get()=data.text
    val viewIdResourceName:String get()=data.id
    val contentDescription:CharSequence get()=data.desc
    val className:CharSequence get()=data.className
    val packageName:CharSequence get()="fixture.app"
    val isEditable get()=data.editable
    val isEnabled get()=data.enabled
    val isSelected get()=data.selected
    val isClickable get()=data.clickable
    val isVisibleToUser get()=data.visible
    val isScrollable get()=data.scrollable
    val isFocused get()=false
    val isChecked get()=false
    val isPassword get()=data.password
    val windowId get()=1
    val parent get()=data.parent?.let{AccessibilityNodeInfo(it)}
    val childCount get()=data.children.size
    fun getChild(index:Int)=AccessibilityNodeInfo(data.children[index])
    fun getBoundsInScreen(out:Rect){out.left=data.bounds.left;out.top=data.bounds.top;out.right=data.bounds.right;out.bottom=data.bounds.bottom}
    fun performAction(action:Int,args:android.os.Bundle):Boolean {data.actions.add(action);return true}
    private var recycled=false
    fun recycle(){check(!recycled){"double recycle"};recycled=true;outstanding--}
}
