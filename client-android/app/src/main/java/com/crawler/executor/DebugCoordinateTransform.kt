package com.crawler.executor

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.floor

/** UI coordinates always remain physical display pixels, even when screenshot resolution differs. */
internal class DebugCoordinateTransform(val displayWidth: Int, val displayHeight: Int, val imageWidth: Int, val imageHeight: Int) {
    init { require(displayWidth > 0 && displayHeight > 0 && imageWidth > 0 && imageHeight > 0) }
    val scaleX = imageWidth.toDouble()/displayWidth
    val scaleY = imageHeight.toDouble()/displayHeight
    fun imageCrop(crop: JSONObject): IntArray {
        val l=crop.getInt("left");val t=crop.getInt("top");val r=crop.getInt("right");val b=crop.getInt("bottom")
        require(l>=0 && t>=0 && r>l && b>t && r<=displayWidth && b<=displayHeight) { "INVALID_CROP" }
        return intArrayOf(floor(l*scaleX).toInt(),floor(t*scaleY).toInt(),ceil(r*scaleX).toInt().coerceAtMost(imageWidth),ceil(b*scaleY).toInt().coerceAtMost(imageHeight))
    }
    /** NativeVision regions are full source-image coordinates, not cropped-image offsets. */
    fun imageRegion(region: JSONObject?): String? {
        if (region == null) return null
        val pixels = try { imageCrop(region) } catch (_: IllegalArgumentException) { throw IllegalArgumentException("INVALID_REGION") }
        return JSONObject().put("left",pixels[0]).put("top",pixels[1]).put("right",pixels[2]).put("bottom",pixels[3]).toString()
    }
    fun visionToDisplay(result: JSONObject): JSONObject {
        fun walk(value: Any?) {
            if(value is JSONArray) {for(i in 0 until value.length())walk(value.opt(i));return}
            if(value !is JSONObject)return
            val bounds=value.optJSONObject("bounds")
            if(bounds!=null) {
                bounds.put("left",floor(bounds.getDouble("left")/scaleX).toInt()).put("top",floor(bounds.getDouble("top")/scaleY).toInt())
                    .put("right",ceil(bounds.getDouble("right")/scaleX).toInt()).put("bottom",ceil(bounds.getDouble("bottom")/scaleY).toInt())
            }
            if(value.has("x"))value.put("x",floor(value.getDouble("x")/scaleX).toInt())
            if(value.has("y"))value.put("y",floor(value.getDouble("y")/scaleY).toInt())
            for(key in value.keys())if(key!="bounds")walk(value.opt(key))
        }
        walk(result)
        return result.put("width",displayWidth).put("height",displayHeight).put("sourceImageWidth",imageWidth).put("sourceImageHeight",imageHeight)
            .put("coordinateSpace","display_pixels")
    }
}
