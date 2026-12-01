package io.omaremote.android

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

internal sealed interface RemoteTouch {
    data object Keyboard : RemoteTouch
    data object Release : RemoteTouch
    data class Hold(val buttons: Int) : RemoteTouch
    data class DesktopSwipe(val direction: DesktopSwipeDirection) : RemoteTouch
    data class Click(val position: Offset, val right: Boolean = false) : RemoteTouch
    data class Move(val dx: Int, val dy: Int, val buttons: Int = 0) : RemoteTouch
    data class Drag(val position: Offset, val first: Boolean) : RemoteTouch
    data class Scroll(val steps: Int, val origin: Offset?) : RemoteTouch
    data class Pinch(val factor: Float, val centroid: Offset, val pan: Offset = Offset.Zero) : RemoteTouch
    data object PinchEnd : RemoteTouch
}

private enum class Gesture { Pending, Move, Drag, TrackpadDrag, Scroll, Pinch }

/** A chord is classified before a click is sent. Once motion commits to a
 * gesture, extra fingers can cancel it but cannot turn it into a shortcut.
 */
internal suspend fun PointerInputScope.detectRemoteTouch(
    trackpad: Boolean,
    preferences: TrackpadPreferences,
    insideDesktop: (Offset) -> Boolean,
    tapDragEnabled: Boolean = false,
    emit: (RemoteTouch) -> Unit,
) = coroutineScope {
    val scrollStep = 24.dp.toPx()
    val maxGlideStep = 10.dp.toPx()
    val minGlideStep = 3.dp.toPx()
    var glide: Job? = null
    val tapDrag = TapDragTracker(viewConfiguration.doubleTapMinTimeMillis,
        viewConfiguration.doubleTapTimeoutMillis, maxOf(viewConfiguration.touchSlop * 2, 32.dp.toPx()))
    var pendingClick: RemoteTouch.Click? = null
    var pendingClickJob: Job? = null
    fun takePendingClick(): RemoteTouch.Click? {
        pendingClickJob?.cancel()
        return pendingClick.also { pendingClick = null }
    }
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        glide?.cancel()
        if (down.isConsumed || down.type == PointerType.Mouse) {
            takePendingClick()?.let(emit)
            tapDrag.reset()
            return@awaitEachGesture
        }
        down.consume()
        val origins = currentEvent.changes.filter { it.pressed && it.type != PointerType.Mouse }
            .associate { it.id to it.position }.toMutableMap()
        val positions = origins.toMutableMap()
        val slop = viewConfiguration.touchSlop
        val trackpadSlop = minOf(slop, 4.dp.toPx())
        val longPress = viewConfiguration.longPressTimeoutMillis
        val matchedFingers = if (trackpad && tapDragEnabled)
            tapDrag.begin(down.uptimeMillis, down.position.x, down.position.y) else 0
        val firstClick = takePendingClick()
        val tapDragFingers = if (matchedFingers == 1 && firstClick == null) 0 else matchedFingers
        var deferredFirstClick = firstClick.takeIf { tapDragFingers == 1 }
        if (tapDragFingers != 1) firstClick?.let(emit)
        tapDrag.reset()
        var gesture = Gesture.Pending
        var completedTap = false
        var dragMoved = false
        var heldButtons = 0
        var holdStartedAt = down.uptimeMillis
        var tapCandidate = true
        var lifted = false
        var scrollAnchor: Offset? = null
        var scrollRemainder = 0f
        var previousPinchDistance = 0f
        var previousPinchCentroid = Offset.Zero
        val relative = RelativeMotion(preferences.sensitivity)
        val velocity = if (trackpad && preferences.momentum) VelocityTracker() else null
        velocity?.addPosition(down.uptimeMillis, down.position)
        var lastMoveAt = down.uptimeMillis
        fun move(delta: Offset, buttons: Int = 0) {
            val (dx, dy) = relative.add(delta.x, delta.y)
            if (dx != 0 || dy != 0) emit(RemoteTouch.Move(dx, dy, buttons))
        }
        try {
            while (true) {
                // A second stationary touch becomes a hold only after the normal
                // long-press deadline. Before that, extra fingers retain their
                // existing right-click/scroll/pinch classification without a click.
                val event = if (tapDragFingers > 0 && origins.size == tapDragFingers && gesture == Gesture.Pending && !lifted) {
                    val elapsed = currentEvent.changes.maxOf { it.uptimeMillis } - holdStartedAt
                    withTimeoutOrNull((longPress - elapsed).coerceAtLeast(1)) {
                        awaitPointerEvent(PointerEventPass.Initial)
                    }
                } else awaitPointerEvent(PointerEventPass.Initial)
                if (event == null) {
                    deferredFirstClick = null
                    gesture = Gesture.TrackpadDrag
                    heldButtons = tapDragFingers
                    emit(RemoteTouch.Hold(heldButtons))
                    continue
                }
                val changes = event.changes.filter { it.type != PointerType.Mouse }
                if (changes.isEmpty()) continue
                if (changes.any { it.isConsumed }) break
                val active = changes.filter { it.pressed }
                val joining = active.filter { !it.previousPressed }
                if (joining.isNotEmpty() && (lifted || gesture != Gesture.Pending)) break
                joining.forEach { origins[it.id] = it.position; holdStartedAt = it.uptimeMillis }
                changes.forEach { positions[it.id] = it.position; it.consume() }
                if (origins.size > 1) {
                    deferredFirstClick?.let(emit)
                    deferredFirstClick = null
                }
                if (origins.size > 3) break
                tapCandidate = tapCandidate && changes.all {
                    (it.position - (origins[it.id] ?: it.position)).getDistance() <= slop
                }

                if (active.isEmpty()) {
                    val releasedAt = changes.maxOf { it.uptimeMillis }
                    if (gesture == Gesture.Move && velocity != null && releasedAt - lastMoveAt <= 60) {
                        val measured = velocity.calculateVelocity()
                        val initial = Offset(measured.x, measured.y) * .016f
                        val magnitude = initial.getDistance()
                        if (magnitude.isFinite() && magnitude >= minGlideStep) {
                            glide = launch {
                                var step = initial * (maxGlideStep / magnitude).coerceAtMost(1f)
                                repeat(5) {
                                    delay(16)
                                    move(step)
                                    step *= .58f
                                }
                            }
                        }
                    }
                    val desktopSwipe = if (gesture == Gesture.Pending && origins.size == 3) {
                        val travel = origins.map { (id, start) -> (positions[id] ?: start) - start }
                        desktopSwipeDirection(travel.map {it.x}, travel.map {it.y}, maxOf(48.dp.toPx(), slop * 2))
                    } else null
                    if (desktopSwipe != null) emit(RemoteTouch.DesktopSwipe(desktopSwipe))
                    else if (gesture == Gesture.Pending && tapCandidate) {
                        val elapsed = releasedAt - down.uptimeMillis
                        when (origins.size) {
                            3 -> if (elapsed < longPress) emit(RemoteTouch.Keyboard)
                            2 -> if (trackpad && elapsed < longPress) {
                                emit(RemoteTouch.Click(down.position, right = true))
                                if (tapDragEnabled) {
                                    tapDrag.tapped(releasedAt, down.position.x, down.position.y, fingers = 2)
                                    completedTap = true
                                }
                            }
                            1 -> if (trackpad || insideDesktop(down.position)) {
                                val click = RemoteTouch.Click(down.position, right = elapsed >= longPress)
                                val first = deferredFirstClick
                                if (first != null) {
                                    emit(first)
                                    if (elapsed < longPress) emit(click)
                                } else if (trackpad && tapDragEnabled && elapsed < longPress) {
                                    // Wait until a possible second touch resolves. A drag must
                                    // send one button-down, since desktops recognize a double
                                    // click on the second press even before it is released.
                                    pendingClick = click
                                    tapDrag.tapped(releasedAt, down.position.x, down.position.y)
                                    completedTap = true
                                    pendingClickJob = launch {
                                        delay(viewConfiguration.doubleTapTimeoutMillis)
                                        pendingClick?.let(emit)
                                        pendingClick = null
                                    }
                                } else emit(click)
                            }
                        }
                    }
                    break
                }
                if (active.size < origins.size) {
                    lifted = true
                    if (gesture != Gesture.Pending) break
                    continue
                }

                val finger = active.first()
                if (origins.size == 1 && finger.position != finger.previousPosition) {
                    velocity?.addPosition(finger.uptimeMillis, finger.position)
                    lastMoveAt = finger.uptimeMillis
                }
                when (gesture) {
                    Gesture.Pending -> when {
                        active.size == 2 -> {
                            val distance = active[0].position.minus(active[1].position).getDistance()
                            val previousDistance = active[0].previousPosition.minus(active[1].previousPosition).getDistance()
                            if (previousPinchDistance == 0f) previousPinchDistance = previousDistance.takeIf { it > 1f } ?: distance
                            val delta = abs(distance - previousPinchDistance)
                            val travel = active.centroid { it.position } - active.centroid { origins.getValue(it.id) }
                            // A scale change wins over parallel two-finger scroll. The
                            // distance threshold avoids accidental zoom from finger jitter.
                            if (distance > 1f && delta > maxOf(8.dp.toPx(), previousPinchDistance * .035f)) {
                                if (!trackpad && !insideDesktop(active.centroid { it.position })) break
                                gesture = Gesture.Pinch
                                tapCandidate = false
                                previousPinchCentroid = active.centroid { it.position }
                                emit(RemoteTouch.Pinch(distance / previousPinchDistance, previousPinchCentroid))
                                previousPinchDistance = distance
                            } else if (trackpad && tapDragFingers == 2 && travel.getDistance() > trackpadSlop && active.all {
                                val deltaPosition = it.position - origins.getValue(it.id)
                                deltaPosition.x * travel.x + deltaPosition.y * travel.y > 0
                            }) {
                                gesture = Gesture.TrackpadDrag
                                heldButtons = 2
                                dragMoved = true
                                emit(RemoteTouch.Hold(heldButtons))
                                move(travel * (1f - trackpadSlop / travel.getDistance()), buttons = heldButtons)
                                continue
                            } else if (sameDirectionVertical(active, origins, travel, slop)) {
                                if (!trackpad && !insideDesktop(active.centroid { it.position })) break
                                gesture = Gesture.Scroll
                                scrollAnchor = active.centroid { origins.getValue(it.id) }.takeUnless { trackpad }
                            }
                        }
                        trackpad && active.size == 1 &&
                            (finger.position - down.position).getDistance() > trackpadSlop -> {
                            val travel = finger.position - down.position
                            heldButtons = if (tapDragFingers == 1) 1 else 0
                            gesture = if (heldButtons != 0) Gesture.TrackpadDrag else Gesture.Move
                            if (heldButtons != 0) {
                                deferredFirstClick = null
                                emit(RemoteTouch.Hold(heldButtons))
                                dragMoved = true
                            }
                            // Keep the displacement beyond the threshold even
                            // when Android delivered it in several samples.
                            move(travel * (1f - trackpadSlop / travel.getDistance()), buttons = heldButtons)
                            continue
                        }
                        !trackpad && active.size == 1 && !tapCandidate -> {
                            if (!insideDesktop(down.position) || !insideDesktop(finger.position)) break
                            // Direct touch manipulates the touched content, not
                            // a hovering pointer. Trackpad mode is used for hover.
                            gesture = Gesture.Drag
                            emit(RemoteTouch.Drag(down.position, first = true))
                        }
                    }
                    else -> Unit
                }
                when (gesture) {
                    Gesture.Pending -> Unit
                    Gesture.Move -> move(finger.position - finger.previousPosition)
                    Gesture.TrackpadDrag -> {
                        if (active.size != heldButtons) break // left=one finger, right=two
                        val position = active.centroid { it.position }
                        val previous = active.centroid { it.previousPosition }
                        val origin = active.centroid { origins.getValue(it.id) }
                        val travel = position - origin
                        if (dragMoved) move(position - previous, buttons = heldButtons)
                        else if (travel.getDistance() > trackpadSlop) {
                            dragMoved = true
                            move(travel * (1f - trackpadSlop / travel.getDistance()), buttons = heldButtons)
                        }
                    }
                    Gesture.Drag -> {
                        if (!insideDesktop(finger.position)) break
                        emit(RemoteTouch.Drag(finger.position, first = false))
                    }
                    Gesture.Scroll -> {
                        scrollRemainder += active.sumOf { (it.position.y - it.previousPosition.y).toDouble() }.toFloat() / active.size
                        val steps = (scrollRemainder / scrollStep).toInt().coerceIn(-120, 120)
                        if (steps != 0) {
                            emit(RemoteTouch.Scroll(steps, scrollAnchor))
                            scrollAnchor = null
                            scrollRemainder -= steps * scrollStep
                        }
                    }
                    Gesture.Pinch -> {
                        if (active.size != 2) break
                        val distance = active[0].position.minus(active[1].position).getDistance()
                        if (previousPinchDistance > 1f && distance > 1f) {
                            val centroid = active.centroid { it.position }
                            emit(RemoteTouch.Pinch(distance / previousPinchDistance, centroid, centroid - previousPinchCentroid))
                            previousPinchDistance = distance
                            previousPinchCentroid = centroid
                        }
                    }
                }
            }
        } finally {
            if (!completedTap) tapDrag.reset()
            if (gesture == Gesture.Drag || gesture == Gesture.TrackpadDrag) emit(RemoteTouch.Release)
            if (gesture == Gesture.Pinch) emit(RemoteTouch.PinchEnd)
        }
    }
}

private inline fun List<PointerInputChange>.centroid(point: (PointerInputChange) -> Offset): Offset =
    fold(Offset.Zero) { sum, change -> sum + point(change) } / size.toFloat()

private fun sameDirectionVertical(
    active: List<PointerInputChange>, origins: Map<androidx.compose.ui.input.pointer.PointerId, Offset>,
    travel: Offset, slop: Float,
): Boolean = abs(travel.y) > slop && abs(travel.y) > abs(travel.x) && active.all {
    (it.position.y - origins.getValue(it.id).y) * travel.y > 0
}
