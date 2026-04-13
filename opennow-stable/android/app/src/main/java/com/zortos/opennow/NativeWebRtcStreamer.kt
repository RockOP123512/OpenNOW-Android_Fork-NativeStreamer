package com.zortos.opennow

import android.content.Context
import android.util.Log
import org.webrtc.*
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue

class NativeWebRtcStreamer(
    private val context: Context,
    private val eglBase: EglBase,
    private val eventCallback: StreamerEventCallback
) {
    companion object {
        private const val TAG = "NativeWebRtcStreamer"
        private const val INPUT_CHANNEL_LABEL = "input"
        private const val MOUSE_CHANNEL_LABEL = "mouse"
    }

    interface StreamerEventCallback {
        fun onLocalDescription(type: String, sdp: String)
        fun onIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int?)
        fun onIceConnectionStateChanged(state: String)
        fun onConnectionStateChanged(state: String)
        fun onDataChannelOpen(label: String)
        fun onDataChannelClose(label: String)
        fun onDataChannelMessage(label: String, data: ByteArray)
        fun onVideoTrackReceived()
        fun onAudioTrackReceived()
        fun onError(error: String)
        fun onStatsUpdate(stats: StreamStats)
    }

    data class StreamStats(
        val bitrateKbps: Long = 0,
        val framesReceived: Long = 0,
        val framesDecoded: Long = 0,
        val framesDropped: Long = 0,
        val packetsReceived: Long = 0,
        val packetsLost: Long = 0,
        val jitterMs: Double = 0.0,
        val rttMs: Double = 0.0,
        val codec: String = "",
        val resolution: String = "",
        val fps: Double = 0.0
    )

    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var inputDataChannel: DataChannel? = null
    private var mouseDataChannel: DataChannel? = null
    private var localAudioTrack: AudioTrack? = null
    private var videoSink: VideoSink? = null
    private var audioSource: AudioSource? = null
    private var remoteVideoTrack: VideoTrack? = null
    private var remoteAudioTrack: AudioTrack? = null

    private val pendingIceCandidates = ConcurrentLinkedQueue<IceCandidate>()
    private var hasRemoteDescription = false

    private var lastBytesReceived: Long = 0
    private var lastStatsTimestamp: Long = 0

    init {
        initializePeerConnectionFactory()
    }

    private fun initializePeerConnectionFactory() {
        val options = PeerConnectionFactory.InitializationOptions.builder(context)
            .setEnableInternalTracer(false)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(options)

        val encoderFactory = DefaultVideoEncoderFactory(
            eglBase.eglBaseContext,
            true,
            true
        )
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)

        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .setOptions(PeerConnectionFactory.Options().apply {
                disableNetworkMonitor = false
            })
            .createPeerConnectionFactory()

        Log.d(TAG, "PeerConnectionFactory initialized")
    }

    fun setVideoSink(sink: VideoSink) {
        this.videoSink = sink
        remoteVideoTrack?.addSink(sink)
    }

    fun createPeerConnection(iceServers: List<PeerConnection.IceServer>) {
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
        }

        peerConnection = factory?.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {
                Log.d(TAG, "Signaling state: $state")
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                Log.d(TAG, "ICE connection state: $state")
                val stateStr = when (state) {
                    PeerConnection.IceConnectionState.NEW -> "new"
                    PeerConnection.IceConnectionState.CHECKING -> "checking"
                    PeerConnection.IceConnectionState.CONNECTED -> "connected"
                    PeerConnection.IceConnectionState.COMPLETED -> "completed"
                    PeerConnection.IceConnectionState.FAILED -> "failed"
                    PeerConnection.IceConnectionState.DISCONNECTED -> "disconnected"
                    PeerConnection.IceConnectionState.CLOSED -> "closed"
                    else -> "unknown"
                }
                eventCallback.onIceConnectionStateChanged(stateStr)
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                Log.d(TAG, "Connection state: $newState")
                val stateStr = when (newState) {
                    PeerConnection.PeerConnectionState.NEW -> "new"
                    PeerConnection.PeerConnectionState.CONNECTING -> "connecting"
                    PeerConnection.PeerConnectionState.CONNECTED -> "connected"
                    PeerConnection.PeerConnectionState.DISCONNECTED -> "disconnected"
                    PeerConnection.PeerConnectionState.FAILED -> "failed"
                    PeerConnection.PeerConnectionState.CLOSED -> "closed"
                    else -> "unknown"
                }
                eventCallback.onConnectionStateChanged(stateStr)
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {
                Log.d(TAG, "ICE receiving: $receiving")
            }

            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                Log.d(TAG, "ICE gathering state: $state")
            }

            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate?.let {
                    Log.d(TAG, "Local ICE candidate: ${it.sdp}")
                    eventCallback.onIceCandidate(it.sdp, it.sdpMid, it.sdpMLineIndex)
                }
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {
                Log.d(TAG, "ICE candidates removed")
            }

            override fun onAddStream(stream: MediaStream?) {
                Log.d(TAG, "onAddStream (deprecated): ${stream?.id}")
            }

            override fun onRemoveStream(stream: MediaStream?) {
                Log.d(TAG, "onRemoveStream: ${stream?.id}")
            }

            override fun onDataChannel(channel: DataChannel?) {
                channel?.let { handleIncomingDataChannel(it) }
            }

            override fun onRenegotiationNeeded() {
                Log.d(TAG, "Renegotiation needed")
            }

            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                Log.d(TAG, "Track received: ${receiver?.track()?.kind()}")
                receiver?.track()?.let { track ->
                    when (track) {
                        is VideoTrack -> {
                            remoteVideoTrack = track
                            videoSink?.let { track.addSink(it) }
                            eventCallback.onVideoTrackReceived()
                            Log.d(TAG, "Video track attached to sink")
                        }
                        is AudioTrack -> {
                            remoteAudioTrack = track
                            track.setEnabled(true)
                            eventCallback.onAudioTrackReceived()
                            Log.d(TAG, "Audio track enabled")
                        }
                    }
                }
            }

            override fun onTrack(transceiver: RtpTransceiver?) {
                Log.d(TAG, "onTrack: ${transceiver?.receiver?.track()?.kind()}")
            }
        })

        Log.d(TAG, "PeerConnection created")
    }

    private fun handleIncomingDataChannel(channel: DataChannel) {
        Log.d(TAG, "Incoming data channel: ${channel.label()}")

        when (channel.label()) {
            INPUT_CHANNEL_LABEL, "inputChannel" -> {
                inputDataChannel = channel
                setupDataChannelObserver(channel, INPUT_CHANNEL_LABEL)
            }
            MOUSE_CHANNEL_LABEL, "mouseChannel" -> {
                mouseDataChannel = channel
                setupDataChannelObserver(channel, MOUSE_CHANNEL_LABEL)
            }
            else -> {
                setupDataChannelObserver(channel, channel.label())
            }
        }
    }

    private fun setupDataChannelObserver(channel: DataChannel, label: String) {
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(amount: Long) {}

            override fun onStateChange() {
                val state = channel.state()
                Log.d(TAG, "Data channel '$label' state: $state")
                when (state) {
                    DataChannel.State.OPEN -> eventCallback.onDataChannelOpen(label)
                    DataChannel.State.CLOSED -> eventCallback.onDataChannelClose(label)
                    else -> {}
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                buffer?.let {
                    val data = ByteArray(it.data.remaining())
                    it.data.get(data)
                    eventCallback.onDataChannelMessage(label, data)
                }
            }
        })
    }

    fun setRemoteDescription(type: String, sdp: String) {
        val sdpType = if (type.equals("offer", ignoreCase = true)) {
            SessionDescription.Type.OFFER
        } else {
            SessionDescription.Type.ANSWER
        }

        peerConnection?.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) {}

            override fun onSetSuccess() {
                Log.d(TAG, "Remote description set successfully")
                hasRemoteDescription = true
                drainPendingIceCandidates()

                if (sdpType == SessionDescription.Type.OFFER) {
                    createAnswer()
                }
            }

            override fun onCreateFailure(error: String?) {
                Log.e(TAG, "Failed to create: $error")
                eventCallback.onError("Failed to create: $error")
            }

            override fun onSetFailure(error: String?) {
                Log.e(TAG, "Failed to set remote description: $error")
                eventCallback.onError("Failed to set remote description: $error")
            }
        }, SessionDescription(sdpType, sdp))
    }

    fun createAnswer() {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
        }

        peerConnection?.createAnswer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) {
                desc?.let { answer ->
                    Log.d(TAG, "Answer created")
                    setLocalDescription(answer)
                }
            }

            override fun onSetSuccess() {}

            override fun onCreateFailure(error: String?) {
                Log.e(TAG, "Failed to create answer: $error")
                eventCallback.onError("Failed to create answer: $error")
            }

            override fun onSetFailure(error: String?) {}
        }, constraints)
    }

    private fun setLocalDescription(desc: SessionDescription) {
        peerConnection?.setLocalDescription(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) {}

            override fun onSetSuccess() {
                Log.d(TAG, "Local description set successfully")
                eventCallback.onLocalDescription(desc.type.canonicalForm(), desc.description)
            }

            override fun onCreateFailure(error: String?) {}

            override fun onSetFailure(error: String?) {
                Log.e(TAG, "Failed to set local description: $error")
                eventCallback.onError("Failed to set local description: $error")
            }
        }, desc)
    }

    fun addIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int?) {
        val iceCandidate = IceCandidate(
            sdpMid ?: "",
            sdpMLineIndex ?: 0,
            candidate
        )

        if (hasRemoteDescription) {
            peerConnection?.addIceCandidate(iceCandidate)
            Log.d(TAG, "Added ICE candidate: $candidate")
        } else {
            pendingIceCandidates.add(iceCandidate)
            Log.d(TAG, "Queued ICE candidate: $candidate")
        }
    }

    private fun drainPendingIceCandidates() {
        var candidate = pendingIceCandidates.poll()
        while (candidate != null) {
            peerConnection?.addIceCandidate(candidate)
            Log.d(TAG, "Drained pending ICE candidate: ${candidate.sdp}")
            candidate = pendingIceCandidates.poll()
        }
    }

    fun sendInputData(data: ByteArray): Boolean {
        val channel = inputDataChannel ?: return false
        if (channel.state() != DataChannel.State.OPEN) return false

        val buffer = DataChannel.Buffer(ByteBuffer.wrap(data), true)
        return channel.send(buffer)
    }

    fun sendMouseData(data: ByteArray): Boolean {
        val channel = mouseDataChannel ?: inputDataChannel ?: return false
        if (channel.state() != DataChannel.State.OPEN) return false

        val buffer = DataChannel.Buffer(ByteBuffer.wrap(data), true)
        return channel.send(buffer)
    }

    fun getStats(callback: (StreamStats) -> Unit) {
        peerConnection?.getStats { report ->
            var stats = StreamStats()
            val now = System.currentTimeMillis()

            for ((_, value) in report.statsMap) {
                when (value.type) {
                    "inbound-rtp" -> {
                        val members = value.members
                        val kind = members["kind"] as? String ?: continue

                        if (kind == "video") {
                            val bytesReceived = (members["bytesReceived"] as? Number)?.toLong() ?: 0L
                            val framesReceived = (members["framesReceived"] as? Number)?.toLong() ?: 0L
                            val framesDecoded = (members["framesDecoded"] as? Number)?.toLong() ?: 0L
                            val framesDropped = (members["framesDropped"] as? Number)?.toLong() ?: 0L
                            val packetsReceived = (members["packetsReceived"] as? Number)?.toLong() ?: 0L
                            val packetsLost = (members["packetsLost"] as? Number)?.toLong() ?: 0L
                            val jitter = (members["jitter"] as? Number)?.toDouble() ?: 0.0
                            val frameWidth = (members["frameWidth"] as? Number)?.toInt() ?: 0
                            val frameHeight = (members["frameHeight"] as? Number)?.toInt() ?: 0
                            val framesPerSecond = (members["framesPerSecond"] as? Number)?.toDouble() ?: 0.0
                            val codecId = members["codecId"] as? String ?: ""

                            val timeDelta = if (lastStatsTimestamp > 0) (now - lastStatsTimestamp) / 1000.0 else 1.0
                            val bytesDelta = bytesReceived - lastBytesReceived
                            val bitrateKbps = if (timeDelta > 0) ((bytesDelta * 8) / timeDelta / 1000).toLong() else 0L

                            lastBytesReceived = bytesReceived
                            lastStatsTimestamp = now

                            var codecName = ""
                            if (codecId.isNotEmpty()) {
                                report.statsMap[codecId]?.let { codecStats ->
                                    codecName = (codecStats.members["mimeType"] as? String)?.removePrefix("video/") ?: ""
                                }
                            }

                            stats = stats.copy(
                                bitrateKbps = bitrateKbps,
                                framesReceived = framesReceived,
                                framesDecoded = framesDecoded,
                                framesDropped = framesDropped,
                                packetsReceived = packetsReceived,
                                packetsLost = packetsLost,
                                jitterMs = jitter * 1000,
                                codec = codecName,
                                resolution = if (frameWidth > 0 && frameHeight > 0) "${frameWidth}x${frameHeight}" else "",
                                fps = framesPerSecond
                            )
                        }
                    }
                    "candidate-pair" -> {
                        val members = value.members
                        val state = members["state"] as? String
                        if (state == "succeeded") {
                            val rtt = (members["currentRoundTripTime"] as? Number)?.toDouble() ?: 0.0
                            stats = stats.copy(rttMs = rtt * 1000)
                        }
                    }
                }
            }
            callback(stats)
        }
    }

    fun addMicrophoneTrack(): Boolean {
        try {
            val audioConstraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            }

            audioSource = factory?.createAudioSource(audioConstraints)
            localAudioTrack = factory?.createAudioTrack("microphone", audioSource)
            localAudioTrack?.setEnabled(true)

            peerConnection?.addTrack(localAudioTrack, listOf("microphone-stream"))
            Log.d(TAG, "Microphone track added")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add microphone track: ${e.message}")
            return false
        }
    }

    fun setMicrophoneEnabled(enabled: Boolean) {
        localAudioTrack?.setEnabled(enabled)
        Log.d(TAG, "Microphone ${if (enabled) "enabled" else "disabled"}")
    }

    fun dispose() {
        Log.d(TAG, "Disposing NativeWebRtcStreamer")

        remoteVideoTrack?.let { track ->
            videoSink?.let { track.removeSink(it) }
        }
        remoteVideoTrack = null
        remoteAudioTrack = null
        videoSink = null

        inputDataChannel?.close()
        inputDataChannel?.dispose()
        inputDataChannel = null

        mouseDataChannel?.close()
        mouseDataChannel?.dispose()
        mouseDataChannel = null

        localAudioTrack?.dispose()
        localAudioTrack = null

        audioSource?.dispose()
        audioSource = null

        peerConnection?.close()
        peerConnection?.dispose()
        peerConnection = null

        hasRemoteDescription = false
        pendingIceCandidates.clear()
        lastBytesReceived = 0
        lastStatsTimestamp = 0
    }

    fun disposeFactory() {
        factory?.dispose()
        factory = null
        PeerConnectionFactory.shutdownInternalTracer()
    }
}
