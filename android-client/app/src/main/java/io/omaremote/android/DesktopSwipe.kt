package io.omaremote.android

import kotlin.math.abs

internal enum class DesktopSwipeDirection(val chord: String) {
    Next("meta+tab"), Previous("meta+shift+tab")
}

/** Commit once on lift, only when all three fingers agree horizontally. */
internal fun desktopSwipeDirection(dx: List<Float>, dy: List<Float>, minimum: Float): DesktopSwipeDirection? {
    if (dx.size != 3 || dy.size != 3 || !minimum.isFinite() || minimum <= 0f ||
        dx.any { !it.isFinite() } || dy.any { !it.isFinite() }) return null
    val horizontal=dx.average().toFloat()
    val vertical=dy.average().toFloat()
    if (abs(horizontal)<minimum || abs(horizontal)<abs(vertical)*1.5f || dx.any {it*horizontal<=0f || abs(it)<minimum*.5f} ||
        dx.zip(dy).any { (x,y) -> abs(x)<abs(y)*1.2f }) return null
    return if(horizontal<0) DesktopSwipeDirection.Next else DesktopSwipeDirection.Previous
}
