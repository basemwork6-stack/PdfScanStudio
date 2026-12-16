package com.bsm.scanner

import android.content.Context
import android.graphics.Canvas
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.recyclerview.widget.RecyclerView

/**
 * A vertical list that can also be pinched to zoom (1x..4x). Up/down still scrolls the
 * list; left/right pans the zoomed pages. A double tap zooms in at the finger, or back out.
 */
class ZoomRecyclerView(ctx: Context) : RecyclerView(ctx) {
    var scale = 1f; private set
    private var tx = 0f
    private var ty = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var pinching = false
    /** Called when a zoom gesture ends, with the new scale. */
    var onZoomEnd: ((Float) -> Unit)? = null
    var maxScale = 4f

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean { pinching = true; return true }
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomTo(scale * d.scaleFactor, d.focusX, d.focusY); return true
        }
        override fun onScaleEnd(d: ScaleGestureDetector) { onZoomEnd?.invoke(scale) }
    })

    private val taps = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (scale > 1.05f) zoomTo(1f, e.x, e.y) else zoomTo(2.5f, e.x, e.y)
            onZoomEnd?.invoke(scale)
            return true
        }
    })

    /** Zooms so that the screen point (fx, fy) stays under the finger. */
    fun zoomTo(s: Float, fx: Float, fy: Float) {
        val ns = s.coerceIn(1f, maxScale)
        // content point under the focus before the change
        val cx = (fx - tx) / scale
        val cy = (fy - ty) / scale
        scale = ns
        tx = fx - cx * ns
        ty = fy - cy * ns
        clamp()
        invalidate()
    }

    fun resetZoom() { scale = 1f; tx = 0f; ty = 0f; invalidate() }

    private fun clamp() {
        tx = tx.coerceIn(width - width * scale, 0f)
        ty = ty.coerceIn(height - height * scale, 0f)
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (scale == 1f) { super.dispatchDraw(canvas); return }
        canvas.save()
        canvas.translate(tx, ty)
        canvas.scale(scale, scale)
        super.dispatchDraw(canvas)
        canvas.restore()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        scaler.onTouchEvent(ev)
        val tapped = taps.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX = ev.x; lastY = ev.y; pinching = false }
            MotionEvent.ACTION_MOVE -> {
                if (!pinching && ev.pointerCount == 1 && scale > 1f) {
                    tx += ev.x - lastX
                    // at either end of the list, move the zoomed view instead
                    val dy = ev.y - lastY
                    if ((dy < 0 && !canScrollVertically(1)) || (dy > 0 && !canScrollVertically(-1))) ty += dy
                    clamp(); invalidate()
                }
                lastX = ev.x; lastY = ev.y
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // keep panning with the finger that stays down
                val keep = if (ev.actionIndex == 0) 1 else 0
                lastX = ev.getX(keep); lastY = ev.getY(keep)
            }
        }
        if (pinching || ev.pointerCount > 1) {
            // the list must not scroll while two fingers zoom
            val c = MotionEvent.obtain(ev); c.action = MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(c); c.recycle()
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) pinching = false
            return true
        }
        if (tapped) return true
        // children and scrolling see the page as if it were not zoomed
        val c = MotionEvent.obtain(ev)
        c.offsetLocation(-tx, -ty)
        if (scale != 1f) { val m = android.graphics.Matrix(); m.setScale(1f / scale, 1f / scale); c.transform(m) }
        val r = super.dispatchTouchEvent(c)
        c.recycle()
        return r
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh); clamp()
    }
}
