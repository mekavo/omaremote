package io.omaremote.android

import android.content.Context
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import org.webrtc.*

/** Receive-only native media engine. Callers must bind signaling to the pinned,
 * authenticated host session before accepting an offer. This engine never
 * authenticates users, chooses hosts, captures media, or bypasses session locks.
 * Signal/state callbacks execute off the UI thread; VideoSink follows WebRTC's
 * borrowed-frame ownership contract.
 */
internal class RealtimeVideoReceiver(
    context: Context,
    private val sink: VideoSink,
    private val signal: (RtcSignal) -> Unit,
    private val state: (RealtimeState) -> Unit,
    private val controlMessage: (ByteArray) -> Unit = {},
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "omaremote-realtime").apply { isDaemon = true } }
    private val egl: EglBase
    private val factory: PeerConnectionFactory
    val supportedVideoCodecs: Set<String>
    @Volatile var iceState = "NEW"; private set
    private var peer: PeerConnection? = null
    private var track: VideoTrack? = null
    private var channel: DataChannel? = null
    private val pendingIce = ArrayList<IceCandidate>()
    private var remoteSet = false
    private var offered = false
    @Volatile var lastFailure: RealtimeFailure? = null
        private set
    private val frameSink = VideoSink { frame -> if (!closed.get()) sink.onFrame(frame) }
    val sharedEglContext: EglBase.Context get() = egl.eglBaseContext
    private var localDescriptionSent = false
    private val localIce = ArrayList<IceCandidate>()
    @Volatile private var receiveNumbers:Map<String,Number> = emptyMap()

    /** Explicitly sampled numeric diagnostics; never exports SDP or addresses. */
    fun diagnostics():Map<String,Number> {
        sampleStatistics {}
        return receiveNumbers
    }

    fun sampleStatistics(result: (Map<String, Number>) -> Unit) {
        dispatch {
            peer?.getStats { report ->
                val inbound=report.statsMap.values.firstOrNull {
                    it.type=="inbound-rtp" && (it.members["kind"]=="video" || it.members["mediaType"]=="video")
                }
                val keys=setOf("framesReceived","framesDecoded","framesDropped","keyFramesDecoded",
                    "bytesReceived","packetsReceived","packetsLost","jitter","nackCount","pliCount",
                    "totalDecodeTime","freezeCount","totalFreezesDuration")
                val values = inbound?.members?.filter {it.key in keys && it.value is Number}
                    ?.mapValues {it.value as Number}?.toMutableMap() ?: mutableMapOf()
                val transport = report.statsMap.values.firstOrNull { it.type == "transport" && it.members["selectedCandidatePairId"] is String }
                val pair = (transport?.members?.get("selectedCandidatePairId") as? String)?.let { report.statsMap[it] }
                    ?: report.statsMap.values.firstOrNull { it.type == "candidate-pair" && it.members["nominated"] == true && it.members["state"] == "succeeded" }
                values["selectedPair"] = if(pair != null) 1 else 0
                // Fixed numeric codes only; never export candidate addresses/IDs.
                values["pairState"] = when(pair?.members?.get("state")) {
                    "frozen" -> 1; "waiting" -> 2; "in-progress" -> 3
                    "failed" -> 4; "succeeded" -> 5; else -> 0
                }
                values["dtlsState"] = when(transport?.members?.get("dtlsState")) {
                    "new" -> 1; "connecting" -> 2; "connected" -> 3
                    "closed" -> 4; "failed" -> 5; else -> 0
                }
                (transport?.members?.get("bytesReceived") as? Number)?.let { values["transportBytesReceived"] = it }
                (pair?.members?.get("currentRoundTripTime") as? Number)?.let { values["roundTripTimeSeconds"] = it }
                values["sampleTimeMs"] = android.os.SystemClock.elapsedRealtime()
                if (!closed.get()) {
                    receiveNumbers = values.toMap()
                    result(receiveNumbers)
                }
            }
        }
    }

    init {
        initialize(context.applicationContext)
        egl = EglBase.create()
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        supportedVideoCodecs = factory.getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs.map { it.name }.toSet()
        dispatch {
            val configuration = PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            }
            peer = factory.createPeerConnection(configuration, observer())
            if (peer == null) fail(RealtimeFailure.FACTORY) else state(RealtimeState.NEGOTIATING)
        }
    }

    fun acceptOffer(sdp: String) {
        require(sdp.toByteArray().size in 1..131072 && !sdp.contains('\u0000'))
        dispatch {
            if (offered) { fail(RealtimeFailure.DUPLICATE_OFFER); return@dispatch }
            offered = true
            peer?.setRemoteDescription(sdpObserver(onSet = {
                remoteSet = true
                pendingIce.forEach { peer?.addIceCandidate(it) }; pendingIce.clear()
                peer?.createAnswer(sdpObserver(onCreate = { answer ->
                    if (answer.description.lineSequence().any { it.startsWith("m=video 0 ") }) {
                        fail(RealtimeFailure.UNSUPPORTED_VIDEO); return@sdpObserver
                    }
                    peer?.setLocalDescription(sdpObserver(onSet = {
                        signal(RtcSignal.Answer(answer.description))
                        localDescriptionSent = true
                        localIce.forEach { signal(RtcSignal.Candidate(it.sdpMid,it.sdpMLineIndex,it.sdp)) }; localIce.clear()
                    }), answer)
                }), MediaConstraints())
            }), SessionDescription(SessionDescription.Type.OFFER, sdp))
        }
    }

    fun addCandidate(mid: String?, line: Int, candidate: String) {
        require(line in 0..15 && candidate.length <= 4096 && candidate.none { it == '\r' || it == '\n' || it == '\u0000' })
        require(mid == null || mid.length <= 64 && mid.none { it == '\r' || it == '\n' || it == '\u0000' })
        // GStreamer emits an empty candidate at end-of-candidates. Existing
        // candidates can connect without adding that marker to libwebrtc.
        if (candidate.isEmpty()) return
        dispatch {
            // Index-only GStreamer candidates have no MID. JNI requires a
            // non-null string even though the Java constructor accepts null;
            // empty MID explicitly selects the supplied media-line index.
            val ice = IceCandidate(mid.orEmpty(), line, candidate)
            if (remoteSet) peer?.addIceCandidate(ice)
            else if (pendingIce.size < 256) pendingIce.add(ice) else fail(RealtimeFailure.SIGNAL_LIMIT)
        }
    }

    /** Bounded enqueue, no automatic replay. Caller must retain its own input
     * queue policy and distinguish accepted-to-send from host acknowledgement.
     */
    fun sendControl(bytes: ByteArray, claim: () -> Boolean, result: (Boolean) -> Unit) {
        // A 4 KiB text draft can grow when encoded in the JSON request.
        require(bytes.size in 1..16 * 1024)
        val copy = bytes.copyOf()
        if (closed.get()) { result(false); return }
        try {
            worker.execute {
                val target = channel
                val accepted = !closed.get() && target != null && target.state() == DataChannel.State.OPEN && target.bufferedAmount() < 16384 &&
                    claim() && target.send(DataChannel.Buffer(ByteBuffer.wrap(copy), true))
                result(accepted)
            }
        } catch (_: RejectedExecutionException) { result(false) }
    }

    private fun attach(candidate: VideoTrack?) {
        if (candidate == null || track === candidate) return
        track?.removeSink(frameSink)
        track = candidate
        candidate.addSink(frameSink)
    }

    private fun observer() = object : PeerConnection.Observer {
        override fun onSignalingChange(value: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(value: PeerConnection.IceConnectionState) {
            iceState = value.name
            dispatch {
                when (value) {
                    PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> state(RealtimeState.CONNECTED)
                    PeerConnection.IceConnectionState.DISCONNECTED -> state(RealtimeState.INTERRUPTED)
                    PeerConnection.IceConnectionState.FAILED -> fail(RealtimeFailure.ICE)
                    else -> Unit
                }
            }
        }
        override fun onIceConnectionReceivingChange(value: Boolean) = Unit
        override fun onIceGatheringChange(value: PeerConnection.IceGatheringState) = Unit
        override fun onIceCandidate(value: IceCandidate) { dispatch {
            if(localDescriptionSent)signal(RtcSignal.Candidate(value.sdpMid,value.sdpMLineIndex,value.sdp))
            else if(localIce.size < 256)localIce.add(value) else fail(RealtimeFailure.SIGNAL_LIMIT)
        } }
        override fun onIceCandidatesRemoved(value: Array<out IceCandidate>) = Unit
        override fun onAddStream(value: MediaStream) = Unit
        override fun onRemoveStream(value: MediaStream) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onTrack(value: RtpTransceiver) { dispatch { attach(value.receiver.track() as? VideoTrack) } }
        override fun onDataChannel(value: DataChannel) {
            dispatch(onDiscard = { value.dispose() }) {
                if (channel != null || value.label() != "control") { value.close(); value.dispose(); return@dispatch }
                channel = value
                value.registerObserver(object : DataChannel.Observer {
                    override fun onBufferedAmountChange(previous: Long) = Unit
                    override fun onStateChange() { dispatch {
                        when(value.state()) {
                            DataChannel.State.OPEN -> state(RealtimeState.CONTROL_READY)
                            DataChannel.State.CLOSING,DataChannel.State.CLOSED -> fail(RealtimeFailure.CONTROL_PROTOCOL)
                            else -> Unit
                        }
                    } }
                    override fun onMessage(buffer: DataChannel.Buffer) {
                        if (buffer.data.remaining() !in 1..4096) { dispatch { fail(RealtimeFailure.CONTROL_PROTOCOL) }; return }
                        val copy = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                        dispatch { controlMessage(copy) }
                    }
                })
                if(value.state()==DataChannel.State.OPEN)state(RealtimeState.CONTROL_READY)
            }
        }
    }

    private fun sdpObserver(onSet: () -> Unit = {}, onCreate: (SessionDescription) -> Unit = {}) = object : SdpObserver {
        override fun onCreateSuccess(value: SessionDescription) { dispatch { onCreate(value) } }
        override fun onSetSuccess() { dispatch(action = onSet) }
        override fun onCreateFailure(message: String) { dispatch { fail(RealtimeFailure.ANSWER) } }
        override fun onSetFailure(message: String) { dispatch { fail(RealtimeFailure.DESCRIPTION) } }
    }

    private fun fail(cause: RealtimeFailure) { lastFailure = cause; state(RealtimeState.FAILED); close() }
    private fun dispatch(onDiscard: () -> Unit = {}, action: () -> Unit): Boolean {
        if (!closed.get()) {
            try {
                worker.execute { if (closed.get()) onDiscard() else action() }
                return true
            } catch (_: RejectedExecutionException) {
                // Shutdown won before the worker accepted this action.
            }
        }
        onDiscard()
        return false
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Dispose away from decoder/signaling callbacks and the UI thread.
        worker.execute {
            track?.removeSink(frameSink); track = null
            channel?.unregisterObserver(); channel?.close(); channel?.dispose(); channel = null
            peer?.close(); peer?.dispose(); peer = null
            pendingIce.clear()
            localIce.clear()
            factory.dispose(); egl.release()
            state(RealtimeState.CLOSED)
        }
        worker.shutdown()
    }

    companion object {
        private var initialized = false
        @Synchronized private fun initialize(context: Context) {
            if (!initialized) {
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
                initialized = true
            }
        }
    }
}

internal sealed class RtcSignal {
    data class Answer(val sdp: String) : RtcSignal() { override fun toString() = "RtcSignal.Answer([redacted])" }
    data class Candidate(val mid: String?, val line: Int, val candidate: String) : RtcSignal() { override fun toString() = "RtcSignal.Candidate([redacted])" }
}
internal enum class RealtimeState { NEGOTIATING, CONNECTED, CONTROL_READY, INTERRUPTED, FAILED, CLOSED }
internal enum class RealtimeFailure { FACTORY, DUPLICATE_OFFER, SIGNAL_LIMIT, ICE, ANSWER, DESCRIPTION, CONTROL_PROTOCOL, UNSUPPORTED_VIDEO }
