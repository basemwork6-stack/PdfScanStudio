package com.bsm.scanner

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.min

/**
 * Shows how a photo becomes a page: the edges of the paper, the paper turning flat in its place, then
 * the line of the scanner that leaves the clean page behind it.
 */
class ScanAnimView(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val red = ContextCompat.getColor(ctx, R.color.scan_line)
    private val smooth = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val veil = Paint()
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = red; style = Paint.Style.STROKE; strokeWidth = 2.5f * d; strokeJoin = Paint.Join.ROUND
    }
    private val beam = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = red; strokeWidth = 3 * d }
    private val glow = Paint()
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 15 * d; textAlign = Paint.Align.CENTER }

    private var photo: Bitmap? = null
    private var quad = FloatArray(8)
    /** The edges of the paper, and where the points of the flat page lie on the photo when it is bent. */
    private var sides: List<FloatArray> = emptyList()
    private var mesh: Unwarp.Mesh? = null
    private var scale = 1f
    /** The page after it was cut out, and after it was cleaned. */
    private var flat: Bitmap? = null
    private var clean: Bitmap? = null
    /** 0: the paper as it lies on the photo, 1: flat and upright. */
    private var turned = 0f
    /** Part of the page the scanner has passed; below 0 before it starts. */
    private var line = -1f
    private var text = ""

    init { setBackgroundColor(ContextCompat.getColor(ctx, R.color.scan_dark)); isClickable = true }

    /** A new photo, and the paper found on it; [page] is null or without corners when it fills the photo. */
    fun show(b: Bitmap, page: ScanPage.Found?, caption: String) {
        photo = b
        quad = page?.corners ?: floatArrayOf(0f, 0f, b.width.toFloat(), 0f, b.width.toFloat(), b.height.toFloat(), 0f, b.height.toFloat())
        sides = page?.corners?.let { page.sides } ?: ScanPage.straight(quad)
        mesh = page?.mesh; scale = page?.scale ?: 1f
        flat = null; clean = null; turned = 0f; line = -1f; text = caption
        invalidate()
    }

    /** The paper leaves the photo and becomes the upright page [page]. */
    suspend fun flatten(page: Bitmap, ms: Long) {
        flat = page
        animate(ms) { turned = it }
    }

    /** The scanner goes over the page once and leaves [page] behind it. */
    suspend fun sweep(page: Bitmap, ms: Long) {
        clean = page
        animate(ms) { line = it }
    }

    private suspend fun animate(ms: Long, step: (Float) -> Unit) = suspendCancellableCoroutine<Unit> { c ->
        val a = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { step(it.animatedValue as Float); invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { if (c.isActive) c.resume(Unit) }
            })
        }
        c.invokeOnCancellation { post { a.cancel() } }
        a.start()
    }

    private fun fit(w: Int, h: Int, room: RectF): RectF {
        val k = min(room.width() / w, room.height() / h)
        val fw = w * k; val fh = h * k
        return RectF(room.centerX() - fw / 2, room.centerY() - fh / 2, room.centerX() + fw / 2, room.centerY() + fh / 2)
    }

    override fun onDraw(c: Canvas) {
        val b = photo ?: return
        val room = RectF(0f, 0f, width.toFloat(), height - 56 * d)
        val on = fit(b.width, b.height, room)
        val k = on.width() / b.width
        c.drawBitmap(b, null, on, smooth)
        // the rest of the photo steps back
        veil.color = Color.argb((150 * turned).toInt(), 0, 0, 0)
        c.drawRect(on, veil)
        val from = FloatArray(8) { if (it % 2 == 0) on.left + quad[it] * k else on.top + quad[it] * k }
        val f = flat
        if (f == null) outline(c, sides.map { s -> FloatArray(s.size) { if (it % 2 == 0) on.left + s[it] * k else on.top + s[it] * k } })
        else {
            val to = fit(f.width, f.height, RectF(room).apply { inset(28 * d, 28 * d) })
            val end = floatArrayOf(to.left, to.top, to.right, to.top, to.right, to.bottom, to.left, to.bottom)
            val now = FloatArray(8) { from[it] + (end[it] - from[it]) * turned }
            val m = Matrix()
            val w = f.width.toFloat(); val h = f.height.toFloat()
            m.setPolyToPoly(floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h), 0, now, 0, 4)
            val bent = mesh?.takeIf { turned < 1f }
            if (bent == null) c.drawBitmap(f, m, smooth)
            else {
                // each part of the page goes from where it lies on the photo to its place
                val nx = bent.nx; val ny = bent.ny
                val at = FloatArray(bent.at.size) {
                    val i = it / 2
                    val a = if (it % 2 == 0) on.left + bent.at[it] / scale * k else on.top + bent.at[it] / scale * k
                    val z = if (it % 2 == 0) to.left + to.width() * (i % nx) / (nx - 1) else to.top + to.height() * (i / nx) / (ny - 1)
                    a + (z - a) * turned
                }
                c.drawBitmapMesh(f, nx - 1, ny - 1, at, 0, null, 0, smooth)
                fun side(n: Int, node: (Int) -> Int) = FloatArray(2 * n) { at[2 * node(it / 2) + it % 2] }
                outline(c, listOf(side(nx) { it }, side(ny) { it * nx + nx - 1 }, side(nx) { ny * nx - 1 - it }, side(ny) { (ny - 1 - it) * nx }))
            }
            if (line < 0) { if (bent == null) outline(c, ScanPage.straight(now)) }
            else {
                val y = to.top + to.height() * line
                clean?.let {
                    c.save(); c.clipRect(to.left, to.top, to.right, y)
                    c.drawBitmap(it, null, to, smooth)
                    c.restore()
                }
                if (line < 1f) {
                    val tail = to.height() * 0.16f
                    glow.shader = LinearGradient(0f, y - tail, 0f, y, red and 0xFFFFFF, (red and 0xFFFFFF) or 0x66000000, Shader.TileMode.CLAMP)
                    c.drawRect(to.left, maxOf(to.top, y - tail), to.right, y, glow)
                    c.drawLine(to.left - 6 * d, y, to.right + 6 * d, y, beam)
                }
            }
        }
        c.drawText(text, width / 2f, height - 22 * d, label)
    }

    private fun outline(c: Canvas, s: List<FloatArray>) = c.drawPath(Path().apply {
        moveTo(s[0][0], s[0][1]); for (l in s) for (i in 2 until l.size step 2) lineTo(l[i], l[i + 1]); close()
    }, edge)
}
