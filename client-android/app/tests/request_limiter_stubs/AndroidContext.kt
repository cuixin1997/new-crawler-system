package android.content
open class Context {val applicationContext:Context get()=this}
class ContentValues {
    val values=mutableMapOf<String,Any?>()
    fun put(key:String,value:String){values[key]=value}
    fun put(key:String,value:Long){values[key]=value}
    fun put(key:String,value:Int){values[key]=value}
}
