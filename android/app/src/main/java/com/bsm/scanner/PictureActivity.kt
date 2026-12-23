package com.bsm.scanner

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min

/** Work on one picture: smart eraser, old photographs, counting, and lifting a signature off paper. */
class PictureActivity : BaseActivity() {
    companion object {
        const val EXTRA_URI = "uri"
        const val EXTRA_KIND = "kind"
        const val ERASE = "erase"; const val RESTORE = "restore"; const val COUNT = "count"; const val SIGN = "sign"

        fun open(ctx: Context, kind: String, uri: Uri) = ctx.startActivity(Intent(ctx, PictureActivity::class.java)
            .putExtra(EXTRA_KIND, kind).putExtra(EXTRA_URI, uri.toString()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private enum class Eraser { MAGIC, WRITING, TEXT }

    private lateinit var kind: String
    private lateinit var view: PicView
    private lateinit var info: TextView
    private lateinit var options: LinearLayout
    private lateinit var tools: LinearLayout
    private lateinit var original: Bitmap
    private lateinit var bmp: Bitmap
    private var loaded = false
    private var changed = false
    private var busy = false
    private val undo = ArrayList<File>()

    // smart eraser
    private var eraser = Eraser.MAGIC
    private var pencil = false
    // counting
    private var items = ArrayList<Counter.Item>()
    private var sense = 50f
    private var counting: Job? = null
    // signature
    private var signColor: Int? = null
    private var lifted: Bitmap? = null

    private val crop = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val p = r.data?.getStringExtra(CropActivity.RESULT_PATH)
        if (r.resultCode == Activity.RESULT_OK && p != null) lifecycleScope.launch {
            val b = withContext(Dispatchers.IO) { FileUtil.decodeImage(this@PictureActivity, Uri.fromFile(File(p)), maxSide()).also { File(p).delete() } } ?: return@launch
            keepForUndo(); original = b; show(b)
            if (kind == COUNT) count() else if (kind == SIGN) lift()
        }
    }

    private val pickPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) startActivity(Intent(this, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_URI, u).putExtra(EditorActivity.EXTRA_ACTION, EditorActivity.ACTION_SIGN)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
    }

    private fun maxSide() = if (kind == ERASE) 2600 else 2000
    private fun dp(v: Float) = Dialogs.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        kind = intent.getStringExtra(EXTRA_KIND) ?: ERASE
        buildUi()
        val uri = Uri.parse(intent.getStringExtra(EXTRA_URI) ?: return finish())
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!changed) { finish(); return }
                MaterialAlertDialogBuilder(this@PictureActivity).setMessage(R.string.pic_leave)
                    .setPositiveButton(R.string.save) { _, _ -> save() }
                    .setNegativeButton(R.string.discard) { _, _ -> finish() }
                    .setNeutralButton(R.string.cancel, null).show()
            }
        })
        lifecycleScope.launch {
            val b = withContext(Dispatchers.IO) { FileUtil.decodeImage(this@PictureActivity, uri, maxSide()) }
            if (b == null) { Toast.makeText(this@PictureActivity, R.string.cannot_open, Toast.LENGTH_LONG).show(); finish(); return@launch }
            original = b; loaded = true; show(b)
            buildTools()
            when (kind) { COUNT -> count(); SIGN -> lift(); RESTORE -> restore() }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        undo.forEach { it.delete() }
    }

    // ---------------------------------------------------------------- screen
    private fun title() = getString(when (kind) { RESTORE -> R.string.t_restore; COUNT -> R.string.cam_count; SIGN -> R.string.tool_signature; else -> R.string.t_smart_erase })

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tb = MaterialToolbar(this)
        root.addView(tb, LinearLayout.LayoutParams(-1, dp(56f)))
        setupToolbar(tb, title())
        val area = FrameLayout(this).apply { setBackgroundColor(ContextCompat.getColor(context, R.color.scan_dark)) }
        view = PicView(this)
        view.onPainted = { buildOptions() }
        view.onTap = { x, y -> tapped(x, y) }
        area.addView(view, FrameLayout.LayoutParams(-1, -1))
        info = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER; maxLines = 3
            setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
            background = GradientDrawable().apply { cornerRadius = dp(16f).toFloat(); setColor(0xAA000000.toInt()) }
            visibility = View.GONE
        }
        area.addView(info, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { setMargins(dp(12f), dp(10f), dp(12f), 0) })
        if (kind == ERASE || kind == RESTORE) area.addView(ImageButton(this).apply {
            setImageResource(R.drawable.ic_compare); imageTintList = ColorStateList.valueOf(Color.WHITE)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x88000000.toInt()) }
            contentDescription = getString(R.string.hold_to_compare); Compat.tooltip(this, null)
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> if (loaded) view.other = original
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.other = null
                }
                true
            }
        }, FrameLayout.LayoutParams(dp(46f), dp(46f), Gravity.BOTTOM or Gravity.END).apply { setMargins(dp(12f), 0, dp(12f), dp(12f)) })
        root.addView(area, LinearLayout.LayoutParams(-1, 0, 1f))
        options = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12f), dp(6f), dp(12f), 0) }
        root.addView(options, LinearLayout.LayoutParams(-1, -2))
        tools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(6f), 0, dp(6f), dp(6f)) }
        root.addView(tools, LinearLayout.LayoutParams(-1, -2))
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, ins ->
            val b = ins.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom); ins
        }
        setContentView(root)
        // dark clock and battery on the light bar; from Android 15 the strip behind them is crimson
        val night = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
        androidx.core.view.WindowCompat.getInsetsController(window, root).isAppearanceLightStatusBars = !night && android.os.Build.VERSION.SDK_INT < 35
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        fun add(id: Int, label: Int, icon: Int) = menu.add(0, id, id, label).setIcon(icon).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        if (kind != SIGN) add(1, R.string.undo, R.drawable.ic_undo)
        add(2, R.string.tool_crop, R.drawable.ic_crop)
        add(3, R.string.share, R.drawable.ic_share)
        add(4, R.string.save, R.drawable.ic_save)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId !in 1..4) return super.onOptionsItemSelected(item)
        if (!loaded || busy) return true
        when (item.itemId) {
            1 -> goBack()
            2 -> lifecycleScope.launch {
                val f = FileUtil.tempFile(this@PictureActivity, "pic", "jpg")
                withContext(Dispatchers.IO) { FileUtil.saveBitmap(if (kind == SIGN) original else bmp, f, quality = 96) }
                crop.launch(Intent(this@PictureActivity, CropActivity::class.java).putExtra(CropActivity.EXTRA_URI, Uri.fromFile(f)))
            }
            3 -> lifecycleScope.launch {
                val f = withContext(Dispatchers.IO) { result() } ?: return@launch
                FileUtil.shareFile(this@PictureActivity, f, mime())
            }
            4 -> save()
        }
        return true
    }

    /** A row of choices; the words stay on one line, the row can be pushed sideways. */
    private fun chips(vararg list: Triple<String, Boolean, () -> Unit>) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4f), 0, dp(4f)) }
        for ((label, on, click) in list) row.addView(TextView(this).apply {
            text = label; textSize = 14f; maxLines = 1; gravity = Gravity.CENTER
            setPadding(dp(16f), dp(9f), dp(16f), dp(9f))
            if (on) setTextColor(Color.WHITE)
            background = GradientDrawable().apply { cornerRadius = dp(20f).toFloat(); setColor(if (on) ContextCompat.getColor(context, R.color.brand) else 0x33888888) }
            setOnClickListener { if (loaded && !busy) click() }
        }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8f) })
        options.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true; addView(row) })
    }

    private fun slider(label: Int, from: Float, to: Float, value: Float, change: (Float, Boolean) -> Unit) {
        val bar = Slider(this)
        bar.apply {
            valueFrom = from; valueTo = to; this.value = value.coerceIn(from, to); contentDescription = getString(label)
            setLabelFormatter { it.toInt().toString() }
            addOnChangeListener { _, v, user -> if (user) change(v, false) }
            addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(s: Slider) {}
                override fun onStopTrackingTouch(s: Slider) = change(s.value, true)
            })
        }
        options.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { setText(label); textSize = 13f; maxLines = 1 })
            addView(bar, LinearLayout.LayoutParams(0, -2, 1f))
        })
    }

    private fun tool(icon: Int, label: Int, on: Boolean, click: () -> Unit) {
        val c = if (on) ContextCompat.getColor(this, R.color.accent) else com.google.android.material.color.MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY)
        tools.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(8f), 0, dp(4f)); contentDescription = getString(label)
            addView(android.widget.ImageView(context).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(c) }, LinearLayout.LayoutParams(dp(26f), dp(26f)))
            addView(TextView(context).apply {
                setText(label); setTextColor(c); gravity = Gravity.CENTER; maxLines = 1
                // large letters of the phone: smaller here rather than broken words
                androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 8, 13, 1, android.util.TypedValue.COMPLEX_UNIT_DIP)
            }, LinearLayout.LayoutParams(-1, dp(30f)))
            setOnClickListener { if (loaded && !busy) click() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun say(text: String?) { info.text = text; info.visibility = if (text == null) View.GONE else View.VISIBLE }

    private fun buildTools() {
        tools.removeAllViews()
        when (kind) {
            ERASE -> {
                fun pick(e: Eraser) { eraser = e; view.clearPaint(); view.boxes = emptyList(); buildTools(); if (e == Eraser.TEXT) findText() }
                tool(R.drawable.ic_auto_fix_high, R.string.erase_magic, eraser == Eraser.MAGIC) { pick(Eraser.MAGIC) }
                tool(R.drawable.ic_draw, R.string.erase_writing, eraser == Eraser.WRITING) { pick(Eraser.WRITING) }
                tool(R.drawable.ic_text_fields, R.string.erase_text, eraser == Eraser.TEXT) { pick(Eraser.TEXT) }
            }
            RESTORE -> {
                tool(R.drawable.ic_auto_fix_high, R.string.restore_repair, false) { restore() }
                tool(R.drawable.ic_palette, R.string.restore_colour, false) { colour() }
                tool(R.drawable.ic_brush, R.string.restore_brush, view.touch == PicView.Touch.PAINT) {
                    view.touch = if (view.touch == PicView.Touch.PAINT) PicView.Touch.MOVE else PicView.Touch.PAINT
                    view.clearPaint(); buildTools()
                }
            }
            SIGN -> {
                tool(R.drawable.ic_save, R.string.sign_keep, false) { keepSignature { Toast.makeText(this, R.string.sign_kept, Toast.LENGTH_LONG).show() } }
                tool(R.drawable.ic_edit_document, R.string.sign_file, false) { keepSignature { try { pickPdf.launch(arrayOf("application/pdf")) } catch (_: Exception) {} } }
            }
        }
        tools.visibility = if (tools.childCount > 0) View.VISIBLE else View.GONE
        buildOptions()
    }

    private fun buildOptions() {
        options.removeAllViews()
        fun brush() = slider(R.string.brush_size, 8f, 80f, view.brush) { v, _ -> view.brush = v }
        when (kind) {
            ERASE -> when (eraser) {
                Eraser.MAGIC -> {
                    view.touch = PicView.Touch.PAINT; say(if (view.strokes.isEmpty() && !changed) getString(R.string.erase_magic_hint) else null)
                    brush()
                    if (view.strokes.isNotEmpty()) chips(Triple(getString(R.string.erase_now), true) { erasePainted() }, Triple(getString(R.string.erase_unpaint), false) { view.clearPaint(); buildOptions() })
                }
                Eraser.WRITING -> {
                    view.touch = PicView.Touch.MOVE; say(getString(R.string.erase_writing_hint))
                    chips(Triple(getString(R.string.ink_colour), !pencil) { pencil = false; buildOptions() }, Triple(getString(R.string.ink_pencil), pencil) { pencil = true; buildOptions() })
                    chips(Triple(getString(R.string.erase_now), true) { eraseWriting() })
                }
                Eraser.TEXT -> {
                    view.touch = PicView.Touch.TAP; say(if (view.boxes.isEmpty()) null else getString(R.string.erase_text_hint))
                    val all = view.chosen.size == view.boxes.size
                    if (view.boxes.isNotEmpty()) chips(Triple(getString(R.string.erase_now), view.chosen.isNotEmpty()) { eraseWords() },
                        Triple(getString(if (all) R.string.select_none else R.string.select_all), false) {
                            if (all) view.chosen.clear() else view.chosen.addAll(view.boxes.indices); view.invalidate(); buildOptions()
                        })
                }
            }
            RESTORE -> {
                val painting = view.touch == PicView.Touch.PAINT
                say(if (painting && view.strokes.isEmpty()) getString(R.string.restore_brush_hint) else null)
                if (painting) brush()
                if (view.strokes.isNotEmpty()) chips(Triple(getString(R.string.erase_now), true) { erasePainted() }, Triple(getString(R.string.erase_unpaint), false) { view.clearPaint(); buildOptions() })
            }
            COUNT -> {
                view.touch = PicView.Touch.TAP
                slider(R.string.count_sense, 0f, 100f, sense) { v, done -> sense = v; if (done) count() }
            }
            SIGN -> {
                fun ink(label: Int, c: Int?) = Triple(getString(label), signColor == c) { signColor = c; lift() }
                chips(ink(R.string.sign_ink_own, null), ink(R.string.sign_ink_black, Color.BLACK), ink(R.string.sign_ink_blue, 0xFF1A3A9E.toInt()))
            }
        }
    }

    private fun show(b: Bitmap) { bmp = b; view.picture = b }

    // ---------------------------------------------------------------- steps
    private suspend fun keepForUndo() {
        val f = FileUtil.tempFile(this, "undo", "jpg"); val b = bmp
        withContext(Dispatchers.IO) { FileUtil.saveBitmap(b, f, quality = 97) }
        undo += f
        while (undo.size > 12) undo.removeAt(0).delete()
    }

    private fun goBack() {
        if (kind == COUNT && undo.isEmpty()) { count(); return }
        if (view.strokes.isNotEmpty()) { view.strokes.removeAt(view.strokes.size - 1); view.invalidate(); buildOptions(); return }
        val f = undo.removeLastOrNull() ?: return
        lifecycleScope.launch {
            val b = withContext(Dispatchers.IO) { FileUtil.decodeImage(this@PictureActivity, Uri.fromFile(f), 4000).also { f.delete() } } ?: return@launch
            show(b); changed = undo.isNotEmpty(); view.boxes = emptyList(); buildTools()
            if (kind == COUNT) { original = b; count() }
        }
    }

    /** Runs [work] on the picture behind a progress window; its result becomes the picture. */
    private fun change(msg: Int, work: suspend (Bitmap) -> Bitmap?) {
        if (busy) return
        busy = true
        val dlg = DocTools.progress(this, msg)
        lifecycleScope.launch {
            try {
                val b = bmp
                val made = withContext(Dispatchers.Default) { work(b) }
                if (made != null) { keepForUndo(); changed = true; show(made) }
                view.clearPaint()
            } catch (e: Throwable) {
                android.util.Log.e("BSM", "picture", e)
                Dialogs.message(this@PictureActivity, R.string.error, e.message ?: e.toString())
            } finally { busy = false; dlg.dismiss(); buildOptions() }
        }
    }

    // ---------------------------------------------------------------- smart eraser
    private fun withModel(then: () -> Unit) {
        if (Inpaint.supported && Prefs.aiEnabled && !Inpaint.modelReady(this) && !Prefs.sp.getBoolean("ai_asked", false)) {
            Prefs.sp.edit().putBoolean("ai_asked", true).apply()
            MaterialAlertDialogBuilder(this).setTitle(R.string.ai_model_title).setMessage(R.string.ai_model_msg)
                .setPositiveButton(R.string.download) { _, _ -> downloadModel(this) { then() } }
                .setNegativeButton(R.string.quick_mode) { _, _ -> then() }.show()
        } else then()
    }

    private fun erasePainted() {
        val strokes = view.strokes.toList()
        if (strokes.isEmpty()) return
        withModel {
            change(R.string.removing) { b ->
                val mask = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
                val c = Canvas(mask)
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.RED; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
                for (s in strokes) { p.strokeWidth = s.width; c.drawPath(s.path, p) }
                eraseParts(b, mask, strokes.map { it.box }, Prefs.aiEnabled && Inpaint.modelReady(this))
            }
        }
    }

    /** Erases what [mask] covers, each group of [parts] by itself: near ones together, far ones each with its own surroundings. */
    private fun eraseParts(b: Bitmap, mask: Bitmap, parts: List<RectF>, ai: Boolean): Bitmap {
        val groups = ArrayList<RectF>()
        for (r in parts) {
            var g = RectF(r)
            while (true) {
                val m = max(g.width(), g.height()) * 0.25f
                val near = groups.firstOrNull { RectF.intersects(it, RectF(g.left - m, g.top - m, g.right + m, g.bottom + m)) } ?: break
                groups.remove(near); g = RectF(g).apply { union(near) }
            }
            groups += g
        }
        val out = b.copy(Bitmap.Config.ARGB_8888, true); val c = Canvas(out)
        for (g in groups) {
            val m = max(g.width(), g.height()) * 0.7f + 40
            val w = Rect((g.left - m).toInt().coerceAtLeast(0), (g.top - m).toInt().coerceAtLeast(0), (g.right + m).toInt().coerceAtMost(b.width), (g.bottom + m).toInt().coerceAtMost(b.height))
            if (w.width() < 2 || w.height() < 2) continue
            val a = Bitmap.createBitmap(out, w.left, w.top, w.width(), w.height()); val k = Bitmap.createBitmap(mask, w.left, w.top, w.width(), w.height())
            val p = try { Inpaint.run(this, a, k, ai) } catch (_: OutOfMemoryError) { Inpaint.run(this, a, k, false) } ?: continue
            c.drawBitmap(p.bitmap, (w.left + p.left).toFloat(), (w.top + p.top).toFloat(), null)
        }
        return out
    }

    private fun eraseWriting() {
        change(R.string.removing) { b ->
            val p = Ink.patch(b, pencil)
            if (p == null) { runOnUiThread { Toast.makeText(this, R.string.ink_none, Toast.LENGTH_LONG).show() }; null }
            else b.copy(Bitmap.Config.ARGB_8888, true).also { Canvas(it).drawBitmap(p, 0f, 0f, null) }
        }
    }

    private fun findText() = Ocr.ensure(this) {
        busy = true
        val dlg = DocTools.progress(this, R.string.reading_text)
        lifecycleScope.launch {
            try {
                val b = bmp
                val words = withContext(Dispatchers.Default) { Ocr.words(this@PictureActivity, b, 1f) }
                if (eraser == Eraser.TEXT) view.boxes = words.filter { it.text.isNotBlank() }.map {
                    val m = (it.y1 - it.y0) * 0.12f; RectF(it.x0 - m, it.y0 - m, it.x1 + m, it.y1 + m)
                }
                if (words.isEmpty()) Toast.makeText(this@PictureActivity, R.string.no_text_found, Toast.LENGTH_LONG).show()
            } catch (e: Throwable) {
                Dialogs.message(this@PictureActivity, R.string.error, e.message ?: e.toString())
            } finally { busy = false; dlg.dismiss(); buildOptions() }
        }
    }

    private fun eraseWords() {
        val list = view.chosen.map { view.boxes[it] }
        if (list.isEmpty()) return
        val rest = view.boxes.filterIndexed { i, _ -> i !in view.chosen }
        change(R.string.removing) { b ->
            val mask = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888); val c = Canvas(mask); val p = Paint().apply { color = Color.RED }
            for (r in list) c.drawRect(r, p)
            // plain paper is filled at once; the model is worth its time only for a few words on a picture
            eraseParts(b, mask, list, list.size <= 4 && Prefs.aiEnabled && Inpaint.modelReady(this)).also { runOnUiThread { view.boxes = rest } }
        }
    }

    // ---------------------------------------------------------------- old photographs
    private fun restore() = change(R.string.restoring) { b ->
        val w = b.width; val h = b.height
        val px = IntArray(w * h); b.getPixels(px, 0, w, 0, 0, w, h)
        // the marks are looked for on a smaller picture
        val k = min(1f, 1200f / max(w, h)); val sw = max(1, (w * k).toInt()); val sh = max(1, (h * k).toInt())
        val small = if (k < 1f) Bitmap.createScaledBitmap(b, sw, sh, true) else b
        val sp = IntArray(sw * sh); small.getPixels(sp, 0, sw, 0, 0, sw, sh)
        val found = Restore.marks(sp, sw, sh)
        if (found.any { it }) {
            val wide = BooleanArray(sw * sh)
            for (i in found.indices) if (found[i]) { val x = i % sw; val y = i / sw
                for (yy in max(0, y - 2)..min(sh - 1, y + 2)) for (xx in max(0, x - 2)..min(sw - 1, x + 2)) wide[yy * sw + xx] = true }
            val m = BooleanArray(w * h) { wide[min(sh - 1, it / w * sh / h) * sw + min(sw - 1, it % w * sw / w)] }
            Inpaint.pushPullFill(px, m, w, h).copyInto(px)
        }
        Restore.freshen(px, w, h, 0.8f)
        Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun colour() {
        fun go() = change(R.string.colouring) { Colorize.run(this, it) }
        if (Colorize.ready(this)) { go(); return }
        MaterialAlertDialogBuilder(this).setTitle(R.string.restore_colour).setMessage(R.string.colour_model_msg)
            .setPositiveButton(R.string.download) { _, _ -> downloadModel(this, { p, c -> Colorize.download(this, p, c) }) { go() } }
            .setNegativeButton(R.string.cancel, null).show()
    }

    // ---------------------------------------------------------------- counting
    private fun count() {
        counting?.cancel()
        say(getString(R.string.counting))
        counting = lifecycleScope.launch {
            delay(60)
            val b = bmp; val s = sense.toInt()
            val k = min(1f, 1000f / max(b.width, b.height))
            items = withContext(Dispatchers.Default) {
                val w = max(1, (b.width * k).toInt()); val h = max(1, (b.height * k).toInt())
                val t = Bitmap.createScaledBitmap(b, w, h, true); val px = IntArray(w * h); t.getPixels(px, 0, w, 0, 0, w, h)
                ArrayList(Counter.find(px, w, h, s).map { Counter.Item(it.x / k, it.y / k, it.r / k) })
            }
            counted()
        }
    }

    private fun counted() {
        view.marks = items.toList()
        say(getString(R.string.count_result, items.size) + "\n" + getString(R.string.count_hint))
    }

    private fun tapped(x: Float, y: Float) {
        if (busy) return
        if (kind == ERASE) {
            val i = view.boxes.indices.firstOrNull { view.boxes[it].contains(x, y) } ?: return
            if (!view.chosen.remove(i)) view.chosen.add(i)
            view.invalidate(); buildOptions()
            return
        }
        if (kind != COUNT || x < 0 || y < 0 || x >= bmp.width || y >= bmp.height) return
        val reach = max(16 * view.dpOnPicture(), 0f)
        val hit = items.minByOrNull { (it.x - x) * (it.x - x) + (it.y - y) * (it.y - y) }
        if (hit != null && (hit.x - x) * (hit.x - x) + (hit.y - y) * (hit.y - y) < reach * reach) items.remove(hit)
        else items += Counter.Item(x, y, items.map { it.r }.sorted().getOrElse(items.size / 2) { 12 * view.dpOnPicture() })
        changed = true
        counted()
    }

    // ---------------------------------------------------------------- signature
    private fun lift() {
        val b = original; val c = signColor
        buildOptions()
        lifecycleScope.launch {
            val cut = withContext(Dispatchers.Default) {
                val px = IntArray(b.width * b.height); b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
                InkCut.cut(px, b.width, b.height, c)
            }
            if (cut == null) { lifted = null; show(b); say(getString(R.string.sign_none)); return@launch }
            val s = Bitmap.createBitmap(cut.px, cut.w, cut.h, Bitmap.Config.ARGB_8888)
            lifted = s; changed = true
            val m = max(cut.w, cut.h) / 12
            show(Bitmap.createBitmap(cut.w + 2 * m, cut.h + 2 * m, Bitmap.Config.ARGB_8888).also { Canvas(it).apply { drawColor(Color.WHITE); drawBitmap(s, m.toFloat(), m.toFloat(), null) } })
            say(null)
        }
    }

    private fun keepSignature(then: () -> Unit) {
        val s = lifted ?: return Toast.makeText(this, R.string.sign_none, Toast.LENGTH_LONG).show()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { Signature.save(this@PictureActivity, s) }
            changed = false
            then()
        }
    }

    // ---------------------------------------------------------------- result
    private fun mime() = if (kind == SIGN) "image/png" else "image/jpeg"

    private fun result(): File? {
        if (kind == SIGN) return lifted?.let { FileUtil.saveBitmap(it, FileUtil.tempFile(this, "sign", "png"), png = true) }
        var b = bmp
        if (kind == COUNT) {
            b = b.copy(Bitmap.Config.ARGB_8888, true)
            view.drawMarks(Canvas(b), items, max(b.width, b.height) / 800f)
        }
        return FileUtil.saveBitmap(b, FileUtil.tempFile(this, "pic", "jpg"), quality = 95)
    }

    private fun save() {
        if (!loaded || busy || !storageReady()) return
        if (kind == SIGN || kind == COUNT) { store(false); return }
        MaterialAlertDialogBuilder(this).setTitle(R.string.save)
            .setItems(arrayOf(getString(R.string.save_as_picture), getString(R.string.save_as_pdf))) { _, i -> store(i == 1) }.show()
    }

    private fun store(pdf: Boolean) {
        lifecycleScope.launch {
            try {
                val type = if (pdf) "application/pdf" else mime()
                val name = when (kind) { SIGN -> "Signature_"; COUNT -> "Count_"; RESTORE -> "Photo_"; else -> "Clean_" } + FileUtil.stamp() + (if (pdf) ".pdf" else if (kind == SIGN) ".png" else ".jpg")
                val uri = withContext(Dispatchers.IO) {
                    val f = if (pdf) FileUtil.tempFile(this@PictureActivity, "pic", "pdf").also { f ->
                        com.tom_roush.pdfbox.pdmodel.PDDocument().use { d -> PdfOps.addImagePage(d, bmp, PdfOps.PageSize.A4, 0f, 92); d.save(f) }
                    } else result()
                    f?.let { FileUtil.saveToPublic(this@PictureActivity, it, name, type).also { _ -> f.delete() } }
                } ?: return@launch
                changed = false
                if (pdf) Prefs.addRecent(uri.toString())
                DocTools.savedDialog(this@PictureActivity, uri, name, type)
            } catch (e: Throwable) {
                Dialogs.message(this@PictureActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }
}
