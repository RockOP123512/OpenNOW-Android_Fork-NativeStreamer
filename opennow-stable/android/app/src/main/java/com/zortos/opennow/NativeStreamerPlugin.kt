package com.zortos.opennow

import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.webrtc.EglBase
import org.webrtc.PeerConnection
import java.util.Timer
import java.util.TimerTask

@CapacitorPlugin(name = "NativeStreamer")
class NativeStreamerPlugin : Plugin() {

    companion object {
        private const val TAG = "NativeStreamerPlugin"
        private const val STATS_INTERVAL_MS = 1000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var eglBase: EglBase? = null
    private var streamer: NativeWebRtcStreamer? = null
    private var videoView: NativeVideoView? = null
    private var videoContainer: FrameLayout? = null

    private var statsTimer: Timer? = null
    private var isInitialized = false
    private var isVideoViewAttached = false

    private val eventCallback = object : NativeWebRtcStreamer.StreamerEventCallback {
        override fun onLocalDescription(type: String, sdp: String) {
            Log.d(TAG, "Local description: $type")
            val event = JSObject().apply {
                put("type", type)
                put("sdp", sdp)
            }
            notifyListeners("localDescription", event)
        }

        override fun onIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int?) {
            Log.d(TAG, "ICE candidate: $candidate")
            val event = JSObject().apply {
                put("candidate", candidate)
                put("sdpMid", sdpMid ?: "")
                put("sdpMLineIndex", sdpMLineIndex ?: 0)
            }
            notifyListeners("iceCandidate", event)
        }

        override fun onIceConnectionStateChanged(state: String) {
            Log.d(TAG, "ICE connection state: $state")
            val event = JSObject().apply {
                put("state", state)
            }
            notifyListeners("iceConnectionState", event)
        }

        override fun onConnectionStateChanged(state: String) {
            Log.d(TAG, "Connection state: $state")
            val event = JSObject().apply {
                put("state", state)
            }
            notifyListeners("connectionState", event)

            if (state == "connected") {
                startStatsTimer()
            } else if (state == "disconnected" || state == "failed" || state == "closed") {
                stopStatsTimer()
            }
        }

        override fun onDataChannelOpen(label: String) {
            Log.d(TAG, "Data channel open: $label")
            val event = JSObject().apply {
                put("label", label)
                put("open", true)
            }
            notifyListeners("dataChannelState", event)
        }

        override fun onDataChannelClose(label: String) {
            Log.d(TAG, "Data channel close: $label")
            val event = JSObject().apply {
                put("label", label)
                put("open", false)
            }
            notifyListeners("dataChannelState", event)
        }

        override fun onDataChannelMessage(label: String, data: ByteArray) {
            val event = JSObject().apply {
                put("label", label)
                put("data", Base64.encodeToString(data, Base64.NO_WRAP))
            }
            notifyListeners("dataChannelMessage", event)
        }

        override fun onVideoTrackReceived() {
            Log.d(TAG, "Video track received")
            notifyListeners("videoTrackReceived", JSObject())
        }

        override fun onAudioTrackReceived() {
            Log.d(TAG, "Audio track received")
            notifyListeners("audioTrackReceived", JSObject())
        }

        override fun onError(error: String) {
            Log.e(TAG, "Error: $error")
            val event = JSObject().apply {
                put("error", error)
            }
            notifyListeners("error", event)
        }

        override fun onStatsUpdate(stats: NativeWebRtcStreamer.StreamStats) {
            val event = JSObject().apply {
                put("bitrateKbps", stats.bitrateKbps)
                put("framesReceived", stats.framesReceived)
                put("framesDecoded", stats.framesDecoded)
                put("framesDropped", stats.framesDropped)
                put("packetsReceived", stats.packetsReceived)
                put("packetsLost", stats.packetsLost)
                put("jitterMs", stats.jitterMs)
                put("rttMs", stats.rttMs)
                put("codec", stats.codec)
                put("resolution", stats.resolution)
                put("fps", stats.fps)
            }
            notifyListeners("stats", event)
        }
    }

    private val touchCallback = object : NativeVideoView.TouchCallback {
        override fun onTouchDown(pointerId: Int, x: Float, y: Float) {
            val event = JSObject().apply {
                put("type", "down")
                put("pointerId", pointerId)
                put("x", x.toDouble())
                put("y", y.toDouble())
            }
            notifyListeners("touchEvent", event)
        }

        override fun onTouchMove(pointerId: Int, x: Float, y: Float, dx: Float, dy: Float) {
            val event = JSObject().apply {
                put("type", "move")
                put("pointerId", pointerId)
                put("x", x.toDouble())
                put("y", y.toDouble())
                put("dx", dx.toDouble())
                put("dy", dy.toDouble())
            }
            notifyListeners("touchEvent", event)
        }

        override fun onTouchUp(pointerId: Int, x: Float, y: Float) {
            val event = JSObject().apply {
                put("type", "up")
                put("pointerId", pointerId)
                put("x", x.toDouble())
                put("y", y.toDouble())
            }
            notifyListeners("touchEvent", event)
        }

        override fun onMultiTouch(event: android.view.MotionEvent) {
            val touches = JSArray()
            for (i in 0 until event.pointerCount) {
                val point = JSObject().apply {
                    put("pointerId", event.getPointerId(i))
                    put("x", (event.getX(i) / (videoView?.width ?: 1)).toDouble())
                    put("y", (event.getY(i) / (videoView?.height ?: 1)).toDouble())
                }
                touches.put(point)
            }
            val jsEvent = JSObject().apply {
                put("type", "multitouch")
                put("touches", touches)
            }
            notifyListeners("touchEvent", jsEvent)
        }
    }

    @PluginMethod
    fun initialize(call: PluginCall) {
        if (isInitialized) {
            Log.d(TAG, "Already initialized")
            call.resolve()
            return
        }

        mainHandler.post {
            try {
                eglBase = EglBase.create()

                videoView = NativeVideoView(activity).apply {
                    init(eglBase!!)
                    setTouchCallback(touchCallback)
                }

                videoContainer = FrameLayout(activity).apply {
                    setBackgroundColor(Color.BLACK)
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                    addView(videoView, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    ))
                    visibility = android.view.View.GONE
                }

                streamer = NativeWebRtcStreamer(activity, eglBase!!, eventCallback).apply {
                    setVideoSink(videoView!!.getVideoSink()!!)
                }

                isInitialized = true
                Log.d(TAG, "Initialized successfully")
                call.resolve()
            } catch (e: Exception) {
                Log.e(TAG, "Initialization failed: ${e.message}", e)
                call.reject("Initialization failed: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun createPeerConnection(call: PluginCall) {
        if (!isInitialized) {
            call.reject("Not initialized")
            return
        }

        val iceServersArray = call.getArray("iceServers") ?: JSArray()
        val iceServers = mutableListOf<PeerConnection.IceServer>()

        for (i in 0 until iceServersArray.length()) {
            try {
                val server = iceServersArray.getJSONObject(i)
                val urlsArray = server.optJSONArray("urls") ?: continue

                val urls = mutableListOf<String>()
                for (j in 0 until urlsArray.length()) {
                    urls.add(urlsArray.getString(j))
                }

                val builder = PeerConnection.IceServer.builder(urls)
                server.optString("username", null)?.let { builder.setUsername(it) }
                server.optString("credential", null)?.let { builder.setPassword(it) }

                iceServers.add(builder.createIceServer())
            } catch (e: Exception) {
                Log.w(TAG, "Failed to parse ICE server: ${e.message}")
            }
        }

        scope.launch {
            try {
                streamer?.createPeerConnection(iceServers)
                Log.d(TAG, "PeerConnection created with ${iceServers.size} ICE servers")
                call.resolve()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create PeerConnection: ${e.message}", e)
                call.reject("Failed to create PeerConnection: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun setRemoteDescription(call: PluginCall) {
        if (!isInitialized) {
            call.reject("Not initialized")
            return
        }

        val type = call.getString("type") ?: run {
            call.reject("Missing type")
            return
        }
        val sdp = call.getString("sdp") ?: run {
            call.reject("Missing sdp")
            return
        }

        scope.launch {
            try {
                streamer?.setRemoteDescription(type, sdp)
                Log.d(TAG, "Remote description set: $type")
                call.resolve()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to set remote description: ${e.message}", e)
                call.reject("Failed to set remote description: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun addIceCandidate(call: PluginCall) {
        if (!isInitialized) {
            call.reject("Not initialized")
            return
        }

        val candidate = call.getString("candidate") ?: run {
            call.reject("Missing candidate")
            return
        }
        val sdpMid = call.getString("sdpMid")
        val sdpMLineIndex = if (call.hasOption("sdpMLineIndex")) call.getInt("sdpMLineIndex") else null

        scope.launch {
            try {
                streamer?.addIceCandidate(candidate, sdpMid, sdpMLineIndex)
                call.resolve()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to add ICE candidate: ${e.message}", e)
                call.reject("Failed to add ICE candidate: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun sendInputData(call: PluginCall) {
        if (!isInitialized) {
            call.reject("Not initialized")
            return
        }

        val dataBase64 = call.getString("data") ?: run {
            call.reject("Missing data")
            return
        }

        try {
            val data = Base64.decode(dataBase64, Base64.NO_WRAP)
            val success = streamer?.sendInputData(data) ?: false
            val result = JSObject().apply {
                put("success", success)
            }
            call.resolve(result)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send input data: ${e.message}")
            call.reject("Failed to send input data: ${e.message}")
        }
    }

    @PluginMethod
    fun sendMouseData(call: PluginCall) {
        if (!isInitialized) {
            call.reject("Not initialized")
            return
        }

        val dataBase64 = call.getString("data") ?: run {
            call.reject("Missing data")
            return
        }

        try {
            val data = Base64.decode(dataBase64, Base64.NO_WRAP)
            val success = streamer?.sendMouseData(data) ?: false
            val result = JSObject().apply {
                put("success", success)
            }
            call.resolve(result)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send mouse data: ${e.message}")
            call.reject("Failed to send mouse data: ${e.message}")
        }
    }

    @PluginMethod
    fun showVideoView(call: PluginCall) {
        mainHandler.post {
            try {
                if (!isVideoViewAttached) {
                    val rootView = activity.window.decorView.findViewById<ViewGroup>(android.R.id.content)
                    val webView = rootView.getChildAt(0)

                    videoContainer?.let { container ->
                        rootView.addView(container, 0)
                        container.visibility = android.view.View.VISIBLE
                    }

                    isVideoViewAttached = true
                    Log.d(TAG, "Video view shown")
                }
                call.resolve()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to show video view: ${e.message}", e)
                call.reject("Failed to show video view: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun hideVideoView(call: PluginCall) {
        mainHandler.post {
            try {
                if (isVideoViewAttached) {
                    val rootView = activity.window.decorView.findViewById<ViewGroup>(android.R.id.content)
                    videoContainer?.let { container ->
                        container.visibility = android.view.View.GONE
                        rootView.removeView(container)
                    }
                    isVideoViewAttached = false
                    Log.d(TAG, "Video view hidden")
                }
                call.resolve()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to hide video view: ${e.message}", e)
                call.reject("Failed to hide video view: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun setVideoPosition(call: PluginCall) {
        val x = call.getInt("x") ?: 0
        val y = call.getInt("y") ?: 0
        val width = call.getInt("width") ?: FrameLayout.LayoutParams.MATCH_PARENT
        val height = call.getInt("height") ?: FrameLayout.LayoutParams.MATCH_PARENT

        mainHandler.post {
            try {
                videoView?.setPosition(x, y, width, height)
                Log.d(TAG, "Video position set: $x, $y, $width, $height")
                call.resolve()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to set video position: ${e.message}", e)
                call.reject("Failed to set video position: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun addMicrophoneTrack(call: PluginCall) {
        if (!isInitialized) {
            call.reject("Not initialized")
            return
        }

        scope.launch {
            try {
                val success = streamer?.addMicrophoneTrack() ?: false
                val result = JSObject().apply {
                    put("success", success)
                }
                call.resolve(result)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to add microphone track: ${e.message}", e)
                call.reject("Failed to add microphone track: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun setMicrophoneEnabled(call: PluginCall) {
        if (!isInitialized) {
            call.reject("Not initialized")
            return
        }

        val enabled = call.getBoolean("enabled") ?: false
        streamer?.setMicrophoneEnabled(enabled)
        call.resolve()
    }

    @PluginMethod
    fun getStats(call: PluginCall) {
        if (!isInitialized) {
            call.reject("Not initialized")
            return
        }

        streamer?.getStats { stats ->
            val result = JSObject().apply {
                put("bitrateKbps", stats.bitrateKbps)
                put("framesReceived", stats.framesReceived)
                put("framesDecoded", stats.framesDecoded)
                put("framesDropped", stats.framesDropped)
                put("packetsReceived", stats.packetsReceived)
                put("packetsLost", stats.packetsLost)
                put("jitterMs", stats.jitterMs)
                put("rttMs", stats.rttMs)
                put("codec", stats.codec)
                put("resolution", stats.resolution)
                put("fps", stats.fps)
            }
            call.resolve(result)
        }
    }

    @PluginMethod
    fun dispose(call: PluginCall) {
        mainHandler.post {
            disposeInternal()
            call.resolve()
        }
    }

    private fun disposeInternal() {
        stopStatsTimer()

        if (isVideoViewAttached) {
            try {
                val rootView = activity.window.decorView.findViewById<ViewGroup>(android.R.id.content)
                videoContainer?.let { rootView.removeView(it) }
            } catch (e: Exception) {
                Log.w(TAG, "Error removing video view: ${e.message}")
            }
            isVideoViewAttached = false
        }

        streamer?.dispose()
        streamer = null

        videoView?.release()
        videoView = null

        videoContainer?.removeAllViews()
        videoContainer = null

        isInitialized = false

        Log.d(TAG, "Disposed")
    }

    private fun startStatsTimer() {
        stopStatsTimer()
        statsTimer = Timer().apply {
            scheduleAtFixedRate(object : TimerTask() {
                override fun run() {
                    streamer?.getStats { stats ->
                        eventCallback.onStatsUpdate(stats)
                    }
                }
            }, 0, STATS_INTERVAL_MS)
        }
    }

    private fun stopStatsTimer() {
        statsTimer?.cancel()
        statsTimer = null
    }

    override fun handleOnDestroy() {
        mainHandler.post {
            disposeInternal()
            eglBase?.release()
            eglBase = null
            streamer?.disposeFactory()
        }
        super.handleOnDestroy()
    }
}
