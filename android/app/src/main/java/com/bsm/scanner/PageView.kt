package com.bsm.scanner

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Shows one PDF page (rendered bitmap) with an editable overlay, movable text items,
 * an AI-removal mask and a crop rectangle. Supports pinch zoom / pan in every tool.
 */
class PageView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    enum class Tool { PAN, TEXT, BRUSH, ERASER, PICK, AI, CROP, SELECT, STAMP, MOSAIC, EDIT_TEXT }

    interface Listener {
        fun onTapEmpty(x: Float, y: Float) {}
        fun onTextTapped(item: TextItem) {}
        fun onColorPicked(color: Int) {}
        fun onSwipe(next: Boolean) {}
        fun onSelectRegion(r: RectF) {}
        fun onStampChanged() {}       // picture being placed was moved / resized
        fun beforeEdit() {}          // push undo snapshot
        fun onEdited() {}            // content changed
        fun onMosaic() {}            // the mask holds what should become a mosaic
    }

    var listener: Listener? = null
    var base: Bitmap? = null
        private set
    var overlay: Bitmap? = null
    var mask: Bitmap? = null
        private set
    var texts: MutableList<TextItem> = ArrayList()
    var pageRotation = 0
        set(v) { field = v; resetZoom() }
    /** Crop rect in bitmap px, or null. */
    var cropRect: RectF? = null
        set(v) { field = v; resetZoom() }
    private var editCrop: RectF? = null

    var tool = Tool.PAN
        set(v) {
            if (v == Tool.CROP) {
                val b = base
                editCrop = RectF(cropRect ?: if (b != null) RectF(0f, 0f, b.width.toFloat(), b.height.toFloat()) else RectF())
                field = v
                resetZoom()
            } else {
                val wasCrop = field == Tool.CROP
                field = v
                if (wasCrop) resetZoom()
            }
            selected = null
            invalidate()
        }
    /** The AI eraser and the mosaic paint a mask instead of a colour. */
    private val masking get() = tool == Tool.AI || tool == Tool.MOSAIC
    /** Lines of text that can be changed (bitmap px), outlined with the edit-text tool. */
    var lineBoxes: List<RectF> = emptyList()
        set(v) { field = v; invalidate() }
    var brushColor = Color.WHITE
    var brushSizeDp = 24f
    var rectMode = false
    var selected: TextItem? = null

    /** Picture being placed (signature, stamp): drawn at [stampRect] (bitmap px) until [applyStamp]. */
    var stamp: Bitmap? = null
        set(v) { field = v; invalidate() }
    var stampRect: RectF? = null
        set(v) { field = v; invalidate() }
    private var stampDrag: FloatArray? = null
    /** -1 none, 0..3 corners (TL, TR, BR, BL: keep the shape), 4..7 sides (T, R, B, L: stretch), 8 move. */
    private var stampHandle = -1
    private var stampStart: RectF? = null
    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val handleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = 0xFFB3121B.toInt()
    }

    private fun stampHandles(r: RectF): Array<FloatArray> = arrayOf(
        floatArrayOf(r.left, r.top), floatArrayOf(r.right, r.top), floatArrayOf(r.right, r.bottom), floatArrayOf(r.left, r.bottom),
        floatArrayOf(r.centerX(), r.top), floatArrayOf(r.right, r.centerY()), floatArrayOf(r.centerX(), r.bottom), floatArrayOf(r.left, r.centerY()))

    private fun stampHit(p: FloatArray): Int {
        val r = stampRect ?: return -1
        val tol = 22 * density / max(0.01f, currentScale())
        var best = -1; var bestD = tol
        stampHandles(r).forEachIndexed { i, h ->
            val d = Math.hypot((p[0] - h[0]).toDouble(), (p[1] - h[1]).toDouble()).toFloat()
            if (d < bestD) { bestD = d; best = i }
        }
        if (best >= 0) return best
        return if (r.contains(p[0], p[1])) 8 else -1
    }

    private fun resizeStampBy(h: Int, r0: RectF, dx: Float, dy: Float) {
        val mn = 12 * density / max(0.01f, currentScale())
        var l = r0.left; var t = r0.top; var r = r0.right; var b = r0.bottom
        if (h in 0..3) {
            if (h == 0 || h == 3) l = min(r - mn, l + dx) else r = max(l + mn, r + dx)
            if (h == 0 || h == 1) t = min(b - mn, t + dy) else b = max(t + mn, b + dy)
            val ratio = r0.width() / max(1f, r0.height())
            var w = r - l; var hh = b - t
            if (w / ratio >= hh) hh = w / ratio else w = hh * ratio
            if (h == 0 || h == 3) l = r - w else r = l + w
            if (h == 0 || h == 1) t = b - hh else b = t + hh
        } else when (h) {
            4 -> t = min(b - mn, t + dy)
            5 -> r = max(l + mn, r + dx)
            6 -> b = max(t + mn, b + dy)
            7 -> l = min(r - mn, l + dx)
        }
        stampRect = RectF(l, t, r, b)
    }

    /** Draws the pending stamp into the page overlay. */
    fun applyStamp(): Boolean {
        val st = stamp ?: return false
        val r = stampRect ?: return false
        listener?.beforeEdit()
        Canvas(ensureOverlay()).drawBitmap(st, null, r, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        stamp = null; stampRect = null
        listener?.onEdited()
        invalidate()
        return true
    }

    /** Resizes the pending stamp around its centre so that its width is [w] bitmap px. */
    fun resizeStamp(w: Float) {
        val r = stampRect ?: return
        val h = w * r.height() / max(1f, r.width())
        stampRect = RectF(r.centerX() - w / 2, r.centerY() - h / 2, r.centerX() + w / 2, r.centerY() + h / 2)
    }

    private val density = resources.displayMetrics.density
    private val baseMatrix = Matrix()
    private val userMatrix = Matrix()
    private val drawMatrix = Matrix()
    private val inverse = Matrix()
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val maskPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 120 }
    private val shadePaint = Paint().apply { color = 0x99000000.toInt() }
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = 2f * resources.displayMetrics.density
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFB3121B.toInt() }
    private val selPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = 0xFFB3121B.toInt(); strokeWidth = 1.5f * resources.displayMetrics.density
        pathEffect = DashPathEffect(floatArrayOf(10f, 6f), 0f)
    }
    private val linePaint = Paint().apply { color = 0x222196F3 }
    private val pageShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33000000 }
    private val previewPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val brushPreview = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.GRAY; strokeWidth = 1.5f * resources.displayMetrics.density
    }

    fun setPage(b: Bitmap?, ov: Bitmap?, t: MutableList<TextItem>, rotation: Int, crop: RectF?) {
        base = b
        overlay = ov
        texts = t
        pageRotation = rotation
        cropRect = crop
        mask = null
        selected = null
        if (tool == Tool.CROP) tool = Tool.CROP
        resetZoom()
    }

    fun ensureOverlay(): Bitmap {
        overlay?.let { return it }
        val b = base!!
        return Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888).also { overlay = it }
    }

    fun ensureMask(): Bitmap {
        mask?.let { return it }
        val b = base!!
        return Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888).also { mask = it }
    }

    fun clearMask() {
        mask?.recycle(); mask = null; invalidate()
    }

    fun hasMask() = mask != null

    fun currentCropEdit(): RectF? = editCrop?.let { RectF(it) }

    fun resetCropEdit() {
        val b = base ?: return
        editCrop = RectF(0f, 0f, b.width.toFloat(), b.height.toFloat()); invalidate()
    }

    /** The visible region in bitmap px. */
    private fun visibleRect(): RectF {
        val b = base ?: return RectF(0f, 0f, 1f, 1f)
        if (tool == Tool.CROP) return RectF(0f, 0f, b.width.toFloat(), b.height.toFloat())
        return cropRect ?: RectF(0f, 0f, b.width.toFloat(), b.height.toFloat())
    }

    fun resetZoom() {
        userMatrix.reset()
        computeBase()
        invalidate()
    }

    private fun computeBase() {
        baseMatrix.reset()
        if (width == 0 || height == 0 || base == null) return
        val r = visibleRect()
        val pad = 12 * density
        val rw = if (pageRotation % 180 == 0) r.width() else r.height()
        val rh = if (pageRotation % 180 == 0) r.height() else r.width()
        val s = min((width - 2 * pad) / rw, (height - 2 * pad) / rh)
        baseMatrix.setTranslate(-r.centerX(), -r.centerY())
        baseMatrix.postRotate(pageRotation.toFloat())
        baseMatrix.postScale(s, s)
        baseMatrix.postTranslate(width / 2f, height / 2f)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeBase()
    }

    private fun updateMatrix() {
        drawMatrix.set(baseMatrix)
        drawMatrix.postConcat(userMatrix)
        drawMatrix.invert(inverse)
    }

    fun currentScale(): Float {
        updateMatrix()
        val v = floatArrayOf(0f, 0f, 1f, 0f)
        drawMatrix.mapPoints(v)
        return Math.hypot((v[2] - v[0]).toDouble(), (v[3] - v[1]).toDouble()).toFloat()
    }

    /** Bitmap px -> view px. */
    fun toView(x: Float, y: Float): FloatArray {
        updateMatrix()
        val p = floatArrayOf(x, y)
        drawMatrix.mapPoints(p)
        return p
    }

    /** Called on every new touch; return true to swallow the whole gesture (e.g. to close the inline text editor). */
    var interceptDown: (() -> Boolean)? = null
    private var swallow = false

    /** Item hidden while it is being edited inline. */
    var hiddenItem: TextItem? = null

    private fun toBitmap(x: Float, y: Float): FloatArray {
        updateMatrix()
        val p = floatArrayOf(x, y)
        inverse.mapPoints(p)
        return p
    }

    override fun onDraw(canvas: Canvas) {
        val b = base ?: return
        updateMatrix()
        val r = visibleRect()
        canvas.save()
        canvas.concat(drawMatrix)
        // page shadow
        val sh = 3 * density / max(0.01f, currentScaleCached())
        canvas.drawRect(r.left + sh, r.top + sh, r.right + sh, r.bottom + sh, pageShadow)
        canvas.save()
        canvas.clipRect(r)
        canvas.drawBitmap(b, 0f, 0f, bmpPaint)
        overlay?.let { canvas.drawBitmap(it, 0f, 0f, bmpPaint) }
        if (tool == Tool.EDIT_TEXT && hiddenItem == null) for (r in lineBoxes) canvas.drawRect(r, linePaint)
        for (t in texts) if (t !== hiddenItem) t.draw(canvas)
        selected?.let { t ->
            canvas.save()
            canvas.translate(t.x, t.y)
            canvas.rotate(t.angle)
            val pad = 4 * density / currentScaleCached()
            canvas.drawRect(-pad, -pad, t.width() + pad, t.height() + pad, selPaint)
            canvas.restore()
        }
        stamp?.let { st -> stampRect?.let { r ->
            canvas.drawBitmap(st, null, r, bmpPaint)
            canvas.drawRect(r, selPaint)
            val sc = max(0.01f, currentScaleCached())
            val rad = 7 * density / sc
            handleStroke.strokeWidth = 2 * density / sc
            for (h in stampHandles(r)) {
                canvas.drawCircle(h[0], h[1], rad, handleFill)
                canvas.drawCircle(h[0], h[1], rad, handleStroke)
            }
        } }
        mask?.let { if (masking) canvas.drawBitmap(it, 0f, 0f, maskPaint) }
        rectStart?.let { s ->
            rectEnd?.let { e ->
                previewPaint.color = when (tool) { Tool.AI, Tool.MOSAIC -> 0x88FF2020.toInt(); Tool.SELECT -> 0x442196F3; else -> brushColor }
                canvas.drawRect(min(s[0], e[0]), min(s[1], e[1]), max(s[0], e[0]), max(s[1], e[1]), previewPaint)
            }
        }
        canvas.restore()
        if (tool == Tool.CROP) drawCrop(canvas, b)
        canvas.restore()
        // brush size preview ring
        hover?.let {
            if (tool == Tool.BRUSH || tool == Tool.ERASER || masking) {
                canvas.drawCircle(it[0], it[1], brushSizeDp * density / 2f, brushPreview)
            }
        }
    }

    private var scaleCache = 1f
    private fun currentScaleCached(): Float {
        val v = floatArrayOf(0f, 0f, 1f, 0f)
        drawMatrix.mapPoints(v)
        scaleCache = Math.hypot((v[2] - v[0]).toDouble(), (v[3] - v[1]).toDouble()).toFloat()
        return scaleCache
    }

    private fun drawCrop(c: Canvas, b: Bitmap) {
        val e = editCrop ?: return
        val w = b.width.toFloat(); val h = b.height.toFloat()
        c.drawRect(0f, 0f, w, e.top, shadePaint)
        c.drawRect(0f, e.bottom, w, h, shadePaint)
        c.drawRect(0f, e.top, e.left, e.bottom, shadePaint)
        c.drawRect(e.right, e.top, w, e.bottom, shadePaint)
        val s = currentScaleCached()
        framePaint.strokeWidth = 2 * density / s
        c.drawRect(e, framePaint)
        val hr = 7 * density / s
        for (p in listOf(
            e.left to e.top, e.right to e.top, e.left to e.bottom, e.right to e.bottom,
            e.centerX() to e.top, e.centerX() to e.bottom, e.left to e.centerY(), e.right to e.centerY()
        )) c.drawCircle(p.first, p.second, hr, handlePaint)
    }

    // ---------------- touch handling ----------------
    private var drawing = false
    private var multi = false
    private var last: FloatArray? = null
    private var hover: FloatArray? = null
    private var dragItem: TextItem? = null
    private var dragOffset = floatArrayOf(0f, 0f)
    private var dragMoved = false
    private var downX = 0f
    private var downY = 0f
    private var rectStart: FloatArray? = null
    private var rectEnd: FloatArray? = null
    private var cropHandle = 0  // bit flags: 1 L, 2 T, 4 R, 8 B, 16 move
    private var cropLast: FloatArray? = null
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }

    private val scaleDetector = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val cur = currentScale()
            updateMatrix()
            val baseS = run {
                val v = floatArrayOf(0f, 0f, 1f, 0f); baseMatrix.mapPoints(v)
                Math.hypot((v[2] - v[0]).toDouble(), (v[3] - v[1]).toDouble()).toFloat()
            }
            var f = d.scaleFactor
            val target = cur * f
            if (target < baseS * 0.7f) f = baseS * 0.7f / cur
            if (target > baseS * 12f) f = baseS * 12f / cur
            userMatrix.postScale(f, f, d.focusX, d.focusY)
            invalidate()
            return true
        }
    })

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (tool != Tool.PAN) return false
            if (isZoomed()) resetZoom() else {
                userMatrix.postScale(2.5f, 2.5f, e.x, e.y); invalidate()
            }
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (tool != Tool.PAN || isZoomed() || dragItem != null) return false
            if (abs(vx) > abs(vy) * 1.5f && abs(vx) > 800) {
                val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
                val next = if (rtl) vx > 0 else vx < 0
                listener?.onSwipe(next)
                return true
            }
            return false
        }
    })

    fun isZoomed(): Boolean {
        val v = FloatArray(9); userMatrix.getValues(v)
        return abs(v[Matrix.MSCALE_X] - 1f) > 0.05f
    }

    private var panLast: FloatArray? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (base == null) return false
        if (e.actionMasked == MotionEvent.ACTION_DOWN) swallow = interceptDown?.invoke() == true
        if (swallow) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) swallow = false
            return true
        }
        scaleDetector.onTouchEvent(e)
        gestures.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                multi = false
                downX = e.x; downY = e.y
                panLast = floatArrayOf(e.x, e.y)
                hover = floatArrayOf(e.x, e.y)
                onSingleDown(e.x, e.y)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // switch to zoom / pan; cancel current stroke
                multi = true
                cancelSingle()
                hover = null
                panLast = midpoint(e)
            }
            MotionEvent.ACTION_MOVE -> {
                if (multi || e.pointerCount > 1) {
                    val m = midpoint(e)
                    panLast?.let { userMatrix.postTranslate(m[0] - it[0], m[1] - it[1]) }
                    panLast = m
                    invalidate()
                } else {
                    hover = floatArrayOf(e.x, e.y)
                    onSingleMove(e.x, e.y)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                panLast = null
            }
            MotionEvent.ACTION_UP -> {
                if (!multi) onSingleUp(e.x, e.y)
                hover = null
                panLast = null
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelSingle(); hover = null; invalidate()
            }
        }
        return true
    }

    private fun midpoint(e: MotionEvent): FloatArray {
        var x = 0f; var y = 0f
        val n = e.pointerCount
        for (i in 0 until n) {
            if (e.actionMasked == MotionEvent.ACTION_POINTER_UP && i == e.actionIndex) continue
            x += e.getX(i); y += e.getY(i)
        }
        val c = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) n - 1 else n
        return floatArrayOf(x / max(1, c), y / max(1, c))
    }

    private fun slopPx() = 20 * density / max(0.01f, currentScale())

    private fun hitText(p: FloatArray): TextItem? =
        texts.lastOrNull { it.contains(p[0], p[1], slopPx()) }

    private fun onSingleDown(x: Float, y: Float) {
        val p = toBitmap(x, y)
        when (tool) {
            Tool.PAN, Tool.TEXT, Tool.EDIT_TEXT -> {
                val t = hitText(p)
                dragItem = t
                dragMoved = false
                if (t != null) {
                    dragOffset = floatArrayOf(p[0] - t.x, p[1] - t.y)
                    selected = t
                    invalidate()
                }
            }
            Tool.BRUSH, Tool.ERASER, Tool.AI, Tool.MOSAIC -> {
                if (rectMode && tool != Tool.ERASER) {
                    rectStart = p; rectEnd = p
                } else {
                    drawing = true
                    last = p
                    if (!masking) listener?.beforeEdit()
                    drawSegment(p, p)
                }
            }
            Tool.PICK -> {}
            Tool.STAMP -> {
                val r = stampRect
                stampHandle = stampHit(p)
                stampStart = r?.let { RectF(it) }
                stampDrag = if (r != null && stampHandle >= 0) p else null
            }
            Tool.SELECT -> { rectStart = p; rectEnd = p }
            Tool.CROP -> {
                val e = editCrop ?: return
                val tol = 24 * density / currentScale()
                var h = 0
                if (abs(p[0] - e.left) < tol) h = h or 1
                if (abs(p[0] - e.right) < tol) h = h or 4
                if (abs(p[1] - e.top) < tol) h = h or 2
                if (abs(p[1] - e.bottom) < tol) h = h or 8
                if (h == 0 && e.contains(p[0], p[1])) h = 16
                cropHandle = h
                cropLast = p
            }
        }
    }

    private fun onSingleMove(x: Float, y: Float) {
        val p = toBitmap(x, y)
        when (tool) {
            Tool.PAN, Tool.TEXT, Tool.EDIT_TEXT -> {
                val t = dragItem
                if (t != null) {
                    if (!dragMoved && Math.hypot((x - downX).toDouble(), (y - downY).toDouble()) < 4 * density) return
                    if (!dragMoved) listener?.beforeEdit()
                    dragMoved = true
                    t.x = p[0] - dragOffset[0]
                    t.y = p[1] - dragOffset[1]
                    postInvalidateOnAnimation()
                } else if (tool == Tool.PAN && isZoomed()) {
                    panLast?.let { userMatrix.postTranslate(x - it[0], y - it[1]) }
                    panLast = floatArrayOf(x, y)
                    invalidate()
                }
            }
            Tool.BRUSH, Tool.ERASER, Tool.AI, Tool.MOSAIC -> {
                if (rectStart != null) {
                    rectEnd = p; invalidate()
                } else if (drawing) {
                    last?.let { drawSegment(it, p) }
                    last = p
                } else invalidate()
            }
            Tool.CROP -> {
                val e = editCrop ?: return
                val l = cropLast ?: return
                val b = base ?: return
                val dx = p[0] - l[0]; val dy = p[1] - l[1]
                val minS = 20 * density / currentScale()
                if (cropHandle == 16) {
                    val ndx = dx.coerceIn(-e.left, b.width - e.right)
                    val ndy = dy.coerceIn(-e.top, b.height - e.bottom)
                    e.offset(ndx, ndy)
                } else {
                    if (cropHandle and 1 != 0) e.left = (e.left + dx).coerceIn(0f, e.right - minS)
                    if (cropHandle and 4 != 0) e.right = (e.right + dx).coerceIn(e.left + minS, b.width.toFloat())
                    if (cropHandle and 2 != 0) e.top = (e.top + dy).coerceIn(0f, e.bottom - minS)
                    if (cropHandle and 8 != 0) e.bottom = (e.bottom + dy).coerceIn(e.top + minS, b.height.toFloat())
                }
                cropLast = p
                invalidate()
            }
            Tool.PICK -> {}
            Tool.STAMP -> {
                val d = stampDrag
                val r0 = stampStart
                if (d != null && r0 != null) {
                    val dx = p[0] - d[0]; val dy = p[1] - d[1]
                    if (stampHandle == 8) stampRect = RectF(r0.left + dx, r0.top + dy, r0.right + dx, r0.bottom + dy)
                    else resizeStampBy(stampHandle, r0, dx, dy)
                    listener?.onStampChanged()
                } else if (isZoomed()) {
                    panLast?.let { userMatrix.postTranslate(x - it[0], y - it[1]) }
                    panLast = floatArrayOf(x, y)
                    invalidate()
                }
            }
            Tool.SELECT -> { if (rectStart != null) { rectEnd = p; invalidate() } }
        }
    }

    private fun onSingleUp(x: Float, y: Float) {
        val p = toBitmap(x, y)
        val isTap = Math.hypot((x - downX).toDouble(), (y - downY).toDouble()) < 10 * density
        when (tool) {
            Tool.PAN, Tool.TEXT, Tool.EDIT_TEXT -> {
                val t = dragItem
                if (t != null) {
                    if (dragMoved) listener?.onEdited()
                    else if (isTap) listener?.onTextTapped(t)
                } else if (isTap) {
                    selected = null
                    if (tool == Tool.TEXT || tool == Tool.EDIT_TEXT) listener?.onTapEmpty(p[0], p[1])
                    invalidate()
                }
                dragItem = null
            }
            Tool.BRUSH, Tool.ERASER, Tool.AI, Tool.MOSAIC -> {
                val s = rectStart
                val en = rectEnd
                if (s != null && en != null) {
                    val r = RectF(min(s[0], en[0]), min(s[1], en[1]), max(s[0], en[0]), max(s[1], en[1]))
                    if (r.width() > 2 && r.height() > 2) {
                        if (masking) {
                            val c = Canvas(ensureMask())
                            c.drawRect(r, Paint().apply { color = 0xFFFF2020.toInt() })
                            if (tool == Tool.MOSAIC) listener?.onMosaic()
                        } else {
                            listener?.beforeEdit()
                            Canvas(ensureOverlay()).drawRect(r, Paint().apply { color = brushColor })
                            listener?.onEdited()
                        }
                    }
                    rectStart = null; rectEnd = null
                } else if (drawing) {
                    drawing = false
                    if (tool == Tool.MOSAIC) listener?.onMosaic() else if (!masking) listener?.onEdited()
                }
                invalidate()
            }
            Tool.PICK -> {
                pickColor(p)?.let { listener?.onColorPicked(it) }
            }
            Tool.CROP -> cropHandle = 0
            Tool.STAMP -> {
                // tap elsewhere moves the stamp there
                val r = stampRect
                if (stampDrag == null && isTap && r != null) {
                    stampRect = RectF(p[0] - r.width() / 2, p[1] - r.height() / 2, p[0] + r.width() / 2, p[1] + r.height() / 2)
                }
                stampDrag = null; stampStart = null; stampHandle = -1
            }
            Tool.SELECT -> {
                val s0 = rectStart; val e0 = rectEnd
                if (s0 != null && e0 != null) {
                    val r = RectF(min(s0[0], e0[0]), min(s0[1], e0[1]), max(s0[0], e0[0]), max(s0[1], e0[1]))
                    if (r.width() > 4 && r.height() > 4) listener?.onSelectRegion(r)
                }
                rectStart = null; rectEnd = null
                invalidate()
            }
        }
    }

    private fun cancelSingle() {
        if (drawing) {
            drawing = false
            if (tool == Tool.MOSAIC) clearMask() else if (!masking) listener?.onEdited()
        }
        rectStart = null; rectEnd = null
        dragItem = null
        cropHandle = 0
    }

    private fun drawSegment(a: FloatArray, b: FloatArray) {
        val w = brushSizeDp * density / max(0.01f, currentScale())
        stroke.strokeWidth = w
        val c: Canvas
        when (tool) {
            Tool.AI, Tool.MOSAIC -> {
                c = Canvas(ensureMask()); stroke.xfermode = null; stroke.color = 0xFFFF2020.toInt()
            }
            Tool.ERASER -> {
                if (overlay == null) return
                c = Canvas(overlay!!); stroke.xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
            }
            else -> {
                c = Canvas(ensureOverlay()); stroke.xfermode = null; stroke.color = brushColor
            }
        }
        if (a[0] == b[0] && a[1] == b[1]) {
            val dot = Paint(stroke).apply { style = Paint.Style.FILL }
            c.drawCircle(a[0], a[1], w / 2f, dot)
        } else c.drawLine(a[0], a[1], b[0], b[1], stroke)
        invalidate()
    }

    fun pickColor(p: FloatArray): Int? {
        val b = base ?: return null
        val x = p[0].toInt(); val y = p[1].toInt()
        if (x < 0 || y < 0 || x >= b.width || y >= b.height) return null
        val ov = overlay?.getPixel(x, y) ?: 0
        if (Color.alpha(ov) > 200) return ov or 0xFF000000.toInt()
        // average 3x3 for a stable colour
        var r = 0; var g = 0; var bl = 0; var n = 0
        for (dy in -1..1) for (dx in -1..1) {
            val xx = (x + dx).coerceIn(0, b.width - 1); val yy = (y + dy).coerceIn(0, b.height - 1)
            val c = b.getPixel(xx, yy)
            r += Color.red(c); g += Color.green(c); bl += Color.blue(c); n++
        }
        return Color.rgb(r / n, g / n, bl / n)
    }

    /** Page bitmap with the overlay drawn on it (used for AI removal). */
    fun composite(): Bitmap {
        val b = base!!
        val out = b.copy(Bitmap.Config.ARGB_8888, true)
        overlay?.let { Canvas(out).drawBitmap(it, 0f, 0f, null) }
        return out
    }
}
