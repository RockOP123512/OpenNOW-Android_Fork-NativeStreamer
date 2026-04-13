package com.zortos.opennow

import android.content.Context
import android.graphics.Color
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoSink

class NativeVideoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    companion object {
        private const val TAG = "NativeVideoView"
    }

    interface TouchCallback {
        fun onTouchDown(pointerId: Int, x: Float, y: Float)
        fun onTouchMove(pointerId: Int, x: Float, y: Float, dx: Float, dy: Float)
        fun onTouchUp(pointerId: Int, x: Float, y: Float)
        fun onMultiTouch(event: MotionEvent)
    }

    data class TouchPoint(
        val id: Int,
        var x: Float,
        var y: Float,
        var lastX: Float,
        var lastY: Float
    )

    private var surfaceView: SurfaceViewRenderer? = null
    private var touchCallback: TouchCallback? = null
    private var isInitialized = false

    private val touchPoints = mutableMapOf<Int, TouchPoint>()
    private var videoWidth = 0
    private var videoHeight = 0

    init {
        setBackgroundColor(Color.BLACK)
    }

    fun init(eglBase: EglBase) {
        if (isInitialized) return

        surfaceView = SurfaceViewRenderer(context).apply {
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.MATCH_PARENT
            )
            setEnableHardwareScaler(true)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            setMirror(false)
            init(eglBase.eglBaseContext, object : RendererCommon.RendererEvents {
                override fun onFirstFrameRendered() {
                    android.util.Log.d(TAG, "First frame rendered")
                }

                override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
                    android.util.Log.d(TAG, "Frame resolution: ${width}x${height}, rotation: $rotation")
                    videoWidth = width
                    videoHeight = height
                }
            })
        }

        addView(surfaceView)
        isInitialized = true

        android.util.Log.d(TAG, "NativeVideoView initialized")
    }

    fun getVideoSink(): VideoSink? = surfaceView

    fun setTouchCallback(callback: TouchCallback) {
        touchCallback = callback
    }

    override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean {
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val callback = touchCallback ?: return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val pointerIndex = event.actionIndex
                val pointerId = event.getPointerId(pointerIndex)
                val x = event.getX(pointerIndex)
                val y = event.getY(pointerIndex)

                touchPoints[pointerId] = TouchPoint(pointerId, x, y, x, y)

                if (event.pointerCount > 1) {
                    callback.onMultiTouch(event)
                } else {
                    callback.onTouchDown(pointerId, normalizeX(x), normalizeY(y))
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount > 1) {
                    callback.onMultiTouch(event)
                } else {
                    for (i in 0 until event.pointerCount) {
                        val pointerId = event.getPointerId(i)
                        val x = event.getX(i)
                        val y = event.getY(i)
                        val point = touchPoints[pointerId] ?: continue

                        val dx = x - point.lastX
                        val dy = y - point.lastY

                        point.lastX = x
                        point.lastY = y

                        callback.onTouchMove(pointerId, normalizeX(x), normalizeY(y), dx, dy)
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val pointerIndex = event.actionIndex
                val pointerId = event.getPointerId(pointerIndex)
                val x = event.getX(pointerIndex)
                val y = event.getY(pointerIndex)

                touchPoints.remove(pointerId)

                callback.onTouchUp(pointerId, normalizeX(x), normalizeY(y))
            }

            MotionEvent.ACTION_CANCEL -> {
                for ((pointerId, point) in touchPoints) {
                    callback.onTouchUp(pointerId, normalizeX(point.x), normalizeY(point.y))
                }
                touchPoints.clear()
            }
        }

        return true
    }

    private fun normalizeX(x: Float): Float {
        val viewWidth = width.toFloat()
        return if (viewWidth > 0) x / viewWidth else 0f
    }

    private fun normalizeY(y: Float): Float {
        val viewHeight = height.toFloat()
        return if (viewHeight > 0) y / viewHeight else 0f
    }

    fun getVideoWidth(): Int = videoWidth
    fun getVideoHeight(): Int = videoHeight

    fun setPosition(x: Int, y: Int, width: Int, height: Int) {
        val params = layoutParams as? MarginLayoutParams
        if (params != null) {
            params.leftMargin = x
            params.topMargin = y
            params.width = width
            params.height = height
            layoutParams = params
        }
    }

    fun clearImage() {
        surfaceView?.clearImage()
    }

    fun release() {
        if (!isInitialized) return

        surfaceView?.release()
        removeView(surfaceView)
        surfaceView = null

        touchPoints.clear()
        isInitialized = false

        android.util.Log.d(TAG, "NativeVideoView released")
    }

    override fun setVisibility(visibility: Int) {
        super.setVisibility(visibility)
        surfaceView?.visibility = visibility
    }
}
