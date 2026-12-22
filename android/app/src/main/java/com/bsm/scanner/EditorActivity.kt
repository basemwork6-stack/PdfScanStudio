package com.bsm.scanner

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max

class EditorActivity : BaseActivity(), PageView.Listener {

    companion object {
        const val EXTRA_URI = "uri"
        const val EXTRA_ACTION = "action"
        const val ACTION_DELETE_PAGES = "delete_pages"
        const val ACTION_SIGN = "sign"
        const val ACTION_AI = "ai"
        const val ACTION_EDIT_TEXT = "edit_text"
        const val ACTION_MOSAIC = "mosaic"
        const val ACTION_STAMP = "stamp"
        const val ACTION_INK = "ink"
        const val ACTION_REORDER = "reorder"
    }

    private lateinit var pv: PageView
    private lateinit var loading: CircularProgressIndicator
    private lateinit var pageLabel: TextView
    private lateinit var optionsBar: LinearLayout
    private lateinit var thumbs: RecyclerView
    private lateinit var toolsRow: LinearLayout
    private lateinit var toolsScroll: View
    private lateinit var currentTool: MaterialButton
    private lateinit var pinTools: MaterialButton
    private lateinit var canvasArea: FrameLayout
    private val toolLabels = HashMap<PageView.Tool, Int>()

    /** Inline (on-page) text editor state. */
    private var inlineEt: EditText? = null
    private var inlineItem: TextItem? = null
    private var inlineIsNew = false
    private val toolButtons = HashMap<PageView.Tool, MaterialButton>()

    private var src: PdfSource? = null
    private var srcUri: Uri? = null
    private var docName = "document.pdf"
    private val pages = ArrayList<PageState>()
    private var cur = -1
    private var dirty = false
    private var overlayDirty = false
    private val undo = ArrayDeque<Pair<Bitmap?, List<TextItem>>>()
    private val thumbCache = LruCache<Int, Bitmap>(60)
    private var pendingExport: File? = null
    private val pendingWrites = ArrayList<kotlinx.coroutines.Job>()

    private val createDoc = registerForActivityResult(object : ActivityResultContracts.CreateDocument("application/pdf") {
        override fun createIntent(context: android.content.Context, input: String): Intent =
            super.createIntent(context, input).apply {
                FileUtil.saveFolderDocUri(context)?.let { putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, it) }
            }
    }) { uri ->
        val f = pendingExport
        if (uri != null && f != null) {
            try {
                contentResolver.openOutputStream(uri, "wt")!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                srcUri = uri
                docName = FileUtil.displayName(this, uri)
                supportActionBar?.title = docName
                try {
                    contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                } catch (_: Exception) {}
                Prefs.addRecent(uri.toString())
                dirty = false
                toast(R.string.saved)
                afterSave?.invoke(); afterSave = null
            } catch (e: Exception) {
                error(e)
            }
        }
    }
    private var afterSave: (() -> Unit)? = null
    /** Eyedropper for text colour: what to do with the picked colour. */
    private var textColorPick: ((Int) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_editor)
        val tb = findViewById<MaterialToolbar>(R.id.toolbar)
        setupToolbar(tb, "")
        pv = findViewById(R.id.pageView)
        pv.listener = this
        loading = findViewById(R.id.loading)
        pageLabel = findViewById(R.id.pageLabel)
        optionsBar = findViewById(R.id.optionsBar)
        thumbs = findViewById(R.id.thumbs)
        toolsRow = findViewById(R.id.toolsRow)
        toolsScroll = findViewById(R.id.toolsScroll)
        currentTool = findViewById(R.id.currentTool)
        pinTools = findViewById(R.id.pinTools)
        canvasArea = findViewById(R.id.canvasArea)
        currentTool.setOnClickListener {
            toolsScroll.visibility = if (toolsScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        pinTools.setOnClickListener {
            val v = !toolsPinned
            Prefs.sp.edit().putBoolean("tools_pinned", v).apply()
            updatePin()
            toast(if (v) R.string.tools_pinned else R.string.tools_unpinned)
        }
        updatePin()
        pv.interceptDown = { val had = inlineEt != null; commitInline(); had }
        findViewById<View>(R.id.prevPage).setOnClickListener { go(shownPage() - 1) }
        findViewById<View>(R.id.nextPage).setOnClickListener { go(shownPage() + 1) }
        pageLabel.textDirection = View.TEXT_DIRECTION_LTR
        pageLabel.setOnClickListener { goToPageDialog() }
        setupScrollList()
        pv.brushColor = Color.WHITE
        buildTools()
        thumbs.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        thumbs.adapter = ThumbAdapter()
        thumbDrag.attachToRecyclerView(thumbs)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (fullscreen) { setFullscreen(false); return }
                if (inlineEt != null) { commitInline(); return }
                if (zoomedSingle) { zoomedSingle = false; updateScrollMode(); return }
                if (pv.tool == PageView.Tool.CROP) { setTool(PageView.Tool.PAN); return }
                if (!dirty) { finish(); return }
                MaterialAlertDialogBuilder(this@EditorActivity)
                    .setTitle(R.string.unsaved_title)
                    .setMessage(R.string.unsaved_msg)
                    .setPositiveButton(R.string.save) { _, _ -> afterSave = { finish() }; save(false) }
                    .setNegativeButton(R.string.discard) { _, _ -> finish() }
                    .setNeutralButton(R.string.cancel, null)
                    .show()
            }
        })

        val uri: Uri? = intent.data ?: if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_URI, Uri::class.java) else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_URI)
        if (uri == null) { finish(); return }
        open(uri)
        // automated test only: place a picture from the emulator's test folder
        intent.getStringExtra("bsm_test_image")?.takeIf { it.startsWith("/data/local/tmp/") }?.let { path ->
            lifecycleScope.launch {
                repeat(60) { if (pv.base == null) kotlinx.coroutines.delay(250) }
                val bmp = withContext(Dispatchers.IO) { FileUtil.decodeImage(this@EditorActivity, Uri.fromFile(File(path)), 2400) }
                    ?: return@launch
                placeStamp(bmp, R.string.tool_image, 0.5f, 0.5f, R.string.image_place_hint)
                testLogStamp = true
                pv.postDelayed({ logStamp() }, 800)
            }
        }
    }

    private var testLogStamp = false

    /** Screen position of the picture being placed (read by the emulator test). */
    private fun logStamp() {
        if (!testLogStamp) return
        val r = pv.stampRect ?: return
        val loc = IntArray(2)
        pv.getLocationOnScreen(loc)
        val a = pv.toView(r.left, r.top); val b = pv.toView(r.right, r.bottom)
        android.util.Log.i("BSMTEST", "stamp ${(loc[0] + a[0]).toInt()} ${(loc[1] + a[1]).toInt()} ${(loc[0] + b[0]).toInt()} ${(loc[1] + b[1]).toInt()}")
    }

    private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_SHORT).show()

    private fun error(e: Throwable) {
        Dialogs.message(this, R.string.error, (e.message ?: e.javaClass.simpleName))
    }

    // ---------------------------------------------------------------- loading
    private fun open(uri: Uri) {
        srcUri = uri
        docName = FileUtil.displayName(this, uri)
        val kind = Office.kindOf(this, uri)
        val office = kind == Office.Kind.DOCX || kind == Office.Kind.XLSX || kind == Office.Kind.PPTX || kind == Office.Kind.OLD_OFFICE
        val image = kind == Office.Kind.IMAGE
        if (office || image) {
            // Word / Excel / a picture: shown as a new PDF that the user can save
            srcUri = null
            docName = DocTools.baseName(docName) + ".pdf"
        }
        supportActionBar?.title = docName
        loading.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val f = withContext(Dispatchers.IO) {
                    when {
                        office -> Office.toPdf(this@EditorActivity, uri)
                        image -> File(cacheDir, "doc_${System.nanoTime()}.pdf").also {
                            PdfOps.merge(this@EditorActivity, listOf(PdfOps.MergeItem.Image(uri)), it, PdfOps.PageSize.FIT, 0f, Prefs.jpegQuality) {}
                        }
                        else -> FileUtil.copyToCache(this@EditorActivity, uri, "doc_${System.nanoTime()}.pdf")
                    }
                }
                if (!office && !image && uri.scheme == "content") {
                    try {
                        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (_: Exception) {}
                    Prefs.addRecent(uri.toString())
                }
                load(f, office || image)
            } catch (e: Throwable) {
                failOpen(e)
            }
        }
    }

    private fun failOpen(e: Throwable) {
        // the screen was rebuilt (rotation, font size): the new one opens the file again
        if (e is kotlinx.coroutines.CancellationException || isFinishing || isDestroyed) return
        loading.visibility = View.GONE
        MaterialAlertDialogBuilder(this@EditorActivity).setTitle(R.string.error)
            .setMessage(getString(R.string.cannot_open) + "\n" + (e.message ?: ""))
            .setPositiveButton(R.string.ok) { _, _ -> finish() }.show()
    }

    /** Shows the working copy [f]; a password-protected PDF asks for its password first. */
    private suspend fun load(f: File, isNew: Boolean) {
        val s = try {
            withContext(Dispatchers.IO) { PdfSource(f) }
        } catch (e: SecurityException) {
            askPassword(f); return
        }
        src = s
        // page sizes are read lazily when a page is shown: big files open instantly
        for (i in 0 until s.pageCount) pages += PageState(i)
        if (isNew) dirty = true
        thumbs.adapter?.notifyDataSetChanged()
        if (pages.isEmpty()) throw RuntimeException(getString(R.string.empty_pdf))
        scrollCache.evictAll()
        showPage(0)
        updateScrollMode()
        if (isNew) toast(R.string.office_opened)
        val action = intent.getStringExtra(EXTRA_ACTION)
        intent.removeExtra(EXTRA_ACTION)
        when (action) {
            ACTION_DELETE_PAGES -> deletePages()
            ACTION_SIGN -> startSignature()
            ACTION_AI -> { setTool(PageView.Tool.AI); toast(R.string.ai_hint_short) }
            ACTION_EDIT_TEXT -> setTool(PageView.Tool.EDIT_TEXT)
            ACTION_MOSAIC -> { setTool(PageView.Tool.MOSAIC); toast(R.string.mosaic_hint) }
            ACTION_STAMP -> startStamp()
            ACTION_INK -> Ink.ask(this) { pencil -> removeInk(pencil) }
            ACTION_REORDER -> { thumbs.visibility = View.VISIBLE; Toast.makeText(this, R.string.reorder_hint, Toast.LENGTH_LONG).show() }
        }
    }

    private fun askPassword(f: File) {
        loading.visibility = View.GONE
        val et = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = getString(R.string.password)
        }
        val box = FrameLayout(this).apply {
            setPadding(Dialogs.dp(context, 24f), Dialogs.dp(context, 8f), Dialogs.dp(context, 24f), 0)
            addView(et)
        }
        MaterialAlertDialogBuilder(this).setTitle(R.string.pdf_locked_title).setMessage(R.string.pdf_locked_msg)
            .setView(box).setCancelable(false)
            .setPositiveButton(R.string.open) { _, _ ->
                loading.visibility = View.VISIBLE
                lifecycleScope.launch {
                    try {
                        val out = File(cacheDir, "doc_${System.nanoTime()}.pdf")
                        withContext(Dispatchers.IO) { PdfTools.unlock(f, et.text.toString(), out) }
                        f.delete()
                        // saved copies are written unprotected, so never over the locked original
                        srcUri = null
                        load(out, false)
                        dirty = true
                    } catch (e: com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException) {
                        toast(R.string.wrong_password)
                        askPassword(f)
                    } catch (e: Throwable) {
                        failOpen(e)
                    }
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> finish() }.show()
    }

    private fun go(i: Int) {
        if (i < 0 || i >= pages.size) return
        if (scrollMode) {
            scrollPos = i
            (scrollList.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(i, 0)
            pageLabel.text = getString(R.string.page_of, i + 1, pages.size)
        }
        if (i == cur) return
        showPage(i)
    }

    private fun shownPage() = if (scrollMode) scrollPos else cur

    private fun goToPageDialog() {
        if (pages.isEmpty()) return
        val et = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = getString(R.string.go_to_page_hint, pages.size)
            setText((shownPage() + 1).toString())
            selectAll()
        }
        val box = FrameLayout(this).apply {
            val m = Dialogs.dp(this@EditorActivity, 22f)
            setPadding(m, Dialogs.dp(this@EditorActivity, 8f), m, 0)
            addView(et)
        }
        val d = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.go_to_page)
            .setView(box)
            .setPositiveButton(R.string.go) { _, _ ->
                et.text.toString().trim().toIntOrNull()?.let { go((it - 1).coerceIn(0, pages.size - 1)) }
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        d.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        et.setOnEditorActionListener { _, _, _ -> d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); true }
        d.show()
        et.requestFocus()
    }

    // ---------------------------------------------------------------- full screen reading
    private var fullscreen = false
    private var exitFull: View? = null

    private fun setFullscreen(on: Boolean) {
        if (on == fullscreen) return
        fullscreen = on
        if (on) { commitInline(); if (pv.tool != PageView.Tool.PAN) setTool(PageView.Tool.PAN) }
        val vis = if (on) View.GONE else View.VISIBLE
        for (id in intArrayOf(R.id.toolbar, R.id.toolsHeader, R.id.prevPage, R.id.nextPage)) findViewById<View>(id)?.visibility = vis
        if (on) {
            toolsVis = toolsScroll.visibility; optionsVis = optionsBar.visibility; thumbsVis = thumbs.visibility
            toolsScroll.visibility = View.GONE; optionsBar.visibility = View.GONE; thumbs.visibility = View.GONE
        } else { toolsScroll.visibility = toolsVis; optionsBar.visibility = optionsVis; thumbs.visibility = thumbsVis }
        val ic = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            ic.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ic.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val b = exitFull ?: com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.materialIconButtonFilledTonalStyle).apply {
                setIconResource(R.drawable.ic_fullscreen_exit)
                contentDescription = getString(R.string.exit_fullscreen)
                Compat.tooltip(this, contentDescription)
                alpha = 0.75f
                setOnClickListener { setFullscreen(false) }
                val m = Dialogs.dp(this@EditorActivity, 10f)
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply { setMargins(m, m, m, m) }
                canvasArea.addView(this)
                exitFull = this
            }
            b.visibility = View.VISIBLE
            b.bringToFront()
        } else {
            ic.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            exitFull?.visibility = View.GONE
        }
    }
    private var toolsVis = View.VISIBLE
    private var optionsVis = View.VISIBLE
    private var thumbsVis = View.VISIBLE

    // ---------------------------------------------------------------- continuous scrolling
    // With the View tool, pages are shown one under the other and scroll up and down.
    // A double tap opens that page alone (zoom); Back returns to the list.
    private lateinit var scrollList: ZoomRecyclerView
    /** 1 = normal sharpness, 2 = pages rendered twice as sharp while zoomed in. */
    private var scrollSharp = 1
    private var scrollMode = false
    private var scrollPos = 0
    private var zoomedSingle = false
    private var listSig = ""
    private val scrollCache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 5).toInt().coerceIn(40 shl 20, 120 shl 20)) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val continuous get() = Prefs.sp.getBoolean("continuous_scroll", true)

    private fun setupScrollList() {
        val lm = LinearLayoutManager(this)
        scrollList = ZoomRecyclerView(this).apply {
            layoutManager = lm
            adapter = ScrollAdapter()
            visibility = View.GONE
            setBackgroundColor(ContextCompat.getColor(this@EditorActivity, R.color.canvas_bg))
            clipToPadding = false
            setPadding(0, Dialogs.dp(context, 6f), 0, Dialogs.dp(context, 52f))
            setItemViewCacheSize(4)
        }
        fun centerPos(): Int {
            val v = scrollList.findChildViewUnder(scrollList.width / 2f, scrollList.height / 2f) ?: return RecyclerView.NO_POSITION
            return scrollList.getChildAdapterPosition(v)
        }
        scrollList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy == 0 && dx == 0) return
                val p = centerPos()
                if (p != RecyclerView.NO_POSITION && p != scrollPos) {
                    scrollPos = p
                    pageLabel.text = getString(R.string.page_of, p + 1, pages.size)
                }
            }
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                // keep the editor's current page in step (menu actions work on it)
                if (state == RecyclerView.SCROLL_STATE_IDLE && scrollMode && scrollPos != cur && scrollPos in pages.indices) showPage(scrollPos)
            }
        })
        scrollList.onZoomEnd = { z ->
            val want = if (z >= 1.6f) 2 else 1
            if (want != scrollSharp) { scrollSharp = want; scrollList.adapter?.notifyDataSetChanged() }
        }
        canvasArea.addView(scrollList, 1, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun updateScrollMode() {
        val want = pv.tool == PageView.Tool.PAN && continuous && !zoomedSingle && pages.isNotEmpty() && cur >= 0
        if (want == scrollMode) return
        scrollMode = want
        if (want) {
            commitInline()
            saveOverlay()
            scrollPos = cur
            listSig = pages.joinToString(",") { "${it.origIndex}/${it.rotation}/${it.crop}" }
            scrollList.adapter?.notifyDataSetChanged()
            if (!Prefs.sp.getBoolean("hint_double_tap", false)) {
                Prefs.sp.edit().putBoolean("hint_double_tap", true).apply()
                toast(R.string.double_tap_zoom)
            }
            (scrollList.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(cur, 0)
            scrollList.visibility = View.VISIBLE
            pv.visibility = View.INVISIBLE
            loading.visibility = View.GONE
            updateLabel()
            // page sizes for the list (cheap: no rendering)
            val s = src
            if (s != null && pages.any { it.widthPt <= 0f }) lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    for (ps in pages.toList()) if (ps.widthPt <= 0f) try { s.size(ps.origIndex).let { ps.widthPt = it.first; ps.heightPt = it.second } } catch (_: Throwable) {}
                }
                if (scrollMode) scrollList.adapter?.notifyDataSetChanged()
            }
        } else {
            scrollList.visibility = View.GONE
            pv.visibility = View.VISIBLE
            val p = scrollPos.coerceIn(0, pages.size - 1)
            if (pages.isNotEmpty() && p != cur) showPage(p) else updateLabel()
        }
    }

    private fun scrollKey(ps: PageState) = "${ps.origIndex}:${ps.rotation}:${ps.overlayFile?.lastModified()}:${ps.crop}|z$scrollSharp"

    /** The page as the list shows it: overlay (brush / AI edits), crop and rotation applied. */
    private fun scrollBitmap(ps: PageState, side: Int): Bitmap? {
        val s = src ?: return null
        val b = try { s.render(ps.origIndex, side) } catch (_: Throwable) { return null }
        if (ps.widthPt <= 0f) { ps.widthPt = b.width.toFloat(); ps.heightPt = b.height.toFloat() }
        var out = b
        pendingWrites.toList().forEach { kotlinx.coroutines.runBlocking { it.join() } }
        ps.overlayFile?.takeIf { it.exists() }?.let { f ->
            BitmapFactory.decodeFile(f.path)?.let { ov ->
                val c = android.graphics.Canvas(out)
                c.drawBitmap(ov, null, android.graphics.Rect(0, 0, out.width, out.height), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                ov.recycle()
            }
        }
        ps.crop?.let { r ->
            val x = (r.left * out.width).toInt().coerceIn(0, out.width - 1); val y = (r.top * out.height).toInt().coerceIn(0, out.height - 1)
            val w = ((r.right - r.left) * out.width).toInt().coerceIn(1, out.width - x); val h = ((r.bottom - r.top) * out.height).toInt().coerceIn(1, out.height - y)
            val c = Bitmap.createBitmap(out, x, y, w, h); if (c !== out) { out.recycle(); out = c }
        }
        if (ps.rotation % 360 != 0) {
            val m = android.graphics.Matrix().apply { postRotate(ps.rotation.toFloat()) }
            val r = Bitmap.createBitmap(out, 0, 0, out.width, out.height, m, true); if (r !== out) { out.recycle(); out = r }
        }
        return out
    }

    /** Height / width of the page as shown in the list. */
    private fun scrollAspect(ps: PageState): Float {
        var w = if (ps.widthPt > 0f) ps.widthPt else 595f
        var h = if (ps.heightPt > 0f) ps.heightPt else 842f
        ps.crop?.let { w *= (it.right - it.left); h *= (it.bottom - it.top) }
        if (ps.rotation % 180 != 0) { val t = w; w = h; h = t }
        return (h / w).coerceIn(0.1f, 10f)
    }

    inner class ScrollAdapter : RecyclerView.Adapter<ScrollAdapter.VH>() {
        inner class VH(val img: ImageView) : RecyclerView.ViewHolder(img)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val img = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.FIT_XY
                setBackgroundColor(Color.WHITE)
                elevation = Dialogs.dp(ctx, 2f).toFloat()
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100).apply {
                    val m = Dialogs.dp(ctx, 8f); setMargins(m, m / 2, m, m / 2)
                }
            }
            return VH(img)
        }

        override fun getItemCount() = pages.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val ps = pages[position]
            val m = Dialogs.dp(this@EditorActivity, 8f)
            val listW = (if (scrollList.width > 0) scrollList.width else resources.displayMetrics.widthPixels) - 2 * m
            val lp = h.img.layoutParams
            lp.height = (listW * scrollAspect(ps)).toInt()
            h.img.layoutParams = lp
            h.img.contentDescription = getString(R.string.page_of, position + 1, pages.size)
            val key = scrollKey(ps)
            val oldKey = h.img.tag as? String
            h.img.tag = key
            val cached = scrollCache.get(key)
            if (cached != null && !cached.isRecycled) { h.img.setImageBitmap(cached); return }
            // same page at another sharpness: keep what is shown until the new one is ready
            val samePage = oldKey != null && oldKey.substringBefore("|z") == key.substringBefore("|z") && h.img.drawable != null
            if (!samePage) h.img.setImageBitmap(thumbCache.get(ps.origIndex)?.takeIf { ps.rotation == 0 && ps.crop == null && !it.isRecycled })
            val side = (kotlin.math.max(listW, 400) * kotlin.math.max(1f, scrollAspect(ps)) * scrollSharp).toInt().coerceIn(600, if (scrollSharp > 1) 3200 else 2200)
            lifecycleScope.launch {
                val b = withContext(Dispatchers.IO) { if (h.img.tag == key) scrollBitmap(ps, side) else null } ?: return@launch
                scrollCache.put(key, b)
                if (h.img.tag == key) h.img.setImageBitmap(b)
                // the real size can differ from the guess: fix the height once
                val want = (listW * b.height / b.width.toFloat()).toInt()
                if (h.img.tag == key && kotlin.math.abs(want - h.img.layoutParams.height) > 2) {
                    h.img.layoutParams = h.img.layoutParams.apply { height = want }
                }
            }
        }
    }

    private fun saveOverlay() {
        if (cur < 0 || cur >= pages.size || !overlayDirty) return
        val ps = pages[cur]
        val ov = pv.overlay
        if (ov != null) {
            val f = File(cacheDir, "ov_${ps.origIndex}.png")
            ps.overlayFile = f
            // write in the background so page changes stay instant
            val snap = ov.copy(Bitmap.Config.ARGB_8888, false)
            val job = lifecycleScope.launch(Dispatchers.IO) { FileUtil.saveBitmap(snap, f, png = true); snap.recycle() }
            pendingWrites += job
        }
        overlayDirty = false
    }

    private fun showPage(i: Int) {
        commitInline()
        saveOverlay()
        cur = i
        undo.clear()
        val ps = pages[i]
        updateLabel()
        if (scrollMode) {
            val sig = pages.joinToString(",") { "${it.origIndex}/${it.rotation}/${it.crop}" }
            if (sig != listSig) { listSig = sig; scrollList.adapter?.notifyDataSetChanged() }
        }
        if (!scrollMode) loading.visibility = View.VISIBLE
        val s = src ?: return
        lifecycleScope.launch {
            val (bmp, ov) = withContext(Dispatchers.IO) {
                if (ps.widthPt <= 0f) s.size(ps.origIndex).let { ps.widthPt = it.first; ps.heightPt = it.second }
                val b = s.render(ps.origIndex, PdfOps.RENDER_SIDE)
                pendingWrites.toList().forEach { it.join() }
                val o = ps.overlayFile?.let { f ->
                    BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inMutable = true })
                }
                Pair(b, o)
            }
            if (cur != i) { bmp.recycle(); return@launch }
            ps.bmpW = bmp.width; ps.bmpH = bmp.height
            val old = pv.base
            val crop = ps.crop?.let { RectF(it.left * bmp.width, it.top * bmp.height, it.right * bmp.width, it.bottom * bmp.height) }
            pv.setPage(bmp, ov, ps.texts, ps.rotation, crop)
            if (old != null && old !== bmp) old.recycle()
            pv.lineBoxes = emptyList()
            if (pv.tool == PageView.Tool.EDIT_TEXT) loadLines()
            loading.visibility = View.GONE
            (thumbs.adapter as ThumbAdapter).notifyDataSetChanged()
            thumbs.scrollToPosition(i)
        }
    }

    private fun updateLabel() {
        pageLabel.text = getString(R.string.page_of, shownPage() + 1, pages.size)
    }

    private fun pxPerPt(): Float {
        val ps = pages[cur]
        return if (ps.widthPt > 0 && ps.bmpW > 0) ps.bmpW / ps.widthPt else 3f
    }

    // ---------------------------------------------------------------- tools UI
    private fun buildTools() {
        fun add(tool: PageView.Tool?, icon: Int, label: Int, action: (() -> Unit)? = null): MaterialButton {
            val b = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                setIconResource(icon)
                iconGravity = MaterialButton.ICON_GRAVITY_TOP
                iconPadding = Dialogs.dp(this@EditorActivity, 2f)
                text = getString(label)
                // large system fonts cut the label off: limit how far it grows
                val fs = resources.configuration.fontScale.coerceIn(0.85f, 1.25f)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 11f * fs)
                isAllCaps = false
                maxLines = 1
                insetTop = 0; insetBottom = 0
                minHeight = 0; minimumHeight = 0
                minWidth = Dialogs.dp(this@EditorActivity, 64f)
                setPadding(Dialogs.dp(context, 6f), Dialogs.dp(context, 4f), Dialogs.dp(context, 6f), Dialogs.dp(context, 4f))
                // the icon takes its place above the label only once it is tinted
                setTextColor(defaultTextColor())
                iconTint = ColorStateList.valueOf(defaultTextColor())
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { if (tool != null) setTool(tool) else action?.invoke() }
            }
            toolsRow.addView(b)
            if (tool != null) { toolButtons[tool] = b; toolLabels[tool] = label }
            return b
        }
        add(PageView.Tool.PAN, R.drawable.ic_pan_tool, R.string.tool_view)
        add(PageView.Tool.TEXT, R.drawable.ic_text_fields, R.string.tool_text)
        add(PageView.Tool.EDIT_TEXT, R.drawable.ic_edit_text, R.string.tool_edit_text)
        add(PageView.Tool.BRUSH, R.drawable.ic_brush, R.string.tool_brush)
        add(PageView.Tool.ERASER, R.drawable.ic_cleaning_services, R.string.tool_eraser)
        add(PageView.Tool.AI, R.drawable.ic_auto_awesome, R.string.tool_ai)
        add(null, R.drawable.ic_no_ink, R.string.tool_ink) { Ink.ask(this) { pencil -> removeInk(pencil) } }
        add(PageView.Tool.MOSAIC, R.drawable.ic_mosaic, R.string.tool_mosaic)
        add(PageView.Tool.SELECT, R.drawable.ic_highlight_alt, R.string.tool_select_text)
        add(PageView.Tool.CROP, R.drawable.ic_crop, R.string.tool_crop)
        add(null, R.drawable.ic_image, R.string.tool_image) { startImageInsert() }
        add(null, R.drawable.ic_draw, R.string.tool_signature) { startSignature() }
        add(null, R.drawable.ic_stamp, R.string.tool_stamp) { startStamp() }
        toolLabels[PageView.Tool.STAMP] = R.string.tool_signature
        add(null, R.drawable.ic_collections, R.string.tool_pages) {
            thumbs.visibility = if (thumbs.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        add(null, R.drawable.ic_add, R.string.tool_add_pages) { addPagesMenu() }
        add(null, R.drawable.ic_rotate_right, R.string.rotate) { rotatePage() }
        add(null, R.drawable.ic_undo, R.string.undo) { doUndo() }
        setTool(PageView.Tool.PAN)
    }

    private val toolsPinned get() = Prefs.sp.getBoolean("tools_pinned", true)

    private fun updatePin() {
        val pinned = toolsPinned
        pinTools.iconTint = ColorStateList.valueOf(if (pinned) ContextCompat.getColor(this, R.color.brand) else defaultTextColor())
        pinTools.alpha = if (pinned) 1f else 0.6f
        pinTools.contentDescription = getString(if (pinned) R.string.unpin_tools else R.string.pin_tools)
        Compat.tooltip(pinTools, pinTools.contentDescription)
        toolsScroll.visibility = if (pinned) View.VISIBLE else View.GONE
    }

    private fun setTool(t: PageView.Tool) {
        if (t != PageView.Tool.TEXT) commitInline()
        if (t != pv.tool && (pv.tool == PageView.Tool.AI || pv.tool == PageView.Tool.MOSAIC)) pv.clearMask()
        if (pv.tool == PageView.Tool.STAMP && t != PageView.Tool.STAMP) { pv.stamp = null; pv.stampRect = null }
        pv.rectMode = false
        pv.tool = t
        val sel = ContextCompat.getColor(this, R.color.brand)
        for ((tool, b) in toolButtons) {
            val on = tool == t || (t == PageView.Tool.PICK && tool == (if (textColorPick != null) PageView.Tool.TEXT else PageView.Tool.BRUSH))
            b.setTextColor(if (on) sel else defaultTextColor())
            b.iconTint = ColorStateList.valueOf(if (on) sel else defaultTextColor())
            b.setBackgroundColor(if (on) (sel and 0x00FFFFFF) or 0x22000000 else Color.TRANSPARENT)
        }
        val shown = if (t == PageView.Tool.PICK && textColorPick != null) PageView.Tool.TEXT
            else if (t == PageView.Tool.PICK) PageView.Tool.BRUSH else t
        val lbl = toolLabels[shown]
        currentTool.text = getString(R.string.tools_header, if (lbl != null) getString(lbl) else "")
        if (!toolsPinned && t != PageView.Tool.PICK) toolsScroll.visibility = View.GONE
        buildOptions(t)
        if (t == PageView.Tool.PAN) zoomedSingle = false
        updateScrollMode()
    }

    private fun defaultTextColor(): Int {
        val ta = obtainStyledAttributes(intArrayOf(com.google.android.material.R.attr.colorOnSurfaceVariant))
        val c = ta.getColor(0, Color.DKGRAY)
        ta.recycle()
        return c
    }

    private fun sizeSlider(): Slider = Slider(this).apply {
        valueFrom = 4f; valueTo = 120f; stepSize = 1f
        value = pv.brushSizeDp.coerceIn(4f, 120f).let { Math.round(it).toFloat() }
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        addOnChangeListener { _, v, _ -> pv.brushSizeDp = v }
        contentDescription = getString(R.string.brush_size)
    }

    private fun iconBtn(icon: Int, desc: Int, click: (MaterialButton) -> Unit): MaterialButton =
        MaterialButton(this, null, com.google.android.material.R.attr.materialIconButtonStyle).apply {
            setIconResource(icon)
            contentDescription = getString(desc)
            Compat.tooltip(this, getString(desc))
            setOnClickListener { click(this) }
        }

    private fun textBtn(label: Int, filled: Boolean, click: () -> Unit): MaterialButton =
        MaterialButton(
            this, null,
            if (filled) com.google.android.material.R.attr.materialButtonStyle
            else com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = getString(label)
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = Dialogs.dp(context, 6f) }
            setOnClickListener { click() }
        }

    private fun rectToggle(): MaterialButton = iconBtn(R.drawable.ic_crop, R.string.rect_mode) { b ->
        pv.rectMode = !pv.rectMode
        b.isSelected = pv.rectMode
        b.iconTint = ColorStateList.valueOf(if (pv.rectMode) ContextCompat.getColor(this, R.color.brand) else defaultTextColor())
        Toast.makeText(this, if (pv.rectMode) R.string.rect_mode_on else R.string.free_mode_on, Toast.LENGTH_SHORT).show()
    }

    private fun buildOptions(t: PageView.Tool) {
        optionsBar.removeAllViews()
        optionsBar.visibility = View.VISIBLE
        when (t) {
            PageView.Tool.PAN -> optionsBar.visibility = View.GONE
            PageView.Tool.TEXT -> buildTextOptions()
            PageView.Tool.EDIT_TEXT -> if (textTarget() != null) buildTextOptions() else {
                optionsBar.addView(TextView(this).apply { text = getString(R.string.edit_text_hint); textSize = 13f })
                loadLines()
            }
            PageView.Tool.MOSAIC -> {
                optionsBar.addView(sizeSlider())
                optionsBar.addView(rectToggle())
            }
            PageView.Tool.SELECT -> {
                optionsBar.addView(TextView(this).apply {
                    text = getString(R.string.select_text_hint)
                    textSize = 12f
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                optionsBar.addView(textBtn(R.string.copy_page_text, false) { copyText(null) })
            }
            PageView.Tool.PICK -> if (textColorPick != null) {
                optionsBar.addView(TextView(this).apply {
                    text = getString(R.string.tap_to_pick_text)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                optionsBar.addView(textBtn(R.string.cancel, false) { textColorPick = null; setTool(PageView.Tool.TEXT) })
            } else buildBrushOptions(t)
            PageView.Tool.BRUSH -> buildBrushOptions(t)
            PageView.Tool.ERASER -> {
                optionsBar.addView(TextView(this).apply { text = getString(R.string.eraser_hint); maxWidth = Dialogs.dp(context, 140f) })
                optionsBar.addView(sizeSlider())
            }
            PageView.Tool.AI -> {
                optionsBar.addView(sizeSlider())
                optionsBar.addView(rectToggle())
                optionsBar.addView(iconBtn(R.drawable.ic_close, R.string.clear_mask) { pv.clearMask() })
                optionsBar.addView(textBtn(R.string.remove, true) { applyAi() })
            }
            PageView.Tool.CROP -> {
                optionsBar.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
                optionsBar.addView(textBtn(R.string.reset, false) {
                    pv.resetCropEdit()
                })
                optionsBar.addView(textBtn(R.string.cancel, false) { setTool(PageView.Tool.PAN) })
                optionsBar.addView(textBtn(R.string.apply, true) { applyCrop() })
            }
            PageView.Tool.STAMP -> {
                val base = pv.base
                optionsBar.addView(iconBtn(R.drawable.ic_crop, R.string.crop_image) { cropStamp() })
                optionsBar.addView(Slider(this).apply {
                    stampSlider = this
                    valueFrom = 10f; valueTo = 100f; stepSize = 1f
                    val w0 = (pv.stampRect?.width() ?: 0f) * 100f / (base?.width ?: 1)
                    value = Math.round(w0.coerceIn(10f, 100f)).toFloat()
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    contentDescription = getString(R.string.size)
                    addOnChangeListener { _, v, fromUser -> if (fromUser) pv.resizeStamp((base?.width ?: 1000) * v / 100f) }
                })
                optionsBar.addView(textBtn(R.string.cancel, false) { setTool(PageView.Tool.PAN) })
                optionsBar.addView(textBtn(R.string.place, true) {
                    if (pv.applyStamp()) { overlayDirty = true; dirty = true }
                    setTool(PageView.Tool.PAN)
                })
            }
        }
    }

    /** Signature: pick the saved one or draw a new one, then drag it into place on the page. */
    private fun startSignature() {
        if (src == null || pv.base == null) return
        commitInline()
        Signature.ask(this) { bmp -> placeStamp(bmp, R.string.tool_signature, 0.35f, 0.7f, R.string.signature_place_hint) }
    }

    private var stampSlider: Slider? = null

    /** Shows [bmp] on the page as a picture that can be dragged, resized at its corners and cropped
     *  until «تثبيت» writes it into the page. */
    private fun placeStamp(bmp: Bitmap, label: Int, widthPart: Float, yPart: Float, hint: Int) {
        val base = pv.base ?: return
        var w = base.width * widthPart
        var h = w * bmp.height / max(1, bmp.width)
        if (h > base.height * 0.6f) { h = base.height * 0.6f; w = h * bmp.width / max(1, bmp.height) }
        val cx = base.width / 2f; val cy = base.height * yPart
        toolLabels[PageView.Tool.STAMP] = label
        setTool(PageView.Tool.STAMP)
        pv.stamp = bmp
        pv.stampRect = RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
        buildOptions(PageView.Tool.STAMP)
        toast(hint)
    }

    /** «صورة»: pick a picture from the phone and place it on the page. */
    private fun startImageInsert() {
        if (src == null || pv.base == null) return
        commitInline()
        pickInsertImage.launch("image/*")
    }

    private val pickInsertImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) { FileUtil.decodeImage(this@EditorActivity, uri, 2400) }
            if (bmp == null) { toast(R.string.image_open_failed); return@launch }
            placeStamp(bmp, R.string.tool_image, 0.5f, 0.5f, R.string.image_place_hint)
        }
    }

    /** Crop the picture being placed; the kept part stays centred where the picture was. */
    private fun cropStamp() {
        val bmp = pv.stamp ?: return
        lifecycleScope.launch {
            val f = withContext(Dispatchers.IO) {
                FileUtil.saveBitmap(bmp, File(cacheDir, "stamp_${System.nanoTime()}.png"), png = true)
            }
            cropStampLauncher.launch(Intent(this@EditorActivity, CropActivity::class.java)
                .putExtra(CropActivity.EXTRA_URI, Uri.fromFile(f))
                .putExtra(CropActivity.EXTRA_PNG, true))
        }
    }

    private val cropStampLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val path = r.data?.getStringExtra(CropActivity.RESULT_PATH)
        if (r.resultCode != android.app.Activity.RESULT_OK || path == null) return@registerForActivityResult
        val old = pv.stamp ?: return@registerForActivityResult
        val rect = pv.stampRect ?: return@registerForActivityResult
        lifecycleScope.launch {
            val nb = withContext(Dispatchers.IO) { android.graphics.BitmapFactory.decodeFile(path) } ?: return@launch
            File(path).delete()
            // same scale as before (page px per picture px), same centre
            val s = rect.width() / max(1, old.width)
            val w = nb.width * s; val h = nb.height * s * (rect.height() / max(1f, old.height * s))
            pv.stamp = nb
            pv.stampRect = RectF(rect.centerX() - w / 2, rect.centerY() - h / 2, rect.centerX() + w / 2, rect.centerY() + h / 2)
            buildOptions(PageView.Tool.STAMP)
            pv.postDelayed({ logStamp() }, 500)
        }
    }

    override fun onStampChanged() {
        logStamp()
        val sl = stampSlider ?: return
        val base = pv.base ?: return
        val r = pv.stampRect ?: return
        val v = Math.round((r.width() * 100f / base.width).coerceIn(sl.valueFrom, sl.valueTo)).toFloat()
        if (sl.value != v) sl.value = v
    }

    /** The text item the text options act on: the one being typed, else the selected one. */
    private fun textTarget(): TextItem? = inlineItem ?: pv.selected

    /** Applies a style change to [item] (if any) and to the defaults for new text. */
    private fun styleText(item: TextItem?, change: (TextItem) -> Unit) {
        if (item != null) {
            val placed = cur >= 0 && pages[cur].texts.contains(item)
            if (placed) beforeEdit()
            change(item)
            if (placed) onEdited()
            Prefs.defaultFont = item.font
            Prefs.defaultTextColor = item.color
            Prefs.defaultTextSize = Math.round(item.sizePx / pxPerPt()).coerceIn(4, 200)
            tBold = item.bold
            if (item === inlineItem) styleInline()
            pv.invalidate()
        }
    }

    private var tBold = false

    private fun buildTextOptions() {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val scroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(row)
        }
        optionsBar.addView(scroll)
        val target = textTarget()
        if (target == null) {
            row.addView(TextView(this).apply {
                text = getString(R.string.text_tool_hint_inline)
                textSize = 12f
                maxWidth = Dialogs.dp(context, 150f)
                setPadding(0, 0, Dialogs.dp(context, 6f), 0)
            })
        }
        val k = if (cur >= 0) pxPerPt() else 3f
        val color = target?.color ?: Prefs.defaultTextColor
        val font = target?.font ?: Prefs.defaultFont
        val sizePt = target?.let { Math.round(it.sizePx / k) } ?: Prefs.defaultTextSize
        val bold = target?.bold ?: tBold

        val sw = Dialogs.swatch(this, color, 30f)
        sw.contentDescription = getString(R.string.text_color)
        fun applyColor(c: Int, item: TextItem?) {
            if (item != null) styleText(item) { it.color = c } else Prefs.defaultTextColor = c
            (sw.background as GradientDrawable).setColor(c)
            if (pv.tool == PageView.Tool.TEXT || pv.tool == PageView.Tool.EDIT_TEXT) buildOptions(pv.tool)
        }
        sw.setOnClickListener {
            val item = textTarget()
            Dialogs.pickColor(this, item?.color ?: Prefs.defaultTextColor,
                { pickTextColor { c -> applyColor(c, item) } }) { c -> applyColor(c, item) }
        }
        row.addView(sw)
        row.addView(iconBtn(R.drawable.ic_colorize, R.string.pick_text_color_from_page) {
            val item = textTarget()
            pickTextColor { c -> applyColor(c, item) }
        })
        row.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = FontUtil.displayName(context, font)
            typeface = FontUtil.typeface(font)
            isAllCaps = false; maxLines = 1; textSize = 12f
            maxWidth = Dialogs.dp(context, 130f)
            setPadding(Dialogs.dp(context, 10f), 0, Dialogs.dp(context, 10f), 0)
            contentDescription = getString(R.string.font)
            setOnClickListener {
                val item = textTarget()
                Dialogs.pickFont(this@EditorActivity) { f ->
                    if (item != null) styleText(item) { it.font = f } else Prefs.defaultFont = f
                    buildOptions(PageView.Tool.TEXT)
                    inlineEt?.requestFocus()
                }
            }
        })
        val sizeLabel = TextView(this).apply {
            text = sizePt.toString(); textSize = 13f; gravity = Gravity.CENTER
            minWidth = Dialogs.dp(context, 26f)
        }
        fun bump(d: Int) {
            val item = textTarget()
            if (item != null) {
                val pt = (Math.round(item.sizePx / pxPerPt()) + d).coerceIn(4, 200)
                styleText(item) { it.sizePx = pt * pxPerPt() }
                sizeLabel.text = pt.toString()
            } else {
                val pt = (Prefs.defaultTextSize + d).coerceIn(4, 200)
                Prefs.defaultTextSize = pt; sizeLabel.text = pt.toString()
            }
        }
        row.addView(iconBtn(R.drawable.ic_remove, R.string.smaller_text) { bump(-2) })
        row.addView(sizeLabel)
        row.addView(iconBtn(R.drawable.ic_add, R.string.bigger_text) { bump(2) })
        row.addView(iconBtn(R.drawable.ic_format_bold, R.string.bold) { b ->
            val item = textTarget()
            val nb = !(item?.bold ?: tBold)
            if (item != null) styleText(item) { it.bold = nb } else tBold = nb
            b.iconTint = ColorStateList.valueOf(if (nb) ContextCompat.getColor(this, R.color.brand) else defaultTextColor())
        }.apply {
            iconTint = ColorStateList.valueOf(if (bold) ContextCompat.getColor(this@EditorActivity, R.color.brand) else defaultTextColor())
        })
        row.addView(iconBtn(R.drawable.ic_content_paste, R.string.paste_text) { pasteText() })
        if (target != null) {
            row.addView(iconBtn(R.drawable.ic_delete, R.string.delete) { deleteText() })
        }
        if (inlineEt != null) {
            optionsBar.addView(iconBtn(R.drawable.ic_check, R.string.done) { commitInline() })
        }
    }

    private fun deleteText() {
        val item = textTarget() ?: return
        if (item === inlineItem) {
            inlineEt?.setText("")
            commitInline()
            return
        }
        beforeEdit()
        pages[cur].texts.remove(item)
        pv.selected = null
        onEdited(); pv.invalidate()
        buildOptions(PageView.Tool.TEXT)
    }

    // ---------------------------------------------------------------- inline text editor
    /** Opens a text box right on the page, at the position of [item] (new or existing). */
    private fun startInline(item: TextItem, isNew: Boolean) {
        commitInline()
        if (cur < 0) return
        val et = android.widget.EditText(this).apply {
            setText(item.text)
            setSelection(item.text.length)
            setPadding(Dialogs.dp(context, 2f), 0, Dialogs.dp(context, 2f), 0)
            minWidth = Dialogs.dp(context, 48f)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            isSingleLine = false
            gravity = Gravity.TOP or Gravity.START
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            background = GradientDrawable().apply {
                setColor(0x22FFFFFF)
                setStroke(Dialogs.dp(context, 1.5f), ContextCompat.getColor(context, R.color.brand),
                    Dialogs.dp(context, 5f).toFloat(), Dialogs.dp(context, 3f).toFloat())
            }
            hint = getString(R.string.type_here)
        }
        inlineEt = et
        inlineItem = item
        inlineIsNew = isNew
        styleInline()
        val p = pv.toView(item.x, item.y)
        val lp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.LEFT).apply {
            leftMargin = p[0].toInt().coerceIn(0, maxOf(0, canvasArea.width - Dialogs.dp(this@EditorActivity, 48f)))
            topMargin = p[1].toInt().coerceIn(0, maxOf(0, canvasArea.height - Dialogs.dp(this@EditorActivity, 30f)))
        }
        et.maxWidth = maxOf(Dialogs.dp(this, 80f), canvasArea.width - lp.leftMargin)
        canvasArea.addView(et, lp)
        pv.hiddenItem = item
        pv.selected = null
        pv.invalidate()
        et.requestFocus()
        et.post {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(et, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        if (pv.tool == PageView.Tool.TEXT || pv.tool == PageView.Tool.EDIT_TEXT) buildOptions(pv.tool)
    }

    /** Copies the style of the inline item onto the on-page editor. */
    private fun styleInline() {
        val et = inlineEt ?: return
        val item = inlineItem ?: return
        et.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, maxOf(8f, item.sizePx * pv.currentScale()))
        et.typeface = FontUtil.typeface(item.font, item.bold)
        et.setTextColor(item.color)
        et.setHintTextColor((item.color and 0x00FFFFFF) or 0x66000000)
    }

    /** Closes the inline editor and stores its text on the page. */
    private fun commitInline() {
        val et = inlineEt ?: return
        val item = inlineItem ?: return
        inlineEt = null
        inlineItem = null
        pv.hiddenItem = null
        val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(et.windowToken, 0)
        canvasArea.removeView(et)
        val t = et.text.toString().trimEnd()
        if (cur >= 0) {
            val list = pages[cur].texts
            when {
                inlineIsNew && t.isNotBlank() -> {
                    beforeEdit(); item.text = t; list.add(item); pv.selected = item; onEdited()
                }
                inlineIsNew -> {}
                t.isBlank() -> { beforeEdit(); list.remove(item); pv.selected = null; onEdited() }
                t != item.text -> {
                    beforeEdit()
                    // Arabic text keeps its right edge when it gets longer or shorter
                    val right = item.x + item.width()
                    item.text = t
                    if (DocLayout.hasArabic(t) && item.angle == 0f) item.x = right - item.width()
                    pv.selected = item; onEdited()
                }
                else -> pv.selected = item
            }
        }
        // the line that was on the page was not changed after all: put the original back
        val r = replacing
        replacing = null
        if (r != null && item === r.item && t == r.text && undo.size == r.undoSize) doUndo()
        pv.invalidate()
        if (pv.tool == PageView.Tool.TEXT || pv.tool == PageView.Tool.EDIT_TEXT) buildOptions(pv.tool)
    }

    private fun buildBrushOptions(t: PageView.Tool) {
        val sw = Dialogs.swatch(this, pv.brushColor, 34f)
        sw.contentDescription = getString(R.string.choose_color)
        sw.setOnClickListener {
            Dialogs.pickColor(this, pv.brushColor, { setTool(PageView.Tool.PICK); toast(R.string.tap_to_pick) }) { c ->
                pv.brushColor = c; (sw.background as GradientDrawable).setColor(c)
            }
        }
        optionsBar.addView(sw)
        optionsBar.addView(iconBtn(R.drawable.ic_colorize, R.string.pick_from_page) {
            setTool(PageView.Tool.PICK); toast(R.string.tap_to_pick)
        })
        optionsBar.addView(sizeSlider())
        optionsBar.addView(rectToggle())
        if (t == PageView.Tool.PICK) pv.tool = PageView.Tool.PICK
    }

    // ---------------------------------------------------------------- PageView.Listener
    override fun beforeEdit() {
        val ov = pv.overlay?.copy(Bitmap.Config.ARGB_8888, true)
        undo.addLast(Pair(ov, pages[cur].texts.map { it.copy() }))
        while (undo.size > 12) undo.removeFirst().first?.recycle()
    }

    override fun onEdited() {
        dirty = true
        overlayDirty = true
    }

    private fun doUndo() {
        val s = undo.removeLastOrNull() ?: run { toast(R.string.nothing_to_undo); return }
        pv.overlay = s.first
        val ps = pages[cur]
        ps.texts.clear(); ps.texts.addAll(s.second)
        pv.selected = null
        if (s.first == null) ps.overlayFile = null
        overlayDirty = true
        dirty = true
        pv.invalidate()
    }

    override fun onTapEmpty(x: Float, y: Float) {
        if (cur < 0) return
        if (pv.tool == PageView.Tool.EDIT_TEXT) { editLineAt(x, y); return }
        val k = pxPerPt()
        val item = TextItem("", x, y, Prefs.defaultTextSize * k, Prefs.defaultTextColor, Prefs.defaultFont, tBold,
            -pages[cur].rotation.toFloat())
        startInline(item, true)
    }

    override fun onTextTapped(item: TextItem) {
        if (pv.tool != PageView.Tool.TEXT && pv.tool != PageView.Tool.EDIT_TEXT) setTool(PageView.Tool.TEXT)
        startInline(item, false)
    }

    /** Switch to the eyedropper; [then] gets the colour tapped on the page. */
    private fun pickTextColor(then: (Int) -> Unit) {
        textColorPick = then
        replacing = null   // a new colour is a change: the line is not put back
        setTool(PageView.Tool.PICK)
        toast(R.string.tap_to_pick_text)
    }

    override fun onColorPicked(color: Int) {
        val t = textColorPick
        if (t != null) {
            textColorPick = null
            setTool(PageView.Tool.TEXT)
            t(color)
            return
        }
        pv.brushColor = color
        setTool(PageView.Tool.BRUSH)
    }

    // ---------------------------------------------------------------- mosaic, handwriting, stamps
    override fun onMosaic() {
        val mask = pv.mask ?: return
        val page = pv.composite()
        val list = pages[cur].texts
        for (t in list) t.draw(Canvas(page))
        val p = Mosaic.make(page, mask, max(8, max(page.width, page.height) / 110))
        page.recycle()
        pv.clearMask()
        if (p == null) return
        beforeEdit()
        val ov = Canvas(pv.ensureOverlay())
        // text boxes lie above the overlay: those touched by the mosaic become part of the page
        val area = RectF(p.left.toFloat(), p.top.toFloat(), (p.left + p.bitmap.width).toFloat(), (p.top + p.bitmap.height).toFloat())
        val under = list.filter { t -> t.angle != 0f || RectF.intersects(area, RectF(t.x, t.y, t.x + t.width(), t.y + t.height())) }
        for (t in under) t.draw(ov)
        list.removeAll(under)
        ov.drawBitmap(p.bitmap, area.left, area.top, null)
        p.bitmap.recycle()
        pages[cur].flat = true
        onEdited()
        pv.invalidate()
        if (!Prefs.sp.getBoolean("hint_mosaic", false)) {
            Prefs.sp.edit().putBoolean("hint_mosaic", true).apply()
            Toast.makeText(this, R.string.mosaic_saved_hint, Toast.LENGTH_LONG).show()
        }
    }

    private fun removeInk(pencil: Boolean) {
        if (pv.base == null) return
        // work on the page that is seen, on its own (the list only shows small pictures of the pages)
        zoomedSingle = true
        updateScrollMode()
        val dlg = progressDialog(R.string.removing)
        lifecycleScope.launch {
            try {
                // the page may still be loading after leaving the list
                repeat(40) { if (loading.visibility == View.VISIBLE) kotlinx.coroutines.delay(100) }
                val at = cur
                val page = pv.composite()
                val patch = withContext(Dispatchers.Default) { Ink.patch(page, pencil) }
                page.recycle()
                if (cur != at) return@launch
                if (patch == null) { Toast.makeText(this@EditorActivity, R.string.ink_none, Toast.LENGTH_LONG).show(); return@launch }
                beforeEdit()
                Canvas(pv.ensureOverlay()).drawBitmap(patch, 0f, 0f, null)
                patch.recycle()
                onEdited()
                pv.invalidate()
            } catch (e: Throwable) {
                error(e)
            } finally { dlg.dismiss() }
        }
    }

    private fun startStamp() {
        if (src == null || pv.base == null) return
        commitInline()
        StampMaker.ask(this) { bmp -> placeStamp(bmp, R.string.tool_stamp, 0.3f, 0.75f, R.string.signature_place_hint) }
    }

    // ---------------------------------------------------------------- changing the text of the page
    private var lines: List<PageText.Piece> = emptyList()
    private var linesOf = -1

    /** The text box that stands for a line of the page being changed, with the line's own text. */
    private class Replacing(val item: TextItem, val text: String, val undoSize: Int)
    private var replacing: Replacing? = null

    /** Finds the lines of the current page: the PDF's own text, or OCR for a scan. */
    private fun loadLines() {
        val s = src ?: return
        if (cur < 0) return
        val ps = pages[cur]
        if (linesOf == ps.origIndex) { showLines(); return }
        pv.lineBoxes = emptyList()
        if (ps.bmpW <= 0) return   // called again when the page is on the screen
        lifecycleScope.launch {
            val own = try {
                withContext(Dispatchers.IO) {
                    val doc = textDoc ?: com.tom_roush.pdfbox.pdmodel.PDDocument.load(s.file).also { textDoc = it }
                    PageText.ofPdf(doc, ps.origIndex, ps.bmpW)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.e("BSM", "page text", e)
                emptyList()
            }
            if (own.isNotEmpty()) { lines = own; linesOf = ps.origIndex; showLines(); return@launch }
            // a scanned page
            Ocr.ensure(this@EditorActivity) {
                val copy = pv.base?.copy(Bitmap.Config.ARGB_8888, false) ?: return@ensure
                val dlg = progressDialog(R.string.reading_text)
                lifecycleScope.launch {
                    try {
                        lines = withContext(Dispatchers.Default) { PageText.ofPicture(this@EditorActivity, copy) }
                        linesOf = ps.origIndex
                        if (lines.isEmpty()) toast(R.string.no_text_found)
                        showLines()
                    } catch (e: Throwable) {
                        error(e)
                    } finally { dlg.dismiss(); copy.recycle() }
                }
            }
        }
    }

    private fun showLines() {
        if (cur < 0 || pages[cur].origIndex != linesOf) return
        pv.lineBoxes = lines.filter { !covered(it) }.map { it.box }
        // where the first line is on the screen, for the emulator test
        pv.lineBoxes.firstOrNull()?.let { r ->
            pv.post {
                val loc = IntArray(2)
                pv.getLocationOnScreen(loc)
                val a = pv.toView(r.centerX(), r.centerY())
                android.util.Log.i("BSMTEST", "line ${(loc[0] + a[0]).toInt()} ${(loc[1] + a[1]).toInt()}")
            }
        }
    }

    /** True when an edit already covers this line, so the original is no longer seen. */
    private fun covered(p: PageText.Piece): Boolean {
        val ov = pv.overlay ?: return false
        val y = p.box.centerY().toInt().coerceIn(0, ov.height - 1)
        return (1..5).count { i -> Color.alpha(ov.getPixel((p.box.left + p.box.width() * i / 6f).toInt().coerceIn(0, ov.width - 1), y)) > 200 } >= 4
    }

    private fun editLineAt(x: Float, y: Float) {
        if (linesOf != pages[cur].origIndex) { loadLines(); return }
        val slop = 10 * resources.displayMetrics.density / max(0.01f, pv.currentScale())
        val p = lines.filter { !covered(it) && RectF(it.box).apply { inset(-slop, -slop) }.contains(x, y) }
            .minByOrNull { kotlin.math.abs(it.box.centerY() - y) }
        if (p == null) { toast(R.string.edit_text_none); return }
        val page = pv.composite()
        val paper = PageText.paper(page, p.box)
        page.recycle()
        val item = PageText.toItem(p)
        beforeEdit()
        val pad = p.box.height() * 0.06f
        Canvas(pv.ensureOverlay()).drawRect(p.box.left - pad, p.box.top - pad, p.box.right + pad, p.box.bottom + pad,
            android.graphics.Paint().apply { color = paper })
        pages[cur].texts.add(item)
        onEdited()
        startInline(item, false)
        replacing = Replacing(item, p.text, undo.size)
    }

    override fun onSwipe(next: Boolean) = go(if (next) cur + 1 else cur - 1)

    override fun onSelectRegion(r: RectF) {
        val b = pv.base ?: return
        copyText(RectF(r.left / b.width, r.top / b.height, r.right / b.width, r.bottom / b.height))
    }

    private var textDoc: com.tom_roush.pdfbox.pdmodel.PDDocument? = null
    private var lastTextError: String? = null

    /** Extracts the PDF text of the current page (or of a normalised region of it) and offers to copy it. */
    private fun copyText(region: RectF?) {
        val s = src ?: return
        val ps = pages[cur]
        lifecycleScope.launch {
            val text = try {
                withContext(Dispatchers.IO) {
                    val doc = textDoc ?: com.tom_roush.pdfbox.pdmodel.PDDocument.load(s.file).also { textDoc = it }
                    val page = doc.getPage(ps.origIndex)
                    if (region == null) {
                        com.tom_roush.pdfbox.text.PDFTextStripper().apply {
                            sortByPosition = true; startPage = ps.origIndex + 1; endPage = ps.origIndex + 1
                        }.getText(doc)
                    } else {
                        val (w, h) = PdfOps.displaySize(page)
                        WordCollector.textIn(doc, ps.origIndex, RectF(region.left * w, region.top * h, region.right * w, region.bottom * h))
                    }
                }.trim()
            } catch (e: Throwable) {
                android.util.Log.e("BSM", "text extraction failed", e)
                lastTextError = e.toString(); ""
            }
            if (text.isEmpty()) {
                Dialogs.message(this@EditorActivity, R.string.copy_text,
                    getString(R.string.no_text_found) + (lastTextError?.let { "\n\n($it)" } ?: ""))
                lastTextError = null
                return@launch
            }
            val et = android.widget.EditText(this@EditorActivity).apply {
                setText(text); setTextIsSelectable(true); minLines = 3; maxLines = 12
                setPadding(Dialogs.dp(context, 20f), Dialogs.dp(context, 8f), Dialogs.dp(context, 20f), Dialogs.dp(context, 8f))
            }
            MaterialAlertDialogBuilder(this@EditorActivity)
                .setTitle(R.string.copy_text)
                .setView(et)
                .setPositiveButton(R.string.copy) { _, _ ->
                    val sel = if (et.hasSelection()) et.text.substring(et.selectionStart, et.selectionEnd) else et.text.toString()
                    copyToClipboard(sel)
                }
                .setNeutralButton(R.string.share) { _, _ ->
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"; putExtra(Intent.EXTRA_TEXT, et.text.toString())
                    }, getString(R.string.share)))
                }
                .setNegativeButton(R.string.close, null).show()
        }
    }

    private fun copyToClipboard(t: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("BSM scanner", t))
        toast(R.string.copied)
    }

    /** Pastes the clipboard text onto the page as a movable text box. */
    private fun pasteText() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (t.isNullOrEmpty()) { toast(R.string.clipboard_empty); return }
        val b = pv.base ?: return
        val k = pxPerPt()
        val item = TextItem(t, b.width * 0.1f, b.height * 0.4f, Prefs.defaultTextSize * k, Prefs.defaultTextColor,
            Prefs.defaultFont, false, -pages[cur].rotation.toFloat())
        beforeEdit()
        pages[cur].texts.add(item)
        pv.selected = item
        onEdited()
        pv.invalidate()
        toast(R.string.pasted_drag)
    }

    // ---------------------------------------------------------------- actions
    private fun applyCrop() {
        val r = pv.currentCropEdit() ?: return
        val b = pv.base ?: return
        val ps = pages[cur]
        val full = r.left <= 1 && r.top <= 1 && r.right >= b.width - 1 && r.bottom >= b.height - 1
        ps.crop = if (full) null else RectF(r.left / b.width, r.top / b.height, r.right / b.width, r.bottom / b.height)
        pv.cropRect = if (full) null else r
        dirty = true
        setTool(PageView.Tool.PAN)
    }

    private fun rotatePage() {
        if (cur < 0) return
        val ps = pages[cur]
        ps.rotation = (ps.rotation + 90) % 360
        pv.pageRotation = ps.rotation
        dirty = true
        thumbs.adapter?.notifyItemChanged(cur)
    }

    private fun applyAi() {
        if (!pv.hasMask()) { toast(R.string.paint_mask_first); return }
        if (Inpaint.supported && Prefs.aiEnabled && !Inpaint.modelReady(this) && !Prefs.sp.getBoolean("ai_asked", false)) {
            Prefs.sp.edit().putBoolean("ai_asked", true).apply()
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.ai_model_title)
                .setMessage(R.string.ai_model_msg)
                .setPositiveButton(R.string.download) { _, _ -> downloadModel(this) { runAi() } }
                .setNegativeButton(R.string.quick_mode) { _, _ -> runAi() }
                .show()
            return
        }
        runAi()
    }

    private fun runAi() {
        val dlg = progressDialog(R.string.removing)
        lifecycleScope.launch {
            try {
                val comp = pv.composite()
                val mask = pv.mask!!
                val useAi = Prefs.aiEnabled && Inpaint.modelReady(this@EditorActivity)
                val patch = withContext(Dispatchers.Default) {
                    try {
                        Inpaint.run(this@EditorActivity, comp, mask, useAi)
                    } catch (e: OutOfMemoryError) {
                        Inpaint.run(this@EditorActivity, comp, mask, false)
                    }
                }
                comp.recycle()
                if (patch != null) {
                    beforeEdit()
                    Canvas(pv.ensureOverlay()).drawBitmap(patch.bitmap, patch.left.toFloat(), patch.top.toFloat(), null)
                    patch.bitmap.recycle()
                    onEdited()
                }
                pv.clearMask()
            } catch (e: Throwable) {
                error(e)
            } finally {
                dlg.dismiss()
            }
        }
    }

    private fun progressDialog(msg: Int): androidx.appcompat.app.AlertDialog {
        val v = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Dialogs.dp(context, 24f), Dialogs.dp(context, 20f), Dialogs.dp(context, 24f), Dialogs.dp(context, 20f))
            addView(CircularProgressIndicator(context).apply { isIndeterminate = true })
            addView(TextView(context).apply {
                text = getString(msg)
                setPadding(Dialogs.dp(context, 16f), 0, 0, 0)
            })
        }
        return MaterialAlertDialogBuilder(this).setView(v).setCancelable(false).show()
    }

    /** Exports the current state to a temp file (or returns the unmodified copy). */
    private fun exportAsync(done: (File) -> Unit) {
        commitInline()
        saveOverlay()
        val s = src ?: return
        if (!dirty) { done(s.file); return }
        val dlg = progressDialog(R.string.saving)
        val snapshot = pages.toList()
        lifecycleScope.launch {
            try {
                val out = File(cacheDir, "export_${System.nanoTime()}.pdf")
                pendingWrites.toList().forEach { it.join() }
                pendingWrites.clear()
                withContext(Dispatchers.IO) {
                    PdfOps.export(s.file, snapshot, out) { ps ->
                        val ov = ps.overlayFile?.let { f ->
                            BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inMutable = true })
                        }
                        val w = if (ps.bmpW > 0) ps.bmpW else ov?.width ?: 1
                        val h = if (ps.bmpH > 0) ps.bmpH else ov?.height ?: 1
                        // a page with a mosaic is written as one picture
                        val under = if (!ps.flat) ov else s.render(ps.origIndex, PdfOps.RENDER_SIDE).also { b ->
                            if (ov != null) Canvas(b).drawBitmap(ov, null, android.graphics.Rect(0, 0, b.width, b.height), null)
                        }
                        val r = PdfOps.overlayWithTexts(under, w, h, ps.texts)
                        if (under !== ov) under?.recycle()
                        if (r !== ov) ov?.recycle()
                        r
                    }
                }
                dlg.dismiss()
                done(out)
            } catch (e: Throwable) {
                dlg.dismiss()
                error(e)
            }
        }
    }

    private fun save(forceAs: Boolean) {
        exportAsync { f ->
            val u = srcUri
            if (!forceAs && u != null && u.scheme == "content") {
                try {
                    contentResolver.openOutputStream(u, "wt")!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                    dirty = false
                    toast(R.string.saved)
                    afterSave?.invoke(); afterSave = null
                    return@exportAsync
                } catch (_: Exception) {
                    // not writable: fall through to "save as"
                }
            }
            pendingExport = f
            val base = docName.removeSuffix(".pdf").removeSuffix(".PDF")
            createDoc.launch(if (forceAs || u == null) "$base.pdf" else "${base}_edited.pdf")
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.editor, menu)
        menu.findItem(R.id.m_continuous)?.isChecked = continuous
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (pages.isEmpty() && item.itemId != android.R.id.home) return true
        when (item.itemId) {
            R.id.m_goto -> goToPageDialog()
            R.id.m_fullscreen -> setFullscreen(true)
            R.id.m_continuous -> {
                val v = !continuous
                Prefs.sp.edit().putBoolean("continuous_scroll", v).apply()
                item.isChecked = v
                if (v) { zoomedSingle = false; if (pv.tool != PageView.Tool.PAN) setTool(PageView.Tool.PAN) }
                updateScrollMode()
            }
            R.id.m_save -> save(false)
            R.id.m_save_as -> save(true)
            R.id.m_share -> exportAsync { f ->
                val named = File(cacheDir, docName.let { if (it.lowercase().endsWith(".pdf")) it else "$it.pdf" })
                f.copyTo(named, overwrite = true)
                FileUtil.shareFile(this, named, "application/pdf")
            }
            R.id.m_print -> exportAsync { f -> PdfOps.print(this, f, docName) }
            R.id.m_rotate -> rotatePage()
            R.id.m_delete_page -> deletePage()
            R.id.m_delete_pages -> deletePages()
            R.id.m_add_pages -> addPagesMenu()
            R.id.m_to_word -> exportAsync { f -> DocTools.convertPdf(this, f, docName, "docx") }
            R.id.m_to_excel -> exportAsync { f -> DocTools.convertPdf(this, f, docName, "xlsx") }
            R.id.m_to_ppt -> exportAsync { f -> DocTools.convertPdf(this, f, docName, "pptx") }
            R.id.m_summary -> exportAsync { f -> DocTools.summary(this, f, docName) }
            R.id.m_move_prev -> movePage(-1)
            R.id.m_move_next -> movePage(1)
            R.id.m_enhance -> exportAsync { f ->
                startActivity(Intent(this, EnhanceActivity::class.java).putExtra(EnhanceActivity.EXTRA_URI, Uri.fromFile(f)))
            }
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun deletePage() {
        if (pages.size <= 1) { toast(R.string.cannot_delete_last); return }
        MaterialAlertDialogBuilder(this)
            .setMessage(getString(R.string.delete_page_q, cur + 1))
            .setPositiveButton(R.string.delete) { _, _ ->
                overlayDirty = false
                pages.removeAt(cur)
                dirty = true
                val n = cur.coerceAtMost(pages.size - 1)
                cur = -1
                thumbs.adapter?.notifyDataSetChanged()
                showPage(n)
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    /** Choose several pages and delete them at once. */
    private fun deletePages() {
        if (pages.isEmpty()) return
        commitInline()
        val names = Array(pages.size) { getString(R.string.page_n, it + 1) }
        val checked = BooleanArray(pages.size)
        val d = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_pages)
            .setMultiChoiceItems(names, checked) { _, which, on -> checked[which] = on }
            .setPositiveButton(R.string.delete, null)
            .setNeutralButton(R.string.select_all, null)
            .setNegativeButton(R.string.cancel, null)
            .show()
        d.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val all = !checked.all { it }
            for (i in checked.indices) { checked[i] = all; d.listView.setItemChecked(i, all) }
        }
        d.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val n = checked.count { it }
            when {
                n == 0 -> toast(R.string.choose_pages_first)
                n == pages.size -> toast(R.string.cannot_delete_all)
                else -> {
                    d.dismiss()
                    saveOverlay()
                    overlayDirty = false
                    for (i in pages.indices.reversed()) if (checked[i]) pages.removeAt(i)
                    dirty = true
                    cur = -1
                    thumbs.adapter?.notifyDataSetChanged()
                    showPage(0)
                    Toast.makeText(this, getString(R.string.pages_deleted, n), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun movePage(d: Int) {
        val j = cur + d
        if (j < 0 || j >= pages.size) return
        saveOverlay()
        val p = pages.removeAt(cur)
        pages.add(j, p)
        cur = j
        dirty = true
        updateLabel()
        thumbs.adapter?.notifyDataSetChanged()
        thumbs.scrollToPosition(j)
    }

    override fun onDestroy() {
        super.onDestroy()
        try { textDoc?.close() } catch (_: Exception) {}
        src?.close()
        try { src?.file?.delete() } catch (_: Exception) {}
    }

    // ---------------------------------------------------------------- add pages (scan / files / blank) while editing

    private val scanLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode != android.app.Activity.RESULT_OK) return@registerForActivityResult
        val res = com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult.fromActivityResultIntent(r.data)
        val pdf = res?.pdf?.uri
        if (pdf != null) insertItems(listOf(PdfOps.MergeItem.Pdf(pdf)))
        else res?.pages?.map { PdfOps.MergeItem.Image(it.imageUri) }?.takeIf { it.isNotEmpty() }?.let { insertItems(it) }
    }

    private val ownCamera = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val paths = r.data?.getStringArrayListExtra(CameraActivity.RESULT_PATHS)
        if (r.resultCode != android.app.Activity.RESULT_OK || paths.isNullOrEmpty()) return@registerForActivityResult
        val dlg = progressDialog(R.string.scan_working)
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.Default) {
                    for (p in paths) ScanPage.scan(this@EditorActivity, Uri.fromFile(File(p)), Prefs.scanLook)?.let {
                        FileUtil.saveBitmap(it, File(p)); it.recycle()
                    }
                }
            } catch (e: Throwable) {
                Toast.makeText(this@EditorActivity, e.message ?: e.toString(), Toast.LENGTH_LONG).show()
            } finally { dlg.dismiss() }
            insertItems(paths.map { PdfOps.MergeItem.Image(Uri.fromFile(File(it))) })
        }
    }

    private val pickAddFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            val items = ArrayList<PdfOps.MergeItem>()
            val dlg = progressDialog(R.string.converting_office)
            for (u in uris) {
                try {
                    when (Office.kindOf(this@EditorActivity, u)) {
                        Office.Kind.PDF -> items += PdfOps.MergeItem.Pdf(u)
                        Office.Kind.DOCX, Office.Kind.XLSX, Office.Kind.PPTX ->
                            items += PdfOps.MergeItem.Pdf(Uri.fromFile(withContext(Dispatchers.IO) { Office.toPdf(this@EditorActivity, u) }))
                        Office.Kind.OLD_OFFICE -> toast(R.string.old_office_unsupported)
                        else -> items += PdfOps.MergeItem.Image(u)
                    }
                } catch (e: Throwable) {
                    Toast.makeText(this@EditorActivity, getString(R.string.convert_failed, FileUtil.displayName(this@EditorActivity, u)), Toast.LENGTH_LONG).show()
                }
            }
            dlg.dismiss()
            if (items.isNotEmpty()) insertItems(items)
        }
    }

    private fun addPagesMenu() {
        if (src == null) return
        commitInline()
        val where = getString(R.string.add_after_page, cur + 1)
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.tool_add_pages) + " • " + where)
            .setItems(arrayOf(getString(R.string.add_scan), getString(R.string.add_files), getString(R.string.add_blank))) { _, w ->
                when (w) {
                    0 -> scanPages()
                    1 -> pickAddFiles.launch(Office.OPEN_MIMES)
                    else -> insertBlank()
                }
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun scanPages() {
        try {
            val b = com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.Builder()
                .setGalleryImportAllowed(Prefs.scanGallery)
                .setResultFormats(com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_PDF)
                .setScannerMode(
                    when (Prefs.scanMode) {
                        "base" -> com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_BASE
                        "filter" -> com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_BASE_WITH_FILTER
                        else -> com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_FULL
                    }
                )
            com.google.mlkit.vision.documentscanner.GmsDocumentScanning.getClient(b.build()).getStartScanIntent(this)
                .addOnSuccessListener { sender ->
                    try { scanLauncher.launch(androidx.activity.result.IntentSenderRequest.Builder(sender).build()) } catch (_: Throwable) { cameraPage() }
                }
                .addOnFailureListener { cameraPage() }
        } catch (_: Throwable) {
            cameraPage()
        }
    }

    private fun cameraPage() {
        Toast.makeText(this, R.string.scanner_unavailable, Toast.LENGTH_LONG).show()
        ownCamera.launch(Intent(this, CameraActivity::class.java).putExtra(CameraActivity.EXTRA_RETURN, true))
    }

    /** Adds an empty page of the current page's size (A4 if unknown). */
    private fun insertBlank() {
        val ps = pages.getOrNull(cur)
        val w = ps?.widthPt?.takeIf { it > 0 }?.toInt() ?: 595
        val h = ps?.heightPt?.takeIf { it > 0 }?.toInt() ?: 842
        val f = File(cacheDir, "blank_${System.nanoTime()}.pdf")
        val d = android.graphics.pdf.PdfDocument()
        val p = d.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(w, h, 1).create())
        p.canvas.drawColor(Color.WHITE)
        d.finishPage(p)
        f.outputStream().use { d.writeTo(it) }
        d.close()
        insertItems(listOf(PdfOps.MergeItem.Pdf(Uri.fromFile(f))))
    }

    /**
     * Inserts new pages after the current one without losing any edit: the new pages are appended
     * to the working PDF (existing pages keep their numbers, so overlays and texts stay movable)
     * and placed in the page order after the current page.
     */
    private fun insertItems(items: List<PdfOps.MergeItem>) {
        val s = src ?: return
        commitInline()
        saveOverlay()
        val at = (cur + 1).coerceIn(0, pages.size)
        val dlg = progressDialog(R.string.adding_pages)
        lifecycleScope.launch {
            try {
                val (combined, added) = withContext(Dispatchers.IO) {
                    val extra = File(cacheDir, "add_${System.nanoTime()}.pdf")
                    PdfOps.merge(this@EditorActivity, items, extra, PdfOps.PageSize.FIT, 0f, Prefs.jpegQuality) {}
                    val out = File(cacheDir, "doc_${System.nanoTime()}.pdf")
                    var n = 0
                    com.tom_roush.pdfbox.pdmodel.PDDocument.load(s.file).use { doc ->
                        com.tom_roush.pdfbox.pdmodel.PDDocument.load(extra).use { add ->
                            n = add.numberOfPages
                            com.tom_roush.pdfbox.multipdf.PDFMergerUtility().appendDocument(doc, add)
                            doc.save(out)
                        }
                    }
                    extra.delete()
                    Pair(out, n)
                }
                val old = s
                val base = old.pageCount
                src = PdfSource(combined)
                try { textDoc?.close() } catch (_: Exception) {}
                textDoc = null
                pages.addAll(at, (base until base + added).map { PageState(it) })
                dirty = true
                dlg.dismiss()
                thumbs.visibility = View.VISIBLE
                thumbs.adapter?.notifyDataSetChanged()
                cur = -1
                showPage(at)
                Toast.makeText(this@EditorActivity, getString(R.string.pages_added, added, at), Toast.LENGTH_LONG).show()
                // the old working copy is no longer needed once nothing renders from it
                kotlinx.coroutines.delay(3000)
                old.close()
                try { old.file.delete() } catch (_: Exception) {}
            } catch (e: Throwable) {
                dlg.dismiss()
                error(e)
            }
        }
    }

    /** Drag thumbnails left / right to reorder pages. */
    private val thumbDrag = androidx.recyclerview.widget.ItemTouchHelper(object :
        androidx.recyclerview.widget.ItemTouchHelper.SimpleCallback(
            androidx.recyclerview.widget.ItemTouchHelper.LEFT or androidx.recyclerview.widget.ItemTouchHelper.RIGHT, 0) {
        override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
            val a = vh.bindingAdapterPosition; val b = target.bindingAdapterPosition
            if (a < 0 || b < 0) return false
            commitInline()
            val curPs = pages.getOrNull(cur)
            val p = pages.removeAt(a); pages.add(b, p)
            if (curPs != null) cur = pages.indexOf(curPs)
            dirty = true
            rv.adapter?.notifyItemMoved(a, b)
            return true
        }
        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
        override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
            super.clearView(rv, vh)
            rv.adapter?.notifyDataSetChanged()
            updateLabel()
        }
    })

    // ---------------------------------------------------------------- thumbnails
    inner class ThumbAdapter : RecyclerView.Adapter<ThumbAdapter.VH>() {
        inner class VH(val root: FrameLayout, val img: ImageView, val num: TextView) : RecyclerView.ViewHolder(root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val root = FrameLayout(ctx).apply {
                layoutParams = RecyclerView.LayoutParams(Dialogs.dp(ctx, 76f), ViewGroup.LayoutParams.MATCH_PARENT)
                setPadding(Dialogs.dp(ctx, 4f), Dialogs.dp(ctx, 6f), Dialogs.dp(ctx, 4f), Dialogs.dp(ctx, 6f))
            }
            val img = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setPadding(Dialogs.dp(ctx, 3f), Dialogs.dp(ctx, 3f), Dialogs.dp(ctx, 3f), Dialogs.dp(ctx, 3f))
            }
            val num = TextView(ctx).apply {
                setBackgroundResource(R.drawable.pill_bg)
                setTextColor(Color.WHITE)
                textSize = 10f
                setPadding(Dialogs.dp(ctx, 6f), 0, Dialogs.dp(ctx, 6f), 0)
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                )
            }
            root.addView(img); root.addView(num)
            return VH(root, img, num)
        }

        override fun getItemCount() = pages.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val ps = pages[position]
            h.num.text = (position + 1).toString()
            if (Build.VERSION.SDK_INT >= 23) h.img.foreground = if (position == cur) ContextCompat.getDrawable(this@EditorActivity, R.drawable.thumb_sel) else null
            else h.root.setBackgroundColor(if (position == cur) 0xFFB3121B.toInt() else Color.TRANSPARENT)
            h.img.rotation = ps.rotation.toFloat()
            h.img.setBackgroundColor(Color.WHITE)
            h.root.setOnClickListener { go(h.bindingAdapterPosition) }
            val cached = thumbCache.get(ps.origIndex)
            h.img.tag = ps.origIndex
            if (cached != null) { h.img.setImageBitmap(cached); return }
            h.img.setImageDrawable(null)
            val s = src ?: return
            lifecycleScope.launch {
                val b = withContext(Dispatchers.IO) { try { s.render(ps.origIndex, 240) } catch (_: Throwable) { null } }
                if (b != null) {
                    thumbCache.put(ps.origIndex, b)
                    if (h.img.tag == ps.origIndex) h.img.setImageBitmap(b)
                }
            }
        }
    }
}

/** Downloads the AI model with a progress dialog, then calls [done] on success. */
fun downloadModel(act: BaseActivity, done: () -> Unit) {
    val bar = LinearProgressIndicator(act).apply { max = 100; isIndeterminate = true }
    val label = TextView(act)
    val box = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(Dialogs.dp(act, 24f), Dialogs.dp(act, 16f), Dialogs.dp(act, 24f), 0)
        addView(label); addView(bar)
    }
    var cancelled = false
    val dlg = MaterialAlertDialogBuilder(act)
        .setTitle(R.string.downloading_model)
        .setView(box)
        .setCancelable(false)
        .setNegativeButton(R.string.cancel) { _, _ -> cancelled = true }
        .show()
    act.lifecycleScope.launch {
        try {
            withContext(Dispatchers.IO) {
                Inpaint.download(act, { d, t ->
                    act.runOnUiThread {
                        if (t > 0) { bar.isIndeterminate = false; bar.progress = (d * 100 / t).toInt() }
                        label.text = String.format("%.1f / %.1f MB", d / 1048576f, maxOf(t, d) / 1048576f)
                    }
                }, { cancelled })
            }
            dlg.dismiss()
            Toast.makeText(act, R.string.model_ready, Toast.LENGTH_SHORT).show()
            done()
        } catch (e: Throwable) {
            dlg.dismiss()
            if (!cancelled) Dialogs.message(act, R.string.error, act.getString(R.string.download_failed) + "\n" + (e.message ?: ""))
        }
    }
}
