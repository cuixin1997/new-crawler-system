package android.graphics

class Rect(var left:Int=0,var top:Int=0,var right:Int=0,var bottom:Int=0) {
    fun toShortString() = "[$left,$top][$right,$bottom]"
}
class Path { val points=mutableListOf<Pair<Float,Float>>();val controls=mutableListOf<Pair<Float,Float>>()
    fun moveTo(x:Float,y:Float){points.add(x to y)}
    fun lineTo(x:Float,y:Float){points.add(x to y)}
    fun quadTo(cx:Float,cy:Float,x:Float,y:Float){controls.add(cx to cy);points.add(x to y)}
}
class Bitmap {
    enum class Config { ARGB_8888 }
    enum class CompressFormat { PNG }
    fun copy(config:Config,mutable:Boolean):Bitmap?=Bitmap()
    fun compress(format:CompressFormat,quality:Int,out:java.io.OutputStream):Boolean {out.write(byteArrayOf(1));return true}
    fun recycle() {}
    companion object { fun wrapHardwareBuffer(buffer:TestBuffer,colorSpace:Any):Bitmap?=Bitmap() }
}
class TestBuffer {var closed=false;fun close(){closed=true}}
