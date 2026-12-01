package io.omaremote.android

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES20
import android.view.TextureView
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/** SDK GPU rendering inside Android's normal compositing tree. Unlike a
 * separate SurfaceView layer, the texture obeys Compose menu clipping/z-order.
 * No frame-to-Bitmap conversion or pixel readback occurs during normal use.
 */
internal class NativeDesktopView(context:Context) : TextureView(context), VideoSink {
    private val renderer=EglRenderer("OmaremoteDesktop")
    private val released=AtomicBoolean()
    private var initialized=false
    private val receivedFrames=AtomicLong()
    private val textureUpdates=AtomicLong()
    private val decodedSize=AtomicLong()
    private val drawnSize=AtomicLong()
    private val renderedFrames=AtomicLong()
    private val diagnosticRequested=AtomicBoolean()
    private var bufferWidth=0
    private var bufferHeight=0
    private var receiveDiagnostics:()->Map<String,Number> = {emptyMap()}

    internal data class RenderSnapshot(val viewWidth:Int,val viewHeight:Int,
        val bufferWidth:Int,val bufferHeight:Int,val decodedWidth:Int,val decodedHeight:Int,
        val receivedFrames:Long,val textureUpdates:Long,val drawnWidth:Int,val drawnHeight:Int,val renderedFrames:Long,
        val inbound:Map<String,Number>)

    /** Numeric diagnostics for the owned-device acceptance harness; no pixels. */
    fun renderSnapshot():RenderSnapshot {
        val decoded=decodedSize.get()
        val drawn=drawnSize.get()
        diagnosticRequested.set(true)
        return RenderSnapshot(width,height,bufferWidth,bufferHeight,
            (decoded ushr 32).toInt(),decoded.toInt(),receivedFrames.get(),textureUpdates.get(),
            (drawn ushr 32).toInt(),drawn.toInt(),renderedFrames.get(),receiveDiagnostics())
    }

    private fun sizeSurface(surface:SurfaceTexture,width:Int,height:Int) {
        bufferWidth=width;bufferHeight=height
        surface.setDefaultBufferSize(width,height)
    }

    fun initialize(shared:EglBase.Context,diagnostics:()->Map<String,Number> = {emptyMap()},firstFrame:()->Unit) {
        check(!initialized)
        renderer.init(shared,EglBase.CONFIG_PLAIN,GlRectDrawer())
        val viewport=IntArray(4)
        renderer.addRenderListener {
            renderedFrames.incrementAndGet()
            if(diagnosticRequested.getAndSet(false)) {
                GLES20.glGetIntegerv(GLES20.GL_VIEWPORT,viewport,0)
                drawnSize.set((viewport[2].toLong() shl 32) or (viewport[3].toLong() and 0xffffffffL))
            }
        }
        val first=AtomicBoolean()
        initialized=true
        receiveDiagnostics=diagnostics
        isOpaque=true
        isFocusable=false
        importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO
        surfaceTextureListener=object:SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface:SurfaceTexture,width:Int,height:Int) {
                if(!released.get()) {
                    sizeSurface(surface,width,height)
                    renderer.createEglSurface(surface)
                    renderer.setLayoutAspectRatio(width.toFloat()/height)
                }
            }
            override fun onSurfaceTextureSizeChanged(surface:SurfaceTexture,width:Int,height:Int) {
                if(!released.get() && width>0 && height>0) {
                    sizeSurface(surface,width,height)
                    renderer.setLayoutAspectRatio(width.toFloat()/height)
                }
            }
            override fun onSurfaceTextureDestroyed(surface:SurfaceTexture):Boolean {
                // Retain until the render thread has stopped using this EGL
                // surface. Never block the UI waiting on a decoder/GPU fence.
                renderer.releaseEglSurface {surface.release()}
                return false
            }
            override fun onSurfaceTextureUpdated(surface:SurfaceTexture) {
                textureUpdates.incrementAndGet()
                if(!released.get() && first.compareAndSet(false,true))firstFrame()
            }
        }
    }

    override fun onFrame(frame:VideoFrame) {if(initialized && !released.get()) {
        decodedSize.set((frame.rotatedWidth.toLong() shl 32) or (frame.rotatedHeight.toLong() and 0xffffffffL))
        receivedFrames.incrementAndGet()
        renderer.onFrame(frame)
    }}
    fun release() {
        if(released.compareAndSet(false,true) && initialized)
            DesktopResourceCleanup.submit { renderer.release() }
    }
}
