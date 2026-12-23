package com.bsm.scanner

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** One picture that can be enlarged with two fingers, painted over with a finger, and tapped (words, counted things). */
class PicView(ctx: Context) : View(ctx) {
    enum class Touch { MOVE, PAINT, TAP }

    var touch = Touch.MOVE
    var picture: Bitmap? = null
        set(v) {
            val same = field != null && v != null && field!!.width == v.width && field!!.height == v.height
            field = v
            if (!same) { zoom = 1f; panX = 0f; panY = 0f; strokes.clear() }
            layoutPicture(); invalidate()
        }
    /** Shown instead of the picture while the finger is on "compare". */
    var other: Bitmap? = null
        set(v) { field = v; invalidate() }
    /** Width of the brush on the screen, in dp. */
    var brush = 28f
    /** Places that can be tapped, and those that are chosen. */
    var boxes: List<RectF> = emptyList()
        set(v) { field = v; chosen.clear(); invalidate() }
    val chosen = HashSet<Int>()
    /** Counted things (x, y and radius on the picture), numbered in their order. */
    var marks: List<Counter.Item> = emptyList()
        set(v) { field = v; invalidate() }
    var onTap: ((Float, Float) -> Unit)? = null
    var onPainted: (() -> Unit)? = null

    class Stroke(val path: Path, val width: Float, val box: RectF)
    val strokes = ArrayList<Stroke>()

    private val d = ctx.resources.displayMetrics.density
    private val brand = ContextCompat.getColor(ctx, R.color.scan_line)
    private var fit = 1f; private var zoom = 1f; private var panX = 0f; private var panY = 0f
    private val m = Matrix()
    private val photo = Paint(Paint.FILTER_BITMAP_FLAG)
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = (brand and 0xFFFFFF) or (0x88 shl 24) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER; isFakeBoldText = true }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = layoutPicture()

    private fun layoutPicture() {
        val b = picture ?: return
        if (width == 0 || height == 0) return
        val pad = 10 * d
        fit = min((width - 2 * pad) / b.width, (height - 2 * pad) / b.height)
        val k = fit * zoom
        // the picture never leaves the screen
        val rx = max(0f, (b.width * k - width) / 2 + pad); val ry = max(0f, (b.height * k - height) / 2 + pad)
        panX = panX.coerceIn(-rx, rx); panY = panY.coerceIn(-ry, ry)
        m.setScale(k, k)
        m.postTranslate((width - b.width * k) / 2 + panX, (height - b.height * k) / 2 + panY)
    }

    private fun toPicture(x: Float, y: Float): FloatArray {
        val inv = Matrix(); m.invert(inv)
        return floatArrayOf(x, y).also { inv.mapPoints(it) }
    }

    /** Pixels of the picture that a dp on the screen covers. */
    fun dpOnPicture() = d / (fit * zoom)

    fun clearPaint() { strokes.clear(); invalidate() }

    override fun onDraw(c: Canvas) {
        val b = picture ?: return
        c.save(); c.concat(m)
        val o = other
        if (o != null) { c.drawBitmap(o, null, RectF(0f, 0f, b.width.toFloat(), b.height.toFloat()), photo); c.restore(); return }
        c.drawBitmap(b, 0f, 0f, photo)
        for (s in strokes) { ink.strokeWidth = s.width; c.drawPath(s.path, ink) }
        for ((i, r) in boxes.withIndex()) {
            fill.style = Paint.Style.FILL; fill.color = (brand and 0xFFFFFF) or ((if (i in chosen) 0x77 else 0x18) shl 24); c.drawRect(r, fill)
            fill.style = Paint.Style.STROKE; fill.strokeWidth = dpOnPicture(); fill.color = brand; c.drawRect(r, fill)
        }
        drawMarks(c, marks, dpOnPicture())
        c.restore()
    }

    /** Numbered dots; [dp]: size of a dp on the canvas. */
    fun drawMarks(c: Canvas, list: List<Counter.Item>, dp: Float) {
        for ((i, p) in list.withIndex()) {
            val r = min(12 * dp, max(6 * dp, p.r * 0.75f))
            fill.style = Paint.Style.FILL; fill.color = ContextCompat.getColor(context, R.color.brand); c.drawCircle(p.x, p.y, r, fill)
            fill.style = Paint.Style.STROKE; fill.strokeWidth = 1.2f * dp; fill.color = Color.WHITE; c.drawCircle(p.x, p.y, r, fill)
            number.textSize = r * (if (i >= 99) 0.85f else 1.1f)
            c.drawText((i + 1).toString(), p.x, p.y + number.textSize * 0.36f, number)
        }
    }

    // ---------------------------------------------------------------- fingers
    private var x0 = 0f; private var y0 = 0f; private var moved = false; private var two = false
    private var gap = 0f; private var midX = 0f; private var midY = 0f
    private var cur: Stroke? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (picture == null || !isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                x0 = e.x; y0 = e.y; moved = false; two = false
                if (touch == Touch.PAINT) {
                    val p = toPicture(e.x, e.y); val w = brush * dpOnPicture()
                    cur = Stroke(Path().apply { moveTo(p[0], p[1]); lineTo(p[0] + 0.1f, p[1]) }, w, RectF(p[0] - w / 2, p[1] - w / 2, p[0] + w / 2, p[1] + w / 2)).also { strokes += it }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // a second finger: enlarge or move, the line just begun was not meant
                two = true; cur?.let { strokes.remove(it) }; cur = null
                measure(e)
            }
            MotionEvent.ACTION_MOVE -> when {
                two && e.pointerCount >= 2 -> {
                    val g = gap; val mx = midX; val my = midY
                    measure(e)
                    val old = zoom
                    zoom = (zoom * gap / max(1f, g)).coerceIn(1f, 10f)
                    // the place between the fingers stays between them
                    val k = zoom / old
                    panX = midX - width / 2f - (mx - width / 2f - panX) * k; panY = midY - height / 2f - (my - height / 2f - panY) * k
                    layoutPicture()
                }
                two -> {}
                cur != null -> {
                    val s = cur!!
                    for (i in 0 until e.historySize) { val p = toPicture(e.getHistoricalX(i), e.getHistoricalY(i)); extend(s, p) }
                    extend(s, toPicture(e.x, e.y))
                }
                else -> {
                    if (hypot(e.x - x0, e.y - y0) > 8 * d) moved = true
                    if (moved) { panX += e.x - x0; panY += e.y - y0; x0 = e.x; y0 = e.y; layoutPicture() }
                }
            }
            MotionEvent.ACTION_UP -> {
                if (cur != null) { cur = null; onPainted?.invoke() }
                else if (!moved && !two && touch == Touch.TAP) { performClick(); val p = toPicture(e.x, e.y); onTap?.invoke(p[0], p[1]) }
            }
            MotionEvent.ACTION_CANCEL -> { cur?.let { strokes.remove(it) }; cur = null }
        }
        invalidate()
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    private fun measure(e: MotionEvent) {
        gap = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)); midX = (e.getX(0) + e.getX(1)) / 2; midY = (e.getY(0) + e.getY(1)) / 2
    }

    private fun extend(s: Stroke, p: FloatArray) {
        s.path.lineTo(p[0], p[1]); val w = s.width / 2
        s.box.union(RectF(p[0] - w, p[1] - w, p[0] + w, p[1] + w))
    }
}
