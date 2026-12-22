package com.bsm.scanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.text.TextPaint
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.tom_roush.pdfbox.pdmodel.PDDocument
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** Mosaic (pixelation) of the painted part of a page. */
object Mosaic {
    class Patch(val bitmap: Bitmap, val left: Int, val top: Int)

    /** [page]: what the page looks like, [mask]: painted where the mosaic goes, [block]: size of a square in pixels. */
    fun make(page: Bitmap, mask: Bitmap, block: Int): Patch? {
        val w = page.width; val h = page.height
        val m = IntArray(w * h); mask.getPixels(m, 0, w, 0, 0, w, h)
        var l = w; var t = h; var r = -1; var b = -1
        for (y in 0 until h) for (x in 0 until w) if (m[y * w + x] ushr 24 != 0) {
            l = min(l, x); r = max(r, x); t = min(t, y); b = max(b, y)
        }
        if (r < 0) return null
        // whole squares, so that nothing of the letters shows at the border
        l = l / block * block; t = t / block * block
        r = min(w, (r / block + 1) * block); b = min(h, (b / block + 1) * block)
        val pw = r - l; val ph = b - t
        val px = IntArray(pw * ph); page.getPixels(px, 0, pw, l, t, pw, ph)
        val out = IntArray(pw * ph)
        var by = 0
        while (by < ph) {
            var bx = 0
            while (bx < pw) {
                val x1 = min(pw, bx + block); val y1 = min(ph, by + block)
                var on = false; var sr = 0; var sg = 0; var sb = 0; var n = 0
                for (y in by until y1) for (x in bx until x1) {
                    if (!on && m[(y + t) * w + x + l] ushr 24 != 0) on = true
                    val c = px[y * pw + x]
                    sr += (c shr 16) and 255; sg += (c shr 8) and 255; sb += c and 255; n++
                }
                if (on) {
                    val c = Color.rgb(sr / n, sg / n, sb / n)
                    for (y in by until y1) for (x in bx until x1) out[y * pw + x] = c
                }
                bx = x1
            }
            by += block
        }
        return Patch(Bitmap.createBitmap(out, pw, ph, Bitmap.Config.ARGB_8888), l, t)
    }
}

/** The lines of text of a page, for changing the text that is already there. */
object PageText {
    /** One line (or one column's part of a line). Everything in pixels of the page picture. */
    class Piece(val text: String, val box: RectF, val base: Float, val size: Float, val color: Int, val bold: Boolean, val font: String, val rtl: Boolean)

    /** Reads the PDF's own text. Empty for a scanned page. */
    fun ofPdf(doc: PDDocument, index: Int, bmpW: Int): List<Piece> {
        val page = PdfExtract.page(doc, index, images = false)
        val k = bmpW / max(1f, page.w)
        return pieces(page.words.filter { !it.hidden }, k)
    }

    /** Reads a scanned page with OCR. Call from a background thread. */
    fun ofPicture(ctx: Context, page: Bitmap, langs: List<String>? = null): List<Piece> =
        pieces(if (langs == null) Ocr.words(ctx, page, 1f) else Ocr.words(ctx, page, 1f, langs = langs), 1f)

    private fun pieces(words: List<DocLayout.Word>, k: Float): List<Piece> {
        val out = ArrayList<Piece>()
        for (line in DocLayout.lines(words)) for (seg in line.segments()) {
            val l = DocLayout.Line(seg)
            val first = l.logical.first()
            val latinFont = when {
                first.font.contains("times", true) || first.font.contains("serif", true) && !first.font.contains("sans", true) -> "serif"
                first.font.contains("cour", true) || first.font.contains("mono", true) -> "monospace"
                else -> "sans-serif"
            }
            // the box of a word can be tighter than its letters: a part of the size above and below the base line
            val top = min(l.y0, l.base - l.size * 0.85f); val bottom = max(l.y1, l.base + l.size * 0.3f)
            out += Piece(l.logical.joinToString(" ") { it.text }, RectF(l.x0 * k, top * k, l.x1 * k, bottom * k), l.base * k, l.size * k,
                0xFF000000.toInt() or first.color, seg.count { it.bold } * 2 > seg.size, if (l.rtl) FontUtil.CLAUDE else latinFont, l.rtl)
        }
        return out
    }

    /** The text of [p] as a movable text box that sits where the original is and is as wide. */
    fun toItem(p: Piece): TextItem {
        val t = TextItem(p.text, p.box.left, p.box.top, p.size, p.color, p.font, p.bold)
        val fit = (p.box.width() / max(1f, t.width() - 2)).coerceIn(0.7f, 1.35f)
        t.sizePx = p.size * fit
        t.x = if (p.rtl) p.box.right - t.width() else p.box.left
        t.y = p.base - t.layout().getLineBaseline(0)
        return t
    }

    /** The colour around [r] on [page]: what the paper under the text looks like. */
    fun paper(page: Bitmap, r: RectF): Int {
        val px = ArrayList<Int>()
        val pad = max(2, (r.height() * 0.12f).toInt())
        val l = (r.left - pad).toInt(); val rr = (r.right + pad).toInt(); val t = (r.top - pad).toInt(); val b = (r.bottom + pad).toInt()
        fun add(x: Int, y: Int) { if (x in 0 until page.width && y in 0 until page.height) px += page.getPixel(x, y) }
        val step = max(1, (rr - l) / 120)
        for (x in l..rr step step) { add(x, t); add(x, b) }
        for (y in t..b step 2) { add(l, y); add(rr, y) }
        if (px.isEmpty()) return Color.WHITE
        px.sortBy { Color.red(it) + Color.green(it) + Color.blue(it) }
        return px[px.size * 6 / 10] or 0xFF000000.toInt()
    }
}

/** Rubber stamps made in the app: «معتمد», «مدفوع», a company name in a circle, with or without the date. */
object StampMaker {
    private val colors = intArrayOf(0xFFB3121B.toInt(), 0xFF1A3A9E.toInt(), 0xFF1B7A35.toInt(), 0xFF222222.toInt())

    enum class Shape { BOX, CIRCLE, PLAIN }

    /** Draws a stamp on a transparent background. [ring]: small text around a circle stamp. */
    fun draw(text: String, ring: String, date: String?, color: Int, shape: Shape): Bitmap {
        val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; typeface = FontUtil.typeface(FontUtil.CLAUDE, true); textAlign = Paint.Align.CENTER }
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.STROKE }
        if (shape == Shape.CIRCLE) {
            val s = 720; val c = s / 2f
            val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888); val cv = Canvas(bmp)
            line.strokeWidth = 14f; cv.drawCircle(c, c, c - 12, line)
            line.strokeWidth = 6f; cv.drawCircle(c, c, c - 34, line)
            val inner = if (ring.isNotBlank()) c - 128 else c - 60
            if (ring.isNotBlank()) {
                cv.drawCircle(c, c, inner, line)
                p.textSize = 62f
                val path = Path().apply { addArc(RectF(c - inner - 26, c - inner - 26, c + inner + 26, c + inner + 26), 160f, 220f) }
                val len = PathMeasure(path, false).length
                while (p.measureText(ring) > len && p.textSize > 20) p.textSize -= 2f
                cv.drawTextOnPath(ring, path, 0f, 0f, p)
            }
            p.textSize = 150f
            while (p.measureText(text) > inner * 1.75f && p.textSize > 24) p.textSize -= 3f
            val mid = c - (p.ascent() + p.descent()) / 2 - if (date != null) 34 else 0
            cv.drawText(text, c, mid, p)
            if (date != null) { p.textSize = 56f; cv.drawText(date, c, mid + 92, p) }
            return bmp
        }
        p.textSize = 170f
        val dp = TextPaint(p).apply { textSize = 70f }
        val w = max(p.measureText(text), if (date != null) dp.measureText(date) else 0f)
        val th = p.descent() - p.ascent(); val dh = if (date != null) dp.descent() - dp.ascent() else 0f
        val pad = if (shape == Shape.BOX) 60f else 8f
        val bw = (w + pad * 2 + 24).toInt(); val bh = (th + dh + pad * 1.1f).toInt()
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888); val cv = Canvas(bmp)
        if (shape == Shape.BOX) {
            line.strokeWidth = 14f; cv.drawRoundRect(RectF(9f, 9f, bw - 9f, bh - 9f), 34f, 34f, line)
            line.strokeWidth = 5f; cv.drawRoundRect(RectF(28f, 28f, bw - 28f, bh - 28f), 20f, 20f, line)
        }
        val y = pad * 0.55f - p.ascent()
        cv.drawText(text, bw / 2f, y, p)
        if (date != null) cv.drawText(date, bw / 2f, y + p.descent() - dp.ascent(), dp)
        return bmp
    }

    /** Asks for the words, shape and colour with a live preview. */
    fun ask(act: BaseActivity, done: (Bitmap) -> Unit) {
        val sp = Prefs.sp
        fun dp(v: Float) = Dialogs.dp(act, v)
        var color = sp.getInt("stamp_color", colors[0])
        var shape = Shape.values()[sp.getInt("stamp_shape", 0).coerceIn(0, 2)]
        val preview = ImageView(act).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.WHITE); setPadding(dp(8f), dp(8f), dp(8f), dp(8f)) }
        val text = EditText(act).apply { setText(sp.getString("stamp_text", null) ?: act.getString(R.string.stamp_approved)); setSingleLine(); hint = act.getString(R.string.stamp_text) }
        val ring = EditText(act).apply { setText(sp.getString("stamp_ring", "")); setSingleLine(); hint = act.getString(R.string.stamp_ring) }
        val date = MaterialSwitch(act).apply { setText(R.string.stamp_date); isChecked = sp.getBoolean("stamp_date", true) }
        fun make() = draw(text.text.toString().trim().ifEmpty { " " }, ring.text.toString().trim(),
            if (date.isChecked) SimpleDateFormat("yyyy/MM/dd", Locale.US).format(Date()) else null, color, shape)
        fun show() { ring.visibility = if (shape == Shape.CIRCLE) View.VISIBLE else View.GONE; preview.setImageBitmap(make()) }

        fun row(vararg views: View) = HorizontalScrollView(act).apply {
            isHorizontalScrollBarEnabled = false
            addView(LinearLayout(act).apply { gravity = Gravity.CENTER_VERTICAL; for (v in views) addView(v) })
        }
        fun chip(label: Int, click: () -> Unit) = MaterialButton(act, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(label); isAllCaps = false; textSize = 13f; minWidth = 0; minimumWidth = 0
            setPadding(dp(12f), 0, dp(12f), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6f) }
            setOnClickListener { click() }
        }
        val presets = intArrayOf(R.string.stamp_approved, R.string.stamp_paid, R.string.stamp_received, R.string.stamp_urgent, R.string.stamp_secret,
            R.string.stamp_copy, R.string.stamp_draft, R.string.stamp_rejected).map { s -> chip(s) { text.setText(s); show() } }
        val shapes = listOf(R.string.stamp_box to Shape.BOX, R.string.stamp_circle to Shape.CIRCLE, R.string.stamp_plain to Shape.PLAIN)
            .map { (s, v) -> chip(s) { shape = v; show() } }
        val dots = colors.map { c -> Dialogs.swatch(act, c, 30f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(30f), dp(30f)).apply { marginEnd = dp(10f) }
            setOnClickListener { color = c; show() }
        } }
        val watch = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = show()
        }
        text.addTextChangedListener(watch); ring.addTextChangedListener(watch)
        date.setOnCheckedChangeListener { _, _ -> show() }
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(8f), dp(20f), 0)
            addView(preview, LinearLayout.LayoutParams(-1, dp(130f)))
            addView(text); addView(row(*presets.toTypedArray()))
            addView(ring); addView(row(*shapes.toTypedArray()))
            addView(row(*dots.toTypedArray()), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) })
            addView(date)
        }
        show()
        MaterialAlertDialogBuilder(act).setTitle(R.string.tool_stamp).setView(android.widget.ScrollView(act).apply { addView(root) })
            .setPositiveButton(R.string.ok) { _, _ ->
                sp.edit().putString("stamp_text", text.text.toString()).putString("stamp_ring", ring.text.toString())
                    .putInt("stamp_color", color).putInt("stamp_shape", shape.ordinal).putBoolean("stamp_date", date.isChecked).apply()
                done(make())
            }
            .setNegativeButton(R.string.cancel, null).show()
    }
}

/** Handwriting removal on pictures; see [InkRemover]. */
object Ink {
    fun remove(b: Bitmap, pencil: Boolean): Bitmap {
        val w = b.width; val h = b.height
        val px = IntArray(w * h); b.getPixels(px, 0, w, 0, 0, w, h)
        InkRemover.remove(px, w, h, pencil)
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Only the pixels that change, on a transparent background (for the page overlay), or null when nothing was found. */
    fun patch(b: Bitmap, pencil: Boolean): Bitmap? {
        val w = b.width; val h = b.height
        val px = IntArray(w * h); b.getPixels(px, 0, w, 0, 0, w, h)
        val old = px.copyOf()
        InkRemover.remove(px, w, h, pencil)
        // two pixels wider than the ink, so no outline of it shines through at the edge
        val keep = BooleanArray(w * h)
        var n = 0
        for (i in px.indices) if (px[i] != old[i]) {
            n++
            val x = i % w; val y = i / w
            for (yy in max(0, y - 2)..min(h - 1, y + 2)) for (xx in max(0, x - 2)..min(w - 1, x + 2)) keep[yy * w + xx] = true
        }
        for (i in px.indices) if (!keep[i]) px[i] = 0
        return if (n == 0) null else Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Asks which kind of writing to take away. */
    fun ask(act: BaseActivity, then: (pencil: Boolean) -> Unit) {
        val items = arrayOf(act.getString(R.string.ink_colour) + "\n" + act.getString(R.string.ink_colour_hint),
            act.getString(R.string.ink_pencil) + "\n" + act.getString(R.string.ink_pencil_hint))
        MaterialAlertDialogBuilder(act).setTitle(R.string.tool_ink)
            .setItems(items) { _, w -> then(w == 1) }
            .setNegativeButton(R.string.cancel, null).show()
    }
}
