package com.bsm.scanner

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import kotlin.math.max
import kotlin.math.min

/** Finger-drawn signature pad. */
class SignaturePad(ctx: Context) : View(ctx) {
    private val strokes = ArrayList<Pair<Path, Int>>()
    private var cur: Path? = null
    var color = Color.BLACK
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        strokeWidth = 3.2f * density
    }
    private val bounds = RectF()
    private var hasBounds = false
    private val guide = Paint().apply { color = 0x33888888; strokeWidth = 1.5f * density }
    private var lx = 0f; private var ly = 0f

    fun isEmpty() = strokes.isEmpty()
    fun clear() { strokes.clear(); hasBounds = false; invalidate() }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.WHITE)
        val y = height * 0.75f
        c.drawLine(width * 0.08f, y, width * 0.92f, y, guide)
        for ((p, col) in strokes) { paint.color = col; c.drawPath(p, paint) }
    }

    private fun grow(x: Float, y: Float) {
        if (!hasBounds) { bounds.set(x, y, x, y); hasBounds = true } else bounds.union(x, y)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val p = Path().apply { moveTo(e.x, e.y) }
                cur = p; strokes += Pair(p, color); lx = e.x; ly = e.y; grow(e.x, e.y)
            }
            MotionEvent.ACTION_MOVE -> {
                val p = cur ?: return true
                for (i in 0 until e.historySize) {
                    val hx = e.getHistoricalX(i); val hy = e.getHistoricalY(i)
                    p.quadTo(lx, ly, (lx + hx) / 2, (ly + hy) / 2); lx = hx; ly = hy; grow(hx, hy)
                }
                p.quadTo(lx, ly, (lx + e.x) / 2, (ly + e.y) / 2); lx = e.x; ly = e.y; grow(e.x, e.y)
            }
            MotionEvent.ACTION_UP -> { cur?.lineTo(e.x, e.y); cur = null }
        }
        invalidate()
        return true
    }

    /** The signature cropped to its strokes, on a transparent background, at 2x resolution. */
    fun export(): Bitmap? {
        if (strokes.isEmpty() || !hasBounds) return null
        val pad = paint.strokeWidth * 2
        val l = max(0f, bounds.left - pad); val t = max(0f, bounds.top - pad)
        val r = min(width.toFloat(), bounds.right + pad); val b = min(height.toFloat(), bounds.bottom + pad)
        val k = 2f
        val bmp = Bitmap.createBitmap(max(1, ((r - l) * k).toInt()), max(1, ((b - t) * k).toInt()), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.scale(k, k); c.translate(-l, -t)
        for ((p, col) in strokes) { paint.color = col; c.drawPath(p, paint) }
        return bmp
    }
}

object Signature {
    private fun file(ctx: Context) = File(ctx.filesDir, "signature.png")

    fun saved(ctx: Context): Bitmap? = file(ctx).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }

    fun save(ctx: Context, b: Bitmap) = file(ctx).outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }

    /** Asks for a signature (saved one or a new drawing) and returns it as a transparent bitmap. */
    fun ask(act: BaseActivity, done: (Bitmap) -> Unit) {
        val old = saved(act)
        if (old != null) {
            MaterialAlertDialogBuilder(act).setTitle(R.string.tool_signature)
                .setItems(arrayOf(act.getString(R.string.use_saved_signature), act.getString(R.string.new_signature))) { _, w ->
                    if (w == 0) done(old) else draw(act, done)
                }.show()
        } else draw(act, done)
    }

    private fun draw(act: BaseActivity, done: (Bitmap) -> Unit) {
        val pad = SignaturePad(act)
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Dialogs.dp(act, 16f), Dialogs.dp(act, 8f), Dialogs.dp(act, 16f), 0)
        }
        root.addView(TextView(act).apply { setText(R.string.sign_here); alpha = 0.75f })
        root.addView(pad, LinearLayout.LayoutParams(-1, Dialogs.dp(act, 220f)).apply { topMargin = Dialogs.dp(act, 6f) })
        val colors = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        for (c in listOf(Color.BLACK, 0xFF1A3A9E.toInt(), 0xFFB3121B.toInt())) {
            colors.addView(Dialogs.swatch(act, c, 30f).apply {
                setOnClickListener { pad.color = c }
                layoutParams = LinearLayout.LayoutParams(Dialogs.dp(act, 30f), Dialogs.dp(act, 30f)).apply { marginEnd = Dialogs.dp(act, 10f); topMargin = Dialogs.dp(act, 8f) }
            })
        }
        colors.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
        colors.addView(MaterialButton(act, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            setText(R.string.clear); setOnClickListener { pad.clear() }
        })
        root.addView(colors)
        val d = MaterialAlertDialogBuilder(act).setTitle(R.string.new_signature).setView(root)
            .setPositiveButton(R.string.ok, null).setNegativeButton(R.string.cancel, null).show()
        d.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val b = pad.export() ?: return@setOnClickListener
            try { file(act).outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } } catch (_: Exception) {}
            d.dismiss()
            done(b)
        }
    }
}
