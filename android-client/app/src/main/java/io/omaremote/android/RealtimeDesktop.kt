package io.omaremote.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.webrtc.VideoSink
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf

/** One authenticated desktop lease, decoder and renderer lifecycle. */
internal class RealtimeDesktop(
    private val context: Context,
    private val address: String,
    private val token: String,
    private val fingerprint: String,
    private val isCurrent: () -> Boolean,
    private val onLease: (String) -> Boolean,
    private val onSurface: (RealtimeDesktop) -> Unit,
    private val onReady: (RealtimeDesktop) -> Unit,
    private val onInterrupted: () -> Unit,
    private val onFailure: (Exception) -> Unit,
    private val heartbeatBody: (String) -> String = { "{}" },
    private val onStartupTicket: (String) -> Boolean = { true },
    private val resumeSession: String? = null,
    private val requestedQuality: VideoQuality = VideoQuality.BALANCED,
    private val lockOnDisconnect: Boolean = context.getSharedPreferences("omaremote",Context.MODE_PRIVATE).getBoolean("lock_on_exit",true),
) : Closeable {
    @Volatile var appliedQuality: VideoQuality? = null; private set
    @Volatile var hostDetails = HostDetails("Unknown OS", null); private set
    @Volatile private var hostDetailsSupported = false
    @Volatile var width = 0; private set
    @Volatile var height = 0; private set
    @Volatile var layoutAcknowledgedAtMillis = 0L; private set
    @Volatile var browserWindowSupported = false; private set
    @Volatile var cursorTrackingSupported = false; private set
    @Volatile var relativeDragSupported = false; private set
    var cursorPosition by mutableStateOf<Pair<Int,Int>?>(null); private set
    var cursorRevision by mutableStateOf(0L); private set
    private fun publishCursor(point:Pair<Int,Int>) {cursorPosition=point;cursorRevision++}
    private val cursorFollowPolicy = CursorFollowPolicy()
    private var pendingHostCursor: Pair<Int,Int>? = null
    private var pendingHostCursorShouldFollow = false
    private val reconcileHostCursor = Runnable {
        if(!closed.get() && isCurrent()) pendingHostCursor?.let { point ->
            val cursor=frameCursor ?: DesktopCursor(width,height,point.first,point.second).also {frameCursor=it}
            cursor.at(point.first,point.second)
            if(pendingHostCursorShouldFollow) {cursorFollowPolicy.acceptExternalMotion();publishCursor(point)}
            pendingHostCursor=null
            pendingHostCursorShouldFollow=false
        }
    }
    @Volatile var initialCursor: Pair<Int,Int>? = null; private set
    @Volatile var frameCursor: DesktopCursor? = null; private set
    @Volatile private var lease = ""
    private val main = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean()
    private val failed = AtomicBoolean()
    private val requestedClose = AtomicBoolean()
    private val firstFrame = AtomicBoolean()
    private val rendered = AtomicBoolean()
    private val controlReady = AtomicBoolean()
    private val ready = AtomicBoolean()
    private val initialReadyLogged = AtomicBoolean()
    @Volatile private var failureStage = "health"
    @Volatile private var mediaRequestAtMillis = 0L
    private val startedAtMillis = AtomicLong()
    @Volatile private var healthMillis = 0L
    @Volatile private var policyMillis = 0L
    @Volatile private var receiverSetupMillis = 0L
    private val renderReadyAtMillis = AtomicLong()
    private val firstDecodedAtMillis = AtomicLong()
    private val firstRenderedAtMillis = AtomicLong()
    private val controlReadyAtMillis = AtomicLong()
    private val engine = AtomicReference<RealtimeVideoReceiver?>()
    private val renderer = AtomicReference<NativeDesktopView?>()
    private val views = HashSet<NativeDesktopView>() // main-thread owned
    private val signals = LinkedBlockingQueue<JSONObject>(256)
    private val transport = ControlTransport()
    private val cancellation = PendingSessionClose()
    init { cancellation.preferLock(lockOnDisconnect) }
    private val pending = ConcurrentHashMap<Long, (Result<Unit>) -> Unit>()
    val inputRouteIdentity = Any()
    private val slots = Semaphore(16)
    private val sequence = AtomicLong()
    private val timers = ScheduledThreadPoolExecutor(1) { Thread(it,"omaremote-media-timeouts").apply { isDaemon=true } }.apply { removeOnCancelPolicy=true }
    private val interruptedAt = AtomicLong()
    private val lastFrameAt = AtomicLong()
    private val videoFlowDiagnostics = VideoFlowDiagnostics()
    private var lastFlowSampleAt = 0L // signaling thread only

    fun start() {
        Thread({ run() },"omaremote-media-signaling").apply { isDaemon=true;start() }
    }

    private fun run() {
        var cleanup:Result<Unit>?=null
        var startupTicket: String? = null
        startedAtMillis.set(android.os.SystemClock.elapsedRealtime())
        try {
            failureStage = "health"
            val health=HostTransport.open(address,"/health",fingerprint).apply {connectTimeout=3000;readTimeout=3000}
            var exitPolicySupported=false
            var qualitySupported=false
            var ticketsSupported=false
            try {
                if(health.responseCode!=200)throw HostResponseFailure(health.responseCode,ConnectionStage.DESKTOP)
                val payload=JSONObject(health.inputStream.use(::readRegistrationBody))
                hostDetails=HostDetails.from(payload.opt("platform"),payload.opt("version"))
                val capabilities=payload.optJSONObject("capabilities")
                ticketsSupported=capabilities?.opt("startup_ticket_v1")==true
                hostDetailsSupported=capabilities?.opt("host_info")==true
                val profiles=capabilities?.optJSONArray("video_quality_profiles")
                qualitySupported=profiles != null && (0 until profiles.length()).any {profiles.opt(it)==requestedQuality.id}
                exitPolicySupported=capabilities?.opt("disconnect_lock_policy")==true
                browserWindowSupported=capabilities?.opt("browser_new_window_v1")==true
                cursorTrackingSupported=capabilities?.opt("cursor_tracking_v1")==true
                relativeDragSupported = capabilities?.opt("relative_drag_v1") == true
            } finally {health.disconnect()}
            healthMillis=android.os.SystemClock.elapsedRealtime()-startedAtMillis.get()
            if(closed.get() || !isCurrent())return
            if (ticketsSupported) {
                failureStage = "media_prepare"
                val ticket = prepareStartupTicket(address, fingerprint, token)
                startupTicket = ticket
                if (closed.get() || !isCurrent() || !onStartupTicket(ticket)) return
            }
            fun startMedia(): JSONObject {
                failureStage = "media_start"
                mediaRequestAtMillis = android.os.SystemClock.elapsedRealtime()
                val request=JSONObject()
                startupTicket?.let { request.put("startup_ticket", it) }
                if(qualitySupported)request.put("video_quality_profile",requestedQuality.id)
                if(exitPolicySupported)request.put("lock_on_disconnect",lockOnDisconnect)
                if(cursorTrackingSupported)request.put("cursor_tracking",true)
                val connection = HostTransport.open(address,"/media/start",fingerprint).apply {
                    requestMethod="POST";doOutput=true;connectTimeout=3000;readTimeout=8000
                    setRequestProperty("Authorization","Bearer $token")
                    resumeSession?.let { setRequestProperty("X-Omaremote-Session", validatedSessionId(it)) }
                }
                return try {
                    if (closed.get() || !isCurrent() || !cancellation.requestStarted()) {
                        throw java.util.concurrent.CancellationException("Startup cancelled before request")
                    }
                    connection.outputStream.use { it.write(request.toString().toByteArray(StandardCharsets.UTF_8)) }
                    if(connection.responseCode != 200) {
                        val code=runCatching { connection.errorStream?.use { JSONObject(readRegistrationBody(it)).optString("error") } }.getOrNull().orEmpty()
                        if(mediaStartRejectedBeforeLease(connection.responseCode,code) && resumeSession==null)
                            cancellation.rejectedBeforeLease()
                        throw HostResponseFailure(connection.responseCode,ConnectionStage.DESKTOP,code)
                    }
                    JSONObject(connection.inputStream.use(::readRegistrationBody))
                } finally { connection.disconnect() }
            }
            val data = startMedia()
            val acknowledgedAt = android.os.SystemClock.elapsedRealtime()
            val acceptedLease = validatedSessionId(data.getString("session"))
            if (startupTicket != null && acceptedLease != startupTicket) throw InvalidRegistrationResponse()
            lease = acceptedLease
            if(closed.get() || !isCurrent() || !onLease(lease)) {
                cleanup=runCatching {
                    transport.post(address,fingerprint,token,lease,"/session/close",if(cancellation.lockOnClose())"{}" else "{\"lock\":false}")
                    Unit
                }
                close();return
            }
            if(exitPolicySupported && data.opt("lock_on_disconnect")!=lockOnDisconnect)throw InvalidRegistrationResponse()
            if(qualitySupported) {
                if(data.opt("video_quality_profile")!=requestedQuality.id)throw InvalidRegistrationResponse()
                appliedQuality=requestedQuality
            }
            width=data.getInt("width");height=data.getInt("height")
            check(width in 2..4096 && height in 2..4096 && data.optString("transport")=="webrtc")
            // Native desktop only. Never accept an unexpected managed layout.
            if(data.has("desktop_layout") && !data.isNull("desktop_layout"))throw InvalidRegistrationResponse()
            layoutAcknowledgedAtMillis=acknowledgedAt
            data.optJSONObject("cursor")?.takeIf {cursorTrackingSupported}?.let {pointer ->
                optionalCursor(pointer.opt("x"),pointer.opt("y"),width,height)?.let { point ->
                    initialCursor=point
                    frameCursor=DesktopCursor(width,height,point.first,point.second)
                    main.post { if(!closed.get() && isCurrent())publishCursor(point) }
                }
            }
            failureStage = "receiver_setup"
            val receiverStartedAt = android.os.SystemClock.elapsedRealtime()
            val receiver = RealtimeVideoReceiver(context, VideoSink { frame ->
                if(!closed.get() && isCurrent()) {
                    if(frame.rotatedWidth != width || frame.rotatedHeight != height) { fail(RealtimeConnectionFailure());return@VideoSink }
                    lastFrameAt.set(System.nanoTime())
                    renderer.get()?.onFrame(frame)
                    if(firstFrame.compareAndSet(false,true))firstDecodedAtMillis.set(android.os.SystemClock.elapsedRealtime())
                    interruptedAt.set(0)
                    notifyReady()
                }
            }, signal={ message ->
                val value=when(message) {
                    is RtcSignal.Answer -> JSONObject().put("type","answer").put("sdp",message.sdp)
                    is RtcSignal.Candidate -> JSONObject().put("type","candidate").put("line",message.line).put("candidate",message.candidate)
                }
                if(!signals.offer(value))fail(RealtimeConnectionFailure())
            }, state={ value ->
                if(!closed.get())when(value) {
                    RealtimeState.FAILED -> fail(RealtimeConnectionFailure())
                    RealtimeState.CONTROL_READY -> { controlReadyAtMillis.compareAndSet(0,android.os.SystemClock.elapsedRealtime());controlReady.set(true);notifyReady() }
                    RealtimeState.INTERRUPTED -> {
                        ready.set(false)
                        interruptedAt.compareAndSet(0,System.nanoTime())
                        main.post { if(!closed.get() && isCurrent())onInterrupted() }
                    }
                    else -> Unit
                }
            }, controlMessage=::acknowledge)
            receiverSetupMillis = android.os.SystemClock.elapsedRealtime() - receiverStartedAt
            engine.set(receiver)
            if(closed.get()) { receiver.close();return }
            main.post { if(!closed.get() && isCurrent())onSurface(this) }
            var heartbeat=System.nanoTime()
            val connectedBy=System.nanoTime()+TimeUnit.SECONDS.toNanos(12)
            while(!closed.get() && isCurrent()) {
                while(true) {
                    val value=signals.poll()?:break
                    failureStage = "signal_send"
                    transport.post(address,fingerprint,token,lease,"/media/signal",value.toString())
                }
                failureStage = "signal_events"
                val text=transport.events(address,fingerprint,token,lease)
                val parser=JSONTokener(text)
                val values=parser.nextValue()
                check(values is JSONArray && parser.nextClean()==0.toChar())
                for(index in 0 until values.length()) {
                    val event=values.getJSONObject(index)
                    when(event.getString("type")) {
                        "offer" -> receiver.acceptOffer(event.getString("sdp"))
                        "candidate" -> receiver.addCandidate(null,event.getInt("line"),event.getString("candidate"))
                        "cursor" -> {
                            if(!cursorTrackingSupported)throw InvalidRegistrationResponse()
                            // Optional telemetry must never tear down healthy video.
                            val point=optionalCursor(event.opt("x"),event.opt("y"),width,height) ?: continue
                            main.post {
                                if(!closed.get() && isCurrent()) {
                                    pendingHostCursor=point
                                    main.removeCallbacks(reconcileHostCursor)
                                    val now=android.os.SystemClock.elapsedRealtime()
                                    val motion=cursorFollowPolicy.hostMotion(now,point)
                                    if(motion==CursorFollowPolicy.HostMotion.ECHO && cursorFollowPolicy.hasPredictions()) {
                                        // An older echoed point must not replace the newer
                                        // local cursor used as the next movement origin.
                                        pendingHostCursor=null
                                        return@post
                                    }
                                    pendingHostCursorShouldFollow=motion!=CursorFollowPolicy.HostMotion.ECHO
                                    if(motion==CursorFollowPolicy.HostMotion.FOLLOW) {
                                        reconcileHostCursor.run()
                                    } else {
                                        // Reconcile prediction after quiet without panning under
                                        // a stationary click in response to our own input echo.
                                        main.postDelayed(reconcileHostCursor,cursorFollowPolicy.quietRemaining(now))
                                    }
                                }
                            }
                        }
                        "state" -> if(event.optString("state")=="failed")throw RealtimeConnectionFailure()
                        else -> throw RealtimeConnectionFailure()
                    }
                }
                val now=System.nanoTime()
                // Keep existing deadlines; fixed stage codes distinguish a network
                // read timeout from decoder starvation without logging exception text.
                if((!firstFrame.get() || !rendered.get() || !controlReady.get()) && now>connectedBy) {
                    failureStage = "startup_deadline"
                    throw VideoDeliveryFailure(videoFlowDiagnostics.deliveryIssue(android.os.SystemClock.elapsedRealtime()))
                }
                // Startup needs the same evidence as an established video stall:
                // no decoded frame must not suppress transport diagnostics.
                if(shouldSampleVideoFlow(requestedClose.get(), firstFrame.get(),
                    TimeUnit.NANOSECONDS.toMillis(now-lastFrameAt.get()),
                    TimeUnit.NANOSECONDS.toMillis(connectedBy-now),
                    TimeUnit.NANOSECONDS.toMillis(now-lastFlowSampleAt))) {
                    lastFlowSampleAt=now
                    engine.get()?.sampleStatistics(videoFlowDiagnostics::observe)
                }
                if(firstFrame.get() && now-lastFrameAt.get()>TimeUnit.SECONDS.toNanos(3)) {
                    failureStage = "video_stall"
                    throw VideoDeliveryFailure(videoFlowDiagnostics.deliveryIssue(android.os.SystemClock.elapsedRealtime()))
                }
                if(interruptedAt.get()!=0L && now-interruptedAt.get()>TimeUnit.SECONDS.toNanos(3)) {
                    failureStage = "transport_interrupted"
                    throw SocketTimeoutException("Real-time desktop timed out")
                }
                if(now-heartbeat>TimeUnit.SECONDS.toNanos(3)) {
                    failureStage = "heartbeat"
                    transport.post(address,fingerprint,token,lease,"/session/heartbeat",heartbeatBody(lease))
                    heartbeat=now
                }
                // A queued answer/candidate wakes signaling immediately. The
                // idle bound stays unchanged; no 20/200ms sleep delays a signal.
                signals.poll(if(firstFrame.get())200 else 20,TimeUnit.MILLISECONDS)?.let {
                    if(!closed.get() && isCurrent()) {
                        failureStage = "signal_send"
                        transport.post(address,fingerprint,token,lease,"/media/signal",it.toString())
                    }
                }
            }
        } catch(error:Exception) {
            val ticket = startupTicket
            if (lease.isEmpty() && ticket != null && cancellation.mayHaveStarted()) {
                cleanup = runCatching { cancelStartupTicket(address, fingerprint, token, ticket) }
                cancellation.finish(cleanup)
            }
            fail(error)
        } finally {
            transport.close()
            cancellation.finish(cleanup)
        }
    }

    /** One explicit authenticated read after connection. No background polling. */
    fun readHostDetails(result: (HostDetails) -> Unit) {
        Thread({
            val details = if (hostDetailsSupported && !closed.get() && isCurrent()) runCatching {
                val connection=HostTransport.open(address,"/host/info",fingerprint).apply {
                    connectTimeout=3000;readTimeout=3000
                    setRequestProperty("Authorization","Bearer $token")
                }
                try {
                    check(connection.responseCode==200)
                    val data=JSONObject(connection.inputStream.use(::readRegistrationBody))
                    check(data.opt("version")==1)
                    HostDetails.from(data.opt("os_name"),data.opt("host_version"),data.opt("cpu_model"),data.opt("memory_total_mib"))
                } finally { connection.disconnect() }
            }.getOrDefault(hostDetails) else hostDetails
            main.post { if(!closed.get() && isCurrent())result(details) }
        },"omaremote-host-details").apply {isDaemon=true;start()}
    }

    fun sampleStatistics(result: (Map<String, Number>) -> Unit) {
        if(closed.get() || !isCurrent())return
        engine.get()?.sampleStatistics { values ->
            main.post { if(!closed.get() && isCurrent())result(values) }
        }
    }

    /** Main-thread local prediction wins over delayed server cursor echoes. */
    fun noteLocalCursor(x:Int,y:Int) {
        noteLocalViewInteraction()
        cursorFollowPolicy.localCursor(android.os.SystemClock.elapsedRealtime(),x to y)
        // New local input supersedes older deferred host telemetry.
        main.removeCallbacks(reconcileHostCursor)
        pendingHostCursor=null
        pendingHostCursorShouldFollow=false
        frameCursor?.at(x,y)
    }

    fun noteLocalViewInteraction() {
        cursorFollowPolicy.localInteraction(android.os.SystemClock.elapsedRealtime())
        main.removeCallbacks(reconcileHostCursor)
        if(pendingHostCursor!=null)main.postDelayed(reconcileHostCursor,CursorFollowPolicy.QUIET_MS)
    }

    /** Called by the existing ordered input worker, never the UI thread. */
    fun input(body:String, callback:(Result<Unit>)->Unit) {
        if(closed.get() || !isCurrent()) { callback(Result.failure(java.util.concurrent.CancellationException()));return }
        if(!slots.tryAcquire(2,TimeUnit.SECONDS)) { callback(Result.failure(SocketTimeoutException("Input acknowledgements stalled")));return }
        val id=sequence.incrementAndGet()
        pending[id]=callback
        if(closed.get()) { complete(id,Result.failure(java.util.concurrent.CancellationException()));return }
        try {
            val bytes=JSONObject().put("id",id).put("path","/input").put("body",JSONObject(body)).toString().toByteArray(StandardCharsets.UTF_8)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            timers.schedule({ complete(id,Result.failure(SocketTimeoutException("Input was not acknowledged"))) },3,TimeUnit.SECONDS)
            engine.get()?.sendControl(bytes, claim = {
                // computeIfPresent and timeout removal serialize on this ID.
                // Once claimed, an absent acknowledgement is still uncertain.
                if (!isCurrent()) false else {
                    var claimed = false
                    pending.computeIfPresent(id) { _, current ->
                        claimed = !closed.get() && System.nanoTime() - deadline < 0
                        current
                    }
                    claimed
                }
            }) { accepted -> if(!accepted)complete(id,Result.failure(IOException("Input channel unavailable"))) }
                ?: complete(id,Result.failure(IOException("Input channel unavailable")))
        } catch(error:Exception) { complete(id,Result.failure(error)) }
    }

    private fun acknowledge(bytes:ByteArray) {
        try {
            val value=JSONObject(bytes.toString(StandardCharsets.UTF_8))
            check(value.getString("type")=="control-result")
            val status=value.getInt("status")
            complete(value.getLong("id"),if(status in 200..299)Result.success(Unit) else Result.failure(HostResponseFailure(status,ConnectionStage.DESKTOP)))
        } catch(_:Exception) { fail(RealtimeConnectionFailure()) }
    }

    private fun complete(id:Long,result:Result<Unit>) {
        val callback=pending.remove(id)?:return
        slots.release()
        callback(result)
    }

    fun createRenderer(context:Context):NativeDesktopView {
        val view=NativeDesktopView(context)
        val receiver=engine.get()
        views.add(view)
        if(receiver!=null && !closed.get()) {
            view.initialize(receiver.sharedEglContext,{
                // Numeric monotonic timestamps, read only when diagnostics are
                // requested. No frame copies, network traffic or polling here.
                receiver.diagnostics() + mapOf("mediaRequestAtMs" to mediaRequestAtMillis,
                    "mediaAckAtMs" to layoutAcknowledgedAtMillis,
                    "renderReadyAtMs" to renderReadyAtMillis.get(),
                    "firstDecodedAtMs" to firstDecodedAtMillis.get(),
                    "firstRenderedAtMs" to firstRenderedAtMillis.get(),
                    "controlReadyAtMs" to controlReadyAtMillis.get())
            }) {firstRenderedAtMillis.compareAndSet(0,android.os.SystemClock.elapsedRealtime());rendered.set(true);notifyReady()}
            renderer.getAndSet(view)?.let(::releaseRenderer)
        }
        return view
    }

    private fun notifyReady() {
        if(firstFrame.get() && rendered.get() && controlReady.get() && ready.compareAndSet(false,true)) {
            renderReadyAtMillis.set(android.os.SystemClock.elapsedRealtime())
            // One bounded numeric diagnostic per ready event; no host/device
            // identity, credentials, SDP or frame contents are logged.
            if (initialReadyLogged.compareAndSet(false,true)) {
                android.util.Log.i("OmaremoteSession", "event=stream_ready mode=${if(resumeSession == null) "connect" else "replace"} health_ms=$healthMillis policy_ms=$policyMillis receiver_ms=$receiverSetupMillis total_ms=${renderReadyAtMillis.get()-startedAtMillis.get()} media_ack_ms=${layoutAcknowledgedAtMillis-mediaRequestAtMillis} first_frame_ms=${firstDecodedAtMillis.get()-layoutAcknowledgedAtMillis} render_ms=${firstRenderedAtMillis.get()-layoutAcknowledgedAtMillis} control_ms=${controlReadyAtMillis.get()-layoutAcknowledgedAtMillis}")
            }
            main.post { if(!closed.get() && isCurrent())onReady(this) }
        }
    }
    fun releaseRenderer(view:NativeDesktopView) {
        renderer.compareAndSet(view,null)
        if(views.remove(view))view.release()
    }

    private fun fail(error:Exception) {
        if(closed.get() || !failed.compareAndSet(false,true))return
        if (requestedClose.get() || !isCurrent()) {
            android.util.Log.i("OmaremoteSession", "event=stream_ended reason=${if(requestedClose.get()) "disconnect_requested" else "superseded"}")
            close()
            return
        }
        val frameAgeMs = if(firstFrame.get()) TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-lastFrameAt.get()) else -1
        val flow = videoFlowDiagnostics.describe(android.os.SystemClock.elapsedRealtime())
        android.util.Log.w("OmaremoteSession", "event=stream_failed stage=$failureStage cause=${error.javaClass.simpleName} socket_error=${socketFailureCategory(error)} http_phase=${transport.failurePhase} receiver=${engine.get()?.lastFailure ?: "NONE"} ice=${engine.get()?.iceState ?: "UNKNOWN"} decoded_seen=${firstFrame.get()} rendered=${rendered.get()} control_ready=${controlReady.get()} frame_age_ms=$frameAgeMs $flow")
        close()
        main.post { if(isCurrent() && !requestedClose.get())onFailure(error) }
    }

    // Mark intent before the host is asked to close. Its event channel can end
    // before the close ACK arrives, while this generation is deliberately current.
    fun requestClose(lock:Boolean) {
        requestedClose.set(true)
        cancellation.preferLock(lock)
    }

    fun startupMayNeedCleanup():Boolean = cancellation.mayHaveStarted()

    fun cancelPending(lock:Boolean,onComplete:(Result<Unit>)->Unit) {
        // Bound the UI wait even if a peer trickles a response indefinitely.
        // A late lease still follows cleanup; it cannot replace this failure
        // with a false success after the user has already been notified.
        val deadline=Runnable {cancellation.finish(Result.failure(SocketTimeoutException("Cancelled connection cleanup timed out")))}
        main.postDelayed(deadline,20000)
        cancellation.cancel(lock) { result ->
            main.removeCallbacks(deadline)
            main.post {onComplete(result)}
        }
        close()
    }

    override fun close() {
        if(!closed.compareAndSet(false,true))return
        pending.keys.toList().forEach { complete(it,Result.failure(java.util.concurrent.CancellationException())) }
        timers.shutdownNow()
        main.post {
            main.removeCallbacks(reconcileHostCursor)
            pendingHostCursor=null
            views.toList().forEach(::releaseRenderer)
            engine.getAndSet(null)?.let { receiver ->
                // Renderer release operations were queued above; their shared
                // parent context cannot be released ahead of them.
                DesktopResourceCleanup.submit { receiver.close() }
            }
        }
    }
}

internal class RealtimeConnectionFailure : IOException("Secure desktop media failed")

/** Cursor telemetry is optional: reject the position, not the accepted video lease. */
internal fun optionalCursor(x:Any?,y:Any?,width:Int,height:Int):Pair<Int,Int>? =
    try { validatedCursor(x,y,width,height) } catch(_:InvalidRegistrationResponse) { null }

/** Typed, bounded coordinates only; malformed telemetry never becomes input. */
internal fun validatedCursor(x:Any?,y:Any?,width:Int,height:Int):Pair<Int,Int> {
    if(x !is Int || y !is Int || x !in 0 until width || y !in 0 until height)throw InvalidRegistrationResponse()
    return x to y
}
