package io.omaremote.android

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import java.io.File
import kotlin.math.hypot
import org.json.JSONArray
import org.json.JSONObject

/** Draw real Android resources; use only on a disposable, verified emulator. */
class BrandingInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result=Bundle()
        try {
            check(android.os.Build.HARDWARE in setOf("ranchu","goldfish")) {"Emulator-only branding verification"}
            val observations=JSONArray()
            for((name,id,size,radius) in listOf(
                arrayOf("foreground",R.drawable.ic_brand,108,33),
                arrayOf("splash",R.drawable.ic_brand,288,96),
                arrayOf("monochrome",R.drawable.ic_brand_monochrome,108,33))) {
                val label=name as String;val pixels=size as Int;val allowed=radius as Int
                val bitmap=Bitmap.createBitmap(pixels,pixels,Bitmap.Config.ARGB_8888)
                val drawable=checkNotNull(targetContext.getDrawable(id as Int))
                drawable.setBounds(0,0,pixels,pixels);drawable.draw(Canvas(bitmap))
                var furthest=0.0;var visible=0
                for(y in 0 until pixels)for(x in 0 until pixels)if(bitmap.getPixel(x,y).ushr(24)>8) {
                    visible++;furthest=maxOf(furthest,hypot(x+.5-pixels/2.0,y+.5-pixels/2.0))
                }
                check(visible>0 && furthest<=allowed+.5) {"$label exceeds safe circle: $furthest > $allowed"}
                File(targetContext.cacheDir,"brand-$label.png").outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
                bitmap.recycle()
                observations.put(JSONObject().put("resource",label).put("pixels",pixels).put("maxRadius",furthest).put("safeRadius",allowed))
            }
            File(targetContext.cacheDir,"brand-resource-proof.json").writeText(JSONObject().put("result","PASS").put("resources",observations).toString())
            result.putString("brand_safe_area","PASS")
            finish(Activity.RESULT_OK,result)
        } catch(error:Exception) {result.putString("failure",error.toString());finish(Activity.RESULT_CANCELED,result)}
    }
}
