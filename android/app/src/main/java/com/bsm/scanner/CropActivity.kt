package com.bsm.scanner

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/** Crop + rotate one image. Returns the path of the result (JPEG) in RESULT_PATH. */
class CropActivity : BaseActivity() {
    companion object {
        const val EXTRA_URI = "uri"
        const val EXTRA_ROTATION = "rotation"
        /** Keep transparency (signatures): the result is a PNG instead of a JPEG. */
        const val EXTRA_PNG = "png"
        /** Four free corners: the page between them is made straight (a photographed sheet of paper). */
        const val EXTRA_CORNERS = "corners"
        /** With [EXTRA_CORNERS]: where the corners are at first (8 numbers), and the shape (width / height) of the result. */
        const val EXTRA_QUAD = "quad"
        const val EXTRA_RATIO = "ratio"
        const val RESULT_PATH = "path"
        /** The corners that were chosen, when the picture was not turned. */
        const val RESULT_QUAD = "quad"
    }

    private lateinit var view: CropView
    private val corners get() = intent.getBooleanExtra(EXTRA_CORNERS, false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tb = MaterialToolbar(this)
        root.addView(tb, LinearLayout.LayoutParams(-1, Dialogs.dp(this, 56f)))
        setupToolbar(tb, getString(if (corners) R.string.crop_corners else R.string.crop_image))
        view = CropView(this)
        val area = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        area.addView(view, FrameLayout.LayoutParams(-1, -1))
        root.addView(area, LinearLayout.LayoutParams(-1, 0, 1f))
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(Dialogs.dp(context, 12f), Dialogs.dp(context, 8f), Dialogs.dp(context, 12f), Dialogs.dp(context, 8f))
        }
        fun btn(text: Int, icon: Int, style: Int, click: () -> Unit) = MaterialButton(this, null, style).apply {
            setIconResource(icon); isAllCaps = false; maxLines = 1
            contentDescription = getString(text)
            setOnClickListener { click() }
            // turning is told by its picture alone: words next to it break when the phone shows large letters
            if (style == com.google.android.material.R.attr.materialButtonStyle) setText(text)
            else { iconPadding = 0; iconSize = Dialogs.dp(context, 26f); Compat.tooltip(this, getString(text)) }
            bar.addView(this, LinearLayout.LayoutParams(0, -1, if (this.text.isEmpty()) 1f else 2f).apply { marginEnd = Dialogs.dp(context, 6f) })
        }
        val tonal = com.google.android.material.R.attr.materialButtonOutlinedStyle
        btn(R.string.rotate_left, R.drawable.ic_rotate_left, tonal) { view.rotate(-90) }
        btn(R.string.rotate, R.drawable.ic_rotate_right, tonal) { view.rotate(90) }
        btn(R.string.apply, R.drawable.ic_check, com.google.android.material.R.attr.materialButtonStyle) { finishCrop() }
        root.addView(bar)
        setContentView(root)

        val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_URI, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_URI)
        val rot = intent.getIntExtra(EXTRA_ROTATION, 0)
        if (uri == null) { finish(); return }
        lifecycleScope.launch {
            val b = withContext(Dispatchers.IO) { if (corners) ScanPage.load(this@CropActivity, uri) else FileUtil.decodeImage(this@CropActivity, uri) }
            if (b == null) { finish(); return@launch }
            val q = intent.getFloatArrayExtra(EXTRA_QUAD)?.takeIf { it.size == 8 }
            val found = if (corners && q == null) withContext(Dispatchers.Default) { ScanPage.find(b) } else null
            view.shape = intent.getFloatExtra(EXTRA_RATIO, 0f)
            view.setImage(b)
            if (corners) view.setCorners(q ?: found?.corners, found?.sides)
            if (rot != 0) view.rotate(rot)
        }
    }

    private fun finishCrop() {
        if (!view.ready) return
        lifecycleScope.launch {
            val f = withContext(Dispatchers.IO) {
                val out = view.result() ?: return@withContext null
                if (intent.getBooleanExtra(EXTRA_PNG, false))
                    FileUtil.saveBitmap(out, File(cacheDir, "crop_${System.nanoTime()}.png"), png = true)
                else FileUtil.saveBitmap(out, File(cacheDir, "crop_${System.nanoTime()}.jpg"), quality = 95)
            }
            if (f == null) return@launch
            setResult(Activity.RESULT_OK, Intent().putExtra(RESULT_PATH, f.path).putExtra(RESULT_QUAD, view.chosen()))
            finish()
        }
    }
}

class CropView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private var bmp: Bitmap? = null
    private val crop = RectF()
    private val m = Matrix()
    private val inv = Matrix()
    private val d = resources.displayMetrics.density
    private val shade = Paint().apply { color = 0xAA000000.toInt() }
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = 2 * resources.displayMetrics.density }
    private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFC8202A.toInt(); strokeWidth = 2 * resources.displayMetrics.density }
    private val bp = Paint(Paint.FILTER_BITMAP_FLAG)
    private var grab = 0
    /** Corners of the page, clockwise from the top left, or null for a plain rectangle. */
    private var quad: FloatArray? = null
    /** The edges of the page between the corners, which bend with the paper: points x, y of the top, right, bottom and left side. */
    private var sides: List<FloatArray> = emptyList()
    private var held = -1
    private var turned = false
    /** Width / height of the card between the corners, 0 for a sheet of paper. */
    var shape = 0f
    fun chosen(): FloatArray? = if (turned) null else quad
    val ready get() = bmp != null
    private var last = FloatArray(2)

    fun setImage(b: Bitmap) {
        bmp = b
        crop.set(0f, 0f, b.width.toFloat(), b.height.toFloat())
        fit(); invalidate()
    }

    /** Free corners from now on, starting at [q] or at the corners of the picture; [along]: the edges between them, straight when null. */
    fun setCorners(q: FloatArray?, along: List<FloatArray>? = null) {
        val b = bmp ?: return
        val w = b.width.toFloat(); val h = b.height.toFloat()
        quad = q?.let { c -> FloatArray(8) { c[it].coerceIn(0f, if (it % 2 == 0) w else h) } } ?: floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h)
        sides = along?.takeIf { q != null && shape == 0f } ?: ScanPage.straight(quad!!)
        invalidate()
    }

    fun rotate(deg: Int) {
        val b = bmp ?: return
        turned = true
        val mm = Matrix().apply { postRotate(deg.toFloat()) }
        val nb = Bitmap.createBitmap(b, 0, 0, b.width, b.height, mm, true)
        bmp = nb
        crop.set(0f, 0f, nb.width.toFloat(), nb.height.toFloat())
        quad?.let { q ->
            // the corners turn with the picture, and the first one is again the top left
            val t = FloatArray(8)
            for (i in 0 until 4) {
                val x = q[i * 2]; val y = q[i * 2 + 1]
                val j = (i + (if (deg > 0) 1 else 3)) % 4
                t[j * 2] = if (deg > 0) b.height - y else y
                t[j * 2 + 1] = if (deg > 0) x else b.width - x
            }
            quad = t
            val s = sides.map { l -> FloatArray(l.size) { if (deg > 0) (if (it % 2 == 0) b.height - l[it + 1] else l[it - 1]) else (if (it % 2 == 0) l[it + 1] else b.width - l[it - 1]) } }
            sides = List(4) { s[(it + (if (deg > 0) 3 else 1)) % 4] }
        }
        fit(); invalidate()
    }

    private fun fit() {
        val b = bmp ?: return
        if (width == 0) return
        val pad = 20 * d
        val s = min((width - 2 * pad) / b.width, (height - 2 * pad) / b.height)
        m.setScale(s, s)
        m.postTranslate((width - b.width * s) / 2, (height - b.height * s) / 2)
        m.invert(inv)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { fit() }

    override fun onDraw(c: Canvas) {
        val b = bmp ?: return
        c.save(); c.concat(m)
        c.drawBitmap(b, 0f, 0f, bp)
        val w = b.width.toFloat(); val h = b.height.toFloat()
        quad?.let { q ->
            c.drawPath(Path().apply { fillType = Path.FillType.EVEN_ODD; addRect(0f, 0f, w, h, Path.Direction.CW); addPath(outline(sides)) }, shade)
            c.restore()
            val s = q.copyOf(); m.mapPoints(s)
            c.drawPath(outline(sides).apply { transform(m) }, frame)
            for (i in 0 until 8) { val (x, y) = handleAt(q, i).let { (x, y) -> floatArrayOf(x, y).also(m::mapPoints) }; c.drawCircle(x, y, (if (i < 4) 10 else 7) * d, handle) }
            if (held in 0..3) loupe(c, b, q[held * 2], q[held * 2 + 1], s[held * 2])
            return
        }
        c.drawRect(0f, 0f, w, crop.top, shade)
        c.drawRect(0f, crop.bottom, w, h, shade)
        c.drawRect(0f, crop.top, crop.left, crop.bottom, shade)
        c.drawRect(crop.right, crop.top, w, crop.bottom, shade)
        c.restore()
        val r = RectF(crop); m.mapRect(r)
        c.drawRect(r, frame)
        for (p in listOf(r.left to r.top, r.right to r.top, r.left to r.bottom, r.right to r.bottom,
            r.centerX() to r.top, r.centerX() to r.bottom, r.left to r.centerY(), r.right to r.centerY()))
            c.drawCircle(p.first, p.second, 8 * d, handle)
    }

    private fun outline(s: List<FloatArray>) = Path().apply {
        moveTo(s[0][0], s[0][1]); for (l in s) for (i in 2 until l.size step 2) lineTo(l[i], l[i + 1]); close()
    }

    /** The edge [s] between two new corners: turned and stretched, bent as before. */
    private fun moved(s: FloatArray, ax: Float, ay: Float, bx: Float, by: Float, w: Float, h: Float): FloatArray {
        val n = s.size; val ux = s[n - 2] - s[0]; val uy = s[n - 1] - s[1]; val k = ux * ux + uy * uy
        if (n <= 4 || k == 0f) return floatArrayOf(ax, ay, bx, by)
        val vx = bx - ax; val vy = by - ay
        val c = (vx * ux + vy * uy) / k; val d = (vy * ux - vx * uy) / k
        return FloatArray(n) {
            val x = s[it and 1.inv()] - s[0]; val y = s[it or 1] - s[1]
            if (it % 2 == 0) (ax + c * x - d * y).coerceIn(0f, w) else (ay + d * x + c * y).coerceIn(0f, h)
        }
    }

    /** Handles 0 to 3 are the corners, 4 to 7 the middles of the sides that follow them. */
    private fun handleAt(q: FloatArray, i: Int): Pair<Float, Float> {
        if (i < 4) return q[i * 2] to q[i * 2 + 1]
        val s = sides[i - 4]; val n = s.size / 2
        return if (n > 2) s[n / 2 * 2] to s[n / 2 * 2 + 1] else (s[0] + s[2]) / 2 to (s[1] + s[3]) / 2
    }

    /** The corner under the finger, enlarged at the top of the screen, on the side away from the finger. */
    private fun loupe(c: Canvas, b: Bitmap, x: Float, y: Float, screenX: Float) {
        val r = 56 * d
        val cx = if (screenX > width / 2f) r + 12 * d else width - r - 12 * d; val cy = r + 12 * d
        val zoom = 2.5f * FloatArray(9).also { m.getValues(it) }[Matrix.MSCALE_X]
        c.save()
        c.clipPath(Path().apply { addCircle(cx, cy, r, Path.Direction.CW) })
        c.drawColor(Color.BLACK)
        c.translate(cx - x * zoom, cy - y * zoom); c.scale(zoom, zoom)
        c.drawBitmap(b, 0f, 0f, bp)
        c.restore()
        c.drawCircle(cx, cy, r, frame)
        c.drawLine(cx - 10 * d, cy, cx + 10 * d, cy, handle); c.drawLine(cx, cy - 10 * d, cx, cy + 10 * d, handle)
    }

    private fun touchCorners(q: FloatArray, b: Bitmap, action: Int, p: FloatArray): Boolean {
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val s = FloatArray(9).also { m.getValues(it) }[Matrix.MSCALE_X]
                held = (0 until 8).minByOrNull { val (x, y) = handleAt(q, it); hypot(x - p[0], y - p[1]) + (if (it < 4) 0f else 8 * d / s) } ?: -1
                val (x, y) = handleAt(q, held)
                if (hypot(x - p[0], y - p[1]) > 44 * d / s) held = -1
                last = p
            }
            MotionEvent.ACTION_MOVE -> if (held >= 0) {
                val n = q.copyOf()
                for (i in if (held < 4) listOf(held) else listOf(held - 4, (held - 3) % 4)) {
                    n[i * 2] = (n[i * 2] + p[0] - last[0]).coerceIn(0f, b.width.toFloat())
                    n[i * 2 + 1] = (n[i * 2 + 1] + p[1] - last[1]).coerceIn(0f, b.height.toFloat())
                }
                if (convex(n, b.width / 20f)) {
                    // only the edges at a corner that moved
                    sides = sides.mapIndexed { i, s ->
                        val e = (i + 1) % 4 * 2
                        if (n[i * 2] == q[i * 2] && n[i * 2 + 1] == q[i * 2 + 1] && n[e] == q[e] && n[e + 1] == q[e + 1]) s
                        else moved(s, n[i * 2], n[i * 2 + 1], n[e], n[e + 1], b.width.toFloat(), b.height.toFloat())
                    }
                    quad = n
                }
                last = p
            }
            else -> held = -1
        }
        invalidate()
        return true
    }

    /** The corners still go around the page, no closer to each other than [least]. */
    private fun convex(q: FloatArray, least: Float): Boolean = (0 until 4).all { i ->
        val a = i * 2; val b = (i + 1) % 4 * 2; val c = (i + 2) % 4 * 2
        val ux = q[b] - q[a]; val uy = q[b + 1] - q[a + 1]; val vx = q[c] - q[b]; val vy = q[c + 1] - q[b + 1]
        hypot(ux, uy) > least && ux * vy - uy * vx > 0.1f * hypot(ux, uy) * hypot(vx, vy)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val b = bmp ?: return false
        val p = floatArrayOf(e.x, e.y); inv.mapPoints(p)
        quad?.let { return touchCorners(it, b, e.actionMasked, p) }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val s = FloatArray(9).also { m.getValues(it) }[Matrix.MSCALE_X]
                val tol = 28 * d / s
                grab = 0
                if (abs(p[0] - crop.left) < tol) grab = grab or 1
                if (abs(p[0] - crop.right) < tol) grab = grab or 4
                if (abs(p[1] - crop.top) < tol) grab = grab or 2
                if (abs(p[1] - crop.bottom) < tol) grab = grab or 8
                if (grab == 0 && crop.contains(p[0], p[1])) grab = 16
                last = p
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = p[0] - last[0]; val dy = p[1] - last[1]
                val minS = b.width / 20f
                if (grab == 16) {
                    crop.offset(dx.coerceIn(-crop.left, b.width - crop.right), dy.coerceIn(-crop.top, b.height - crop.bottom))
                } else {
                    if (grab and 1 != 0) crop.left = (crop.left + dx).coerceIn(0f, crop.right - minS)
                    if (grab and 4 != 0) crop.right = (crop.right + dx).coerceIn(crop.left + minS, b.width.toFloat())
                    if (grab and 2 != 0) crop.top = (crop.top + dy).coerceIn(0f, crop.bottom - minS)
                    if (grab and 8 != 0) crop.bottom = (crop.bottom + dy).coerceIn(crop.top + minS, b.height.toFloat())
                }
                last = p
                invalidate()
            }
        }
        return true
    }

    fun result(): Bitmap? {
        val b = bmp ?: return null
        quad?.let { return if (shape > 0) ScanPage.cutCard(b, it, shape, 1984) else ScanPage.page(b, ScanPage.find(b, byHand = sides)) }
        val l = crop.left.toInt().coerceIn(0, b.width - 1); val t = crop.top.toInt().coerceIn(0, b.height - 1)
        val r = crop.right.toInt().coerceIn(l + 1, b.width); val bo = crop.bottom.toInt().coerceIn(t + 1, b.height)
        return Bitmap.createBitmap(b, l, t, r - l, bo - t)
    }
}
