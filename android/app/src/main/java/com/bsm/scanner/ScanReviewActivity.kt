package com.bsm.scanner

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The scanned pages, one at a time (compare with the photo, pictures of the looks, take again, turn, crop,
 * read the text) or all together (reorder by long-press and drag, select). Then everything is saved as ONE PDF, as images, or printed.
 */
class ScanReviewActivity : BaseActivity() {
    companion object {
        const val EXTRA_START_SCAN = "start_scan"
        const val EXTRA_AS_DOCUMENT = "as_document"
        const val EXTRA_IMAGES = "images"
        /** The pictures are finished: shown as they are until another look is chosen. */
        const val EXTRA_KEEP = "keep"
        /** False: the pages are cut out already, only their light and colours are made those of a scanner. */
        const val EXTRA_CUT = "cut"
        /** The camera mode (and its choice) the pictures were made in, to take a finished picture again. */
        const val EXTRA_FROM = "from"
        const val EXTRA_OPTION = "option"
        /** One or two sides of a card: photo, cut out card and corners (8 numbers or empty) of each, for one sheet. */
        const val EXTRA_CARD = "card"
        const val EXTRA_CARD_PART = "card_part"
        const val EXTRA_CARD_RATIO = "card_ratio"
    }

    private val pages = ArrayList<File>()
    private val selected = HashSet<File>()
    private lateinit var saveBtn: MaterialButton
    private lateinit var selectAllBtn: MaterialButton
    private lateinit var grid: RecyclerView
    private lateinit var looks: com.google.android.material.chip.ChipGroup
    private lateinit var empty: View
    private val adapter = Adapter()
    private lateinit var pager: RecyclerView
    private val pageAdapter = PageAdapter()
    /** One page at a time, or all of them in a grid. */
    private var single = true
    /** The page on the screen in the single view, and whether its photo is shown instead. */
    private var current = 0
    private var comparing = false
    private var docName = ""
    private val lookPictures = HashMap<Int, ImageView>()
    private val lookFrames = HashMap<Int, View>()
    private var thumbsOf = ""
    private var thumbsJob: kotlinx.coroutines.Job? = null
    /** Pages that are being made: buttons that need a page wait for them. */
    private var adding = false
    private var asDocument = true
    private var saved = false
    private var editIndex = -1
    private var editSide = -1
    private val dir by lazy { File(cacheDir, "scan_session").apply { mkdirs() } }
    private val cache = object : android.util.LruCache<String, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private val ownCamera = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val paths = r.data?.getStringArrayListExtra(CameraActivity.RESULT_PATHS)
        if (r.resultCode == Activity.RESULT_OK && !paths.isNullOrEmpty()) addPages(paths.map { Uri.fromFile(File(it)) })
        else if (pages.isEmpty()) finish()
    }

    /** A new photo in the place of the page [editIndex]. */
    private val retakeCamera = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val paths = r.data?.getStringArrayListExtra(CameraActivity.RESULT_PATHS)
        if (r.resultCode == Activity.RESULT_OK && !paths.isNullOrEmpty()) addPages(paths.map { Uri.fromFile(File(it)) }, instead = editIndex)
    }

    private val pickGallery = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { addPages(it) }

    private val editLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val path = r.data?.getStringExtra(CropActivity.RESULT_PATH) ?: return@registerForActivityResult
        val i = editIndex
        if (i in pages.indices) {
            val f = pages[i]
            val side = editSide; editSide = -1
            if (side >= 0) {
                val q = r.data?.getFloatArrayExtra(CropActivity.RESULT_QUAD)
                work(listOf(f)) {
                    File(path).copyTo(cardOf(f, side), overwrite = true)
                    File(path).delete()
                    File(cardOf(f, side).path + ".q").writeText(q?.joinToString(" ") ?: "")
                    val s = stateOf(f)
                    drawCard(f, ScanPage.ORIGINAL, s.turn, photoOf(f))
                    render(f, s)
                }
                return@registerForActivityResult
            }
            work(listOf(f)) {
                File(path).copyTo(flatOf(f), overwrite = true)
                File(path).delete()
                val s = stateOf(f); s.own = true; s.save(f)
                render(f, s)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scan_review)
        setupToolbar(findViewById<MaterialToolbar>(R.id.toolbar))
        asDocument = intent.getBooleanExtra(EXTRA_AS_DOCUMENT, true)
        grid = findViewById(R.id.grid)
        empty = findViewById(R.id.empty)
        docName = savedInstanceState?.getString("name") ?: "Scan_${FileUtil.stamp()}"
        grid.layoutManager = GridLayoutManager(this, 2)
        grid.adapter = adapter
        drag.attachToRecyclerView(grid)

        saveBtn = findViewById(R.id.savePdf)
        selectAllBtn = findViewById(R.id.selectAll)
        looks = findViewById(R.id.looks)
        saveBtn.setOnClickListener { chooseSave() }
        selectAllBtn.setOnClickListener {
            if (selected.size == pages.size) selected.clear() else { selected.clear(); selected.addAll(pages) }
            adapter.notifyDataSetChanged(); update()
        }
        findViewById<View>(R.id.print).setOnClickListener { printAll() }
        findViewById<View>(R.id.scanMore).setOnClickListener { addMore() }
        setupPages()
        val keep = intent.getBooleanExtra(EXTRA_KEEP, false)
        looks.check(LOOKS.first { it.look == if (keep) ScanPage.ORIGINAL else Prefs.scanLook }.chip)
        for (l in LOOKS) findViewById<View>(l.chip).setOnClickListener {
            looks.check(l.chip)
            if (l.look != ScanPage.ORIGINAL) Prefs.scanLook = l.look
            setLook(targets(), l.look)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (saved || pages.isEmpty()) { finish(); return }
                MaterialAlertDialogBuilder(this@ScanReviewActivity)
                    .setTitle(R.string.unsaved_title).setMessage(R.string.scan_not_saved)
                    .setPositiveButton(R.string.save_all_one_pdf) { _, _ -> savePdf(open = false, finishAfter = true) }
                    .setNegativeButton(R.string.discard) { _, _ -> finish() }
                    .setNeutralButton(R.string.cancel, null).show()
            }
        })

        if (savedInstanceState == null) {
            dir.listFiles()?.forEach { it.deleteRecursively() }
            if (intent.getBooleanExtra(EXTRA_START_SCAN, false)) scan()
            intent.getStringArrayListExtra(EXTRA_CARD)?.let { addCard(it) }
            intent.getStringArrayListExtra(EXTRA_IMAGES)?.let { l ->
                addPages(l.map { Uri.fromFile(File(it)) }, if (keep) ScanPage.ORIGINAL else Prefs.scanLook,
                    cut = !keep && intent.getBooleanExtra(EXTRA_CUT, true))
            }
        } else {
            dir.listFiles()?.filter { it.isFile && it.length() > 0 }?.sortedBy { it.name }?.let { pages.addAll(it) }
            single = savedInstanceState.getBoolean("single", true)
        }
        showView()
        savedInstanceState?.getInt("page")?.let { goTo(it) }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("name", docName); out.putBoolean("single", single); out.putInt("page", current)
    }

    private fun addMore() {
        MaterialAlertDialogBuilder(this).setTitle(R.string.scan_more)
            .setItems(arrayOf(getString(R.string.scan_from_camera), getString(R.string.cam_gallery))) { _, w ->
                if (w == 0) scan() else try { pickGallery.launch("image/*") } catch (_: Exception) {}
            }.show()
    }

    // ---------------------------------------------------------------- one page at a time
    private fun setupPages() {
        pager = findViewById(R.id.pager)
        val lm = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        pager.layoutManager = lm
        pager.adapter = pageAdapter
        PagerSnapHelper().attachToRecyclerView(pager)
        pager.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                val p = lm.findFirstCompletelyVisibleItemPosition()
                if (state == RecyclerView.SCROLL_STATE_IDLE && p >= 0 && p != current) { compare(false); current = p; pageChanged() }
            }
        })
        findViewById<View>(R.id.prev).setOnClickListener { goTo(current - 1) }
        findViewById<View>(R.id.next).setOnClickListener { goTo(current + 1) }
        findViewById<View>(R.id.compare).setOnClickListener { compare(!comparing) }
        findViewById<View>(R.id.finishScan).setOnClickListener { chooseSave() }
        findViewById<View>(R.id.toolbar).setOnClickListener { rename() }

        val dp = { v: Float -> Dialogs.dp(this, v) }
        val strip = findViewById<LinearLayout>(R.id.lookStrip)
        for (l in LOOKS) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
                contentDescription = getString(l.label)
                setOnClickListener { pickLook(l.look) }
            }
            val pic = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(Color.WHITE) }
            box.addView(pic, LinearLayout.LayoutParams(dp(62f), dp(62f)))
            box.addView(TextView(this).apply {
                setText(l.label); textSize = 12f; gravity = Gravity.CENTER; maxLines = 1
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(3f) })
            lookPictures[l.look] = pic; lookFrames[l.look] = box
            strip.addView(box, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4f) })
        }

        val actions = findViewById<LinearLayout>(R.id.actions)
        fun action(icon: Int, label: Int, job: (Int) -> Unit) = actions.addView(TextView(this).apply {
            setText(label); textSize = 12f; gravity = Gravity.CENTER; maxLines = 1
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, icon, 0, 0)
            compoundDrawablePadding = dp(3f)
            minWidth = dp(64f)
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            val tv = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
            setBackgroundResource(tv.resourceId)
            setOnClickListener { if (!adding && current in pages.indices) { compare(false); job(current) } }
        })
        action(R.drawable.ic_photo_camera, R.string.retake) { i ->
            val from = intent.getStringExtra(EXTRA_FROM)
            if (from != null && pages.size == 1 && (stateOf(pages[i]).card || intent.getBooleanExtra(EXTRA_KEEP, false))) {
                // a card, a portrait or a board: once more in its own mode
                CameraActivity.open(this, from, intent.getIntExtra(EXTRA_OPTION, -1))
                finish()
                return@action
            }
            editIndex = i
            retakeCamera.launch(Intent(this, CameraActivity::class.java).putExtra(CameraActivity.EXTRA_RETURN, true)
                .putExtra(CameraActivity.EXTRA_MODE, CameraActivity.DOC).putExtra(CameraActivity.EXTRA_SINGLE, true))
        }
        action(R.drawable.ic_rotate_right, R.string.rotate) { rotate(it) }
        action(R.drawable.ic_crop, R.string.tool_crop) { edit(it) }
        action(R.drawable.ic_text_snippet, R.string.cam_ocr) { readText(it) }
        action(R.drawable.ic_no_ink, R.string.tool_ink) { removeInk(it) }
    }

    /** Shows the view that is chosen now: one page or the grid. */
    private fun showView() {
        fun show(id: Int, on: Boolean) { findViewById<View>(id).visibility = if (on) View.VISIBLE else View.GONE }
        show(R.id.pager, single); show(R.id.pagePanel, single && pages.isNotEmpty())
        show(R.id.grid, !single); show(R.id.gridHeader, !single)
        // without pages the grid's buttons offer to scan
        show(R.id.gridPanel, !single || (pages.isEmpty() && !adding))
        if (single) selected.clear()
        invalidateOptionsMenu()
        update()
    }

    private fun goTo(i: Int) {
        if (pages.isEmpty()) return
        compare(false)
        current = i.coerceIn(0, pages.size - 1)
        pager.scrollToPosition(current)
        pageChanged()
    }

    /** The counter, the arrows and the pictures of the looks for the page on the screen. */
    private fun pageChanged() {
        val f = pages.getOrNull(current) ?: return
        findViewById<TextView>(R.id.counter).text = getString(R.string.page_of, current + 1, pages.size)
        findViewById<View>(R.id.prev).isEnabled = current > 0
        findViewById<View>(R.id.next).isEnabled = current < pages.size - 1
        val look = stateOf(f).look
        for ((k, v) in lookFrames) {
            v.isSelected = k == look
            v.background = if (k != look) null else GradientDrawable().apply {
                cornerRadius = Dialogs.dp(this@ScanReviewActivity, 10f).toFloat()
                setStroke(Dialogs.dp(this@ScanReviewActivity, 2f), ContextCompat.getColor(this@ScanReviewActivity, R.color.brand))
                setColor((ContextCompat.getColor(this@ScanReviewActivity, R.color.brand) and 0xFFFFFF) or 0x22000000)
            }
        }
        lookThumbs(f)
    }

    private fun lookThumbs(f: File) {
        val card = stateOf(f).card
        val from = if (card) cardOf(f, 0) else if (flatOf(f).length() > 0) flatOf(f) else photoOf(f)
        val key = "${from.path} ${from.lastModified()} ${from.length()}"
        if (key == thumbsOf || adding) return
        thumbsOf = key
        thumbsJob?.cancel()
        thumbsJob = lifecycleScope.launch {
            try {
                val b = withContext(Dispatchers.IO) { FileUtil.decodeImage(this@ScanReviewActivity, Uri.fromFile(from), 420) } ?: return@launch
                for (l in LOOKS) {
                    val t = withContext(Dispatchers.Default) { if (card) ScanPage.cleanCard(b, l.look) else ScanPage.sample(b, l.look) }
                    lookPictures[l.look]?.setImageBitmap(t)
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Throwable) { android.util.Log.e("BSM", "look pictures", e) }
        }
    }

    /** The photo in place of the page, to see what the scan changed. */
    private fun compare(on: Boolean) {
        if (comparing == on) return
        comparing = on
        findViewById<MaterialButton>(R.id.compare).apply { setText(if (on) R.string.compare_original else R.string.compare); isChecked = on }
        pageAdapter.notifyItemChanged(current)
    }

    private fun pickLook(look: Int) {
        val f = pages.getOrNull(current) ?: return
        if (adding) return
        compare(false)
        if (look != ScanPage.ORIGINAL) Prefs.scanLook = look
        setLook(listOf(f), look)
        if (pages.size > 1) Snackbar.make(pager, R.string.look_applied, Snackbar.LENGTH_LONG)
            .setAnchorView(R.id.pagePanel)
            .setAction(R.string.apply_all_pages) { setLook(pages.toList(), look) }.show()
    }

    private fun rename() {
        val et = android.widget.EditText(this).apply { setText(docName); setSingleLine(); setSelectAllOnFocus(true) }
        val pad = Dialogs.dp(this, 20f)
        MaterialAlertDialogBuilder(this).setTitle(R.string.rename_scan)
            .setView(FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(et) })
            .setPositiveButton(R.string.ok) { _, _ ->
                val n = et.text.toString().replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").trim().take(80)
                if (n.isNotEmpty()) { docName = n; update() }
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun readText(i: Int) {
        val f = pages[i]
        Ocr.ensure(this) {
            val dlg = DocTools.progress(this, R.string.reading_text)
            lifecycleScope.launch {
                try {
                    val text = withContext(Dispatchers.Default) {
                        FileUtil.decodeImage(this@ScanReviewActivity, Uri.fromFile(f), 3000)?.let { Ocr.recognize(this@ScanReviewActivity, it) } ?: ""
                    }
                    dlg.dismiss()
                    if (text.isBlank()) Toast.makeText(this@ScanReviewActivity, R.string.no_text_found, Toast.LENGTH_LONG).show()
                    else DocTools.textResult(this@ScanReviewActivity, text)
                } catch (e: Throwable) {
                    dlg.dismiss()
                    Dialogs.message(this@ScanReviewActivity, R.string.error, e.message ?: e.toString())
                }
            }
        }
    }

    private fun update() {
        empty.visibility = if (pages.isEmpty() && !adding) View.VISIBLE else View.GONE
        supportActionBar?.title = docName
        selected.retainAll(pages.toSet())
        supportActionBar?.subtitle = if (pages.isEmpty()) null else getString(R.string.n_pages, pages.size)
        if (::saveBtn.isInitialized) {
            saveBtn.text = if (selected.isEmpty()) getString(R.string.save_all) else getString(R.string.save_selected, selected.size)
            selectAllBtn.text = getString(if (selected.size == pages.size && pages.isNotEmpty()) R.string.select_none else R.string.select_all)
        }
        current = current.coerceIn(0, maxOf(0, pages.size - 1))
        pageChanged()
    }

    // ---------------------------------------------------------------- scanning
    private fun scan() =
        ownCamera.launch(Intent(this, CameraActivity::class.java).putExtra(CameraActivity.EXTRA_RETURN, true))

    /**
     * Makes pages of the pictures [uris] and shows how each one is scanned.
     * [cut]: look for the sheet of paper in the picture (not for pages that are cut out already).
     * [instead]: the first of them takes the place of this page.
     */
    private fun addPages(uris: List<Uri>, look: Int = Prefs.scanLook, cut: Boolean = true, instead: Int = -1) {
        if (uris.isEmpty() || adding) return
        adding = true
        val stage = if (look == ScanPage.ORIGINAL) null else ScanAnimView(this)
        stage?.let { addContentView(it, FrameLayout.LayoutParams(-1, -1)) }
        lifecycleScope.launch {
            var at = if (instead in pages.indices) instead else pages.size
            val first = at
            try {
                uris.forEachIndexed { n, u ->
                    val f = File(dir, "p_${System.nanoTime()}.jpg")
                    val raw = photoOf(f)
                    withContext(Dispatchers.IO) {
                        try { contentResolver.openInputStream(u)?.use { inp -> raw.outputStream().use { inp.copyTo(it) } } }
                        catch (e: Exception) { android.util.Log.e("BSM", "add page", e) }
                    }
                    if (raw.length() == 0L) return@forEachIndexed
                    val full = async(Dispatchers.Default) {
                        val s = State(look, cut)
                        s.save(f)
                        // a photo that cannot be cleaned is still a page
                        try { render(f, s) } catch (e: Throwable) {
                            android.util.Log.e("BSM", "scan look", e)
                            s.look = ScanPage.ORIGINAL; s.save(f); raw.copyTo(f, overwrite = true)
                        }
                    }
                    if (stage != null) {
                        val label = if (uris.size > 1) getString(R.string.scan_working_n, n + 1, uris.size) else getString(R.string.scan_working)
                        try { play(stage, raw, look, cut, label, quick = uris.size > 2) { full.isActive } }
                        catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: Throwable) { android.util.Log.e("BSM", "scan view", e) }
                    }
                    full.await()
                    if (f.length() == 0L) return@forEachIndexed
                    if (instead in pages.indices && at == instead) { val old = pages[at]; pages[at] = f; forget(old) } else pages.add(minOf(at, pages.size), f)
                    at++
                }
            } finally {
                adding = false
                stage?.let { v -> v.animate().alpha(0f).setDuration(220).withEndAction { (v.parent as? ViewGroup)?.removeView(v) }.start() }
            }
            saved = false
            adapter.notifyDataSetChanged(); pageAdapter.notifyDataSetChanged()
            showView()
            goTo(first)
            if (!single && pages.isNotEmpty()) grid.scrollToPosition(pages.size - 1)
        }
    }

    /** The sheet with the sides of a card; [l] as in [EXTRA_CARD]. */
    private fun addCard(l: List<String>) {
        val f = File(dir, "p_${System.nanoTime()}.jpg")
        adding = true
        val dlg = DocTools.progress(this, R.string.scan_working)
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.Default) {
                    for (i in 0 until l.size / 3) {
                        File(l[3 * i]).copyTo(File(cardOf(f, i).path + ".photo"), overwrite = true)
                        File(l[3 * i + 1]).copyTo(cardOf(f, i), overwrite = true)
                        File(cardOf(f, i).path + ".q").writeText(l[3 * i + 2])
                        File(l[3 * i]).delete(); File(l[3 * i + 1]).delete()
                    }
                    File(cardOf(f, 0).path + ".size").writeText("${intent.getFloatExtra(EXTRA_CARD_PART, 0.62f)} ${intent.getFloatExtra(EXTRA_CARD_RATIO, 1.586f)}")
                    val s = State(Prefs.scanLook, false, card = true)
                    s.save(f)
                    drawCard(f, ScanPage.ORIGINAL, 0, photoOf(f))
                    render(f, s)
                }
                pages += f
            } catch (e: Throwable) {
                Dialogs.message(this@ScanReviewActivity, R.string.error, e.message ?: e.toString())
            } finally { adding = false; dlg.dismiss() }
            saved = false
            adapter.notifyDataSetChanged(); pageAdapter.notifyDataSetChanged()
            showView()
            goTo(pages.size - 1)
        }
    }

    /** The cut out side [i] of the card on the page [page], before its light is evened; its photo and corners lie next to it. */
    private fun cardOf(page: File, i: Int) = File(File(dir, "card").apply { mkdirs() }, "${page.name}.$i")
    private fun sidesOf(page: File) = (0..1).map { cardOf(page, it) }.filter { it.length() > 0 }

    private fun drawCard(f: File, look: Int, turn: Int, to: File) {
        val part = File(cardOf(f, 0).path + ".size").readText().split(" ")[0].toFloat()
        val sides = sidesOf(f).map { ScanPage.cleanCard(FileUtil.decodeImage(this, Uri.fromFile(it)) ?: throw java.io.IOException(getString(R.string.cannot_open_image)), look) }
        val page = ScanPage.cardSheet(sides, part, turn)
        FileUtil.saveBitmap(page, to, quality = 94)
        page.recycle(); sides.forEach { it.recycle() }
    }

    /** What the user sees while a page is made, on a small copy of the photo [raw]; the scanner goes on until [busy] is false. */
    private suspend fun play(stage: ScanAnimView, raw: File, look: Int, cut: Boolean, label: String, quick: Boolean, busy: () -> Boolean) {
        val small = withContext(Dispatchers.IO) { FileUtil.decodeImage(this@ScanReviewActivity, Uri.fromFile(raw), 1400) } ?: return
        val found = if (cut) withContext(Dispatchers.Default) { ScanPage.find(small, key = keyOf(raw)) } else null
        val q = found?.corners
        stage.show(small, found, label)
        val flat = withContext(Dispatchers.Default) {
            if (!cut) small else ScanPage.flat(small.copy(Bitmap.Config.ARGB_8888, true), keyOf(raw))
        }
        val clean = lifecycleScope.async(Dispatchers.Default) { ScanPage.sample(flat, look) }
        if (q != null) kotlinx.coroutines.delay(if (quick) 120L else 300L)
        stage.flatten(flat, if (quick) 260L else 420L)
        val page = clean.await()
        do { stage.sweep(page, if (quick) 600L else 1000L) } while (busy())
        if (!quick) kotlinx.coroutines.delay(150)
    }

    /** Removes the files of a page. */
    private fun forget(f: File) {
        f.delete(); photoOf(f).delete(); flatOf(f).delete()
        File(dir, "card").listFiles()?.filter { it.name.startsWith(f.name) }?.forEach { it.delete() }
        cache.remove(f.path)
    }

    // ---------------------------------------------------------------- photo -> flat page -> look
    private class Look(val look: Int, val chip: Int, val label: Int)
    private val LOOKS = listOf(
        Look(PaperScan.MAGIC, R.id.lookMagic, R.string.look_magic),
        Look(PaperScan.COLOR, R.id.lookColor, R.string.look_color), Look(PaperScan.GRAY, R.id.lookGray, R.string.look_gray),
        Look(PaperScan.BW, R.id.lookBw, R.string.look_bw), Look(ScanPage.ORIGINAL, R.id.lookOriginal, R.string.look_original),
    )

    /**
     * What a page was made from, kept next to it so that it survives a restart of the screen.
     * [own]: the flat page was changed by hand (corners, handwriting), so it also stands for the photo.
     * [card]: the page is a sheet with the sides of a card, turned [turn] quarters.
     */
    private class State(var look: Int, var cut: Boolean, var own: Boolean = false, var card: Boolean = false, var turn: Int = 0) {
        fun save(page: File) = file(page).writeText("$look $cut $own $card $turn")
        companion object {
            private fun file(page: File) = File(page.parentFile, "state").apply { mkdirs() }.let { File(it, page.name) }
            fun of(page: File): State = try {
                file(page).readText().split(" ").let { State(it[0].toInt(), it[1].toBoolean(), it[2].toBoolean(), it[3].toBoolean(), it[4].toInt()) }
            } catch (_: Exception) { State(ScanPage.ORIGINAL, false) }
        }
    }
    private fun stateOf(page: File) = State.of(page)

    /** The picture as it came from the camera or the gallery. */
    private fun photoOf(page: File) = File(File(dir, "photo").apply { mkdirs() }, page.name)
    /** Names a photo as it is now: turning it makes it another one. */
    private fun keyOf(photo: File) = "${photo.path} ${photo.lastModified()} ${photo.length()}"
    /** The page cut out of it and made straight, before its light is evened. */
    private fun flatOf(page: File) = File(File(dir, "flat").apply { mkdirs() }, page.name)

    /** Makes the page [f] again from its photo or flat page. */
    private fun render(f: File, s: State) {
        if (s.card) { drawCard(f, s.look, s.turn, f); return }
        if (s.look == ScanPage.ORIGINAL) { (if (s.own) flatOf(f) else photoOf(f)).copyTo(f, overwrite = true); return }
        val out = ScanPage.clean(flatPage(f, s) ?: throw java.io.IOException(getString(R.string.cannot_open_image)), s.look)
        FileUtil.saveBitmap(out, f, quality = 92)
        out.recycle()
    }

    private fun flatPage(f: File, s: State): Bitmap? {
        val flat = flatOf(f)
        if (flat.length() > 0) return ScanPage.load(this, Uri.fromFile(flat))
        val photo = ScanPage.load(this, Uri.fromFile(photoOf(f))) ?: return null
        val b = if (s.cut) ScanPage.flat(photo, keyOf(photoOf(f))) else photo
        FileUtil.saveBitmap(b, flat, quality = 95)
        return b
    }

    /** Runs [job] for every page of [list] in the background, then shows the new pages. */
    private fun work(list: List<File>, job: (File) -> Unit) {
        if (list.isEmpty()) return
        val dlg = DocTools.progress(this, R.string.scan_working)
        val label = dlg.findViewById<TextView>(android.R.id.message)
        lifecycleScope.launch {
            try {
                list.forEachIndexed { n, f ->
                    if (list.size > 1) label?.text = getString(R.string.scan_working_n, n + 1, list.size)
                    withContext(Dispatchers.Default) { job(f) }
                    pages.indexOf(f).takeIf { it >= 0 }?.let { touched(it) }
                }
            } catch (e: Throwable) {
                Dialogs.message(this@ScanReviewActivity, R.string.error, e.message ?: e.toString())
            } finally { dlg.dismiss() }
        }
    }

    private fun setLook(list: List<File>, look: Int) = work(list.filter { stateOf(it).look != look }) { f ->
        val s = stateOf(f); s.look = look
        render(f, s)
        s.save(f)
    }

    // ---------------------------------------------------------------- page actions
    private fun touched(i: Int) {
        saved = false
        cache.remove(pages[i].path)
        adapter.notifyItemChanged(i); pageAdapter.notifyItemChanged(i)
        if (i == current) pageChanged()
    }

    private fun rotate(i: Int) = work(listOf(pages[i])) { f ->
        val s = stateOf(f)
        if (s.card) {
            s.turn = (s.turn + 1) % 4; s.save(f)
            drawCard(f, ScanPage.ORIGINAL, s.turn, photoOf(f)); render(f, s)
            return@work
        }
        for (x in listOf(photoOf(f), flatOf(f), f)) {
            if (x.length() == 0L) continue
            val b = ScanPage.load(this, Uri.fromFile(x)) ?: continue
            val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(90f) }, true)
            FileUtil.saveBitmap(r, x, quality = 95)
            b.recycle(); r.recycle()
        }
    }

    /** Look of one page only. */
    private fun chooseLook(i: Int) {
        val f = pages[i]
        MaterialAlertDialogBuilder(this).setTitle(R.string.page_look)
            .setSingleChoiceItems(LOOKS.map { getString(it.label) }.toTypedArray(), LOOKS.indexOfFirst { it.look == stateOf(f).look }) { d, w ->
                d.dismiss()
                setLook(listOf(f), LOOKS[w].look)
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun removeInk(i: Int) = Ink.ask(this) { pencil ->
        val f = pages[i]
        val dlg = DocTools.progress(this, R.string.removing)
        lifecycleScope.launch {
            try {
                val changed = withContext(Dispatchers.Default) {
                    val s = stateOf(f)
                    // from the page under its present look: the photo itself, or the flat page
                    val b = (if (s.card || s.look == ScanPage.ORIGINAL) ScanPage.load(this@ScanReviewActivity, Uri.fromFile(f)) else flatPage(f, s))
                        ?: return@withContext false
                    val patch = Ink.patch(b, pencil) ?: return@withContext false
                    val r = b.copy(Bitmap.Config.ARGB_8888, true); b.recycle()
                    android.graphics.Canvas(r).drawBitmap(patch, 0f, 0f, null)
                    FileUtil.saveBitmap(r, flatOf(f), quality = 95)
                    patch.recycle(); r.recycle()
                    s.own = true
                    // from now on a finished picture
                    if (s.card) { s.card = false; s.look = ScanPage.ORIGINAL }
                    s.save(f)
                    render(f, s)
                    true
                }
                if (changed) touched(i) else Toast.makeText(this@ScanReviewActivity, R.string.ink_none, Toast.LENGTH_LONG).show()
            } catch (e: Throwable) {
                Dialogs.message(this@ScanReviewActivity, R.string.error, e.message ?: e.toString())
            } finally { dlg.dismiss() }
        }
    }

    private fun delete(i: Int) {
        MaterialAlertDialogBuilder(this).setMessage(getString(R.string.delete_page_q, i + 1))
            .setPositiveButton(R.string.delete) { _, _ ->
                compare(false)
                forget(pages.removeAt(i))
                adapter.notifyDataSetChanged(); pageAdapter.notifyDataSetChanged()
                showView()
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun edit(i: Int) {
        editIndex = i
        editSide = -1
        val f = pages[i]
        if (stateOf(f).card) {
            if (sidesOf(f).size < 2) { editCard(f, 0); return }
            MaterialAlertDialogBuilder(this).setTitle(R.string.card_which_side)
                .setItems(arrayOf(getString(R.string.card_front), getString(R.string.card_back))) { _, w -> editCard(f, w) }.show()
            return
        }
        editLauncher.launch(Intent(this, CropActivity::class.java).putExtra(CropActivity.EXTRA_URI, Uri.fromFile(photoOf(pages[i])))
            .putExtra(CropActivity.EXTRA_CORNERS, true))
    }

    /** The corners of one side of a card on its own photo. */
    private fun editCard(f: File, side: Int) {
        editSide = side
        val card = cardOf(f, side)
        val q = try { File(card.path + ".q").readText().split(" ").map { it.toFloat() }.toFloatArray() } catch (_: Exception) { null }
        val ratio = File(cardOf(f, 0).path + ".size").readText().split(" ")[1].toFloat()
        editLauncher.launch(Intent(this, CropActivity::class.java).putExtra(CropActivity.EXTRA_URI, Uri.fromFile(File(card.path + ".photo")))
            .putExtra(CropActivity.EXTRA_CORNERS, true).putExtra(CropActivity.EXTRA_QUAD, q).putExtra(CropActivity.EXTRA_RATIO, ratio))
    }

    /** Full-screen zoomable preview of one page. */
    private fun preview(i: Int) {
        val d = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val pv = PageView(this)
        val box = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        box.addView(pv, FrameLayout.LayoutParams(-1, -1))
        val close = MaterialButton(this, null, com.google.android.material.R.attr.materialIconButtonFilledStyle).apply {
            setIconResource(R.drawable.ic_close)
            setOnClickListener { d.dismiss() }
        }
        box.addView(close, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.END).apply {
            setMargins(24, 48, 24, 24)
        })
        val label = TextView(this).apply {
            setBackgroundResource(R.drawable.pill_bg); setTextColor(Color.WHITE)
            setPadding(30, 8, 30, 8)
        }
        box.addView(label, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = 60
        })
        var cur = i
        fun show(k: Int) {
            cur = k
            label.text = getString(R.string.page_of, k + 1, pages.size)
            lifecycleScope.launch {
                val b = withContext(Dispatchers.IO) { FileUtil.decodeImage(this@ScanReviewActivity, Uri.fromFile(pages[k]), 2400) }
                if (b != null) pv.setPage(b, null, ArrayList(), 0, null)
            }
        }
        pv.listener = object : PageView.Listener {
            override fun onSwipe(next: Boolean) {
                val k = if (next) cur + 1 else cur - 1
                if (k in pages.indices) show(k)
            }
        }
        d.setContentView(box)
        d.show()
        show(i)
    }

    // ---------------------------------------------------------------- output
    private fun targets(): List<File> = if (selected.isEmpty()) pages.toList() else pages.filter { it in selected }

    /** Save dialog: one PDF, separate PDFs, or images — for the selected pages (or all). */
    private fun chooseSave() {
        if (pages.isEmpty()) return
        val opts = arrayOf(getString(R.string.save_one_pdf), getString(R.string.save_separate_pdfs), getString(R.string.save_as_images))
        val first = if (asDocument) 0 else 2
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.save_n_pages, targets().size))
            .setSingleChoiceItems(opts, first, null)
            .setPositiveButton(R.string.save) { d, _ ->
                when ((d as androidx.appcompat.app.AlertDialog).listView.checkedItemPosition) {
                    0 -> savePdf(open = false)
                    1 -> saveSeparatePdfs()
                    else -> saveImages()
                }
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun saveSeparatePdfs() {
        val list = targets()
        val dlg = MaterialAlertDialogBuilder(this).setMessage(R.string.creating_pdf).setCancelable(false).show()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    list.forEachIndexed { i, f ->
                        val out = File(cacheDir, "${docName}_${i + 1}.pdf")
                        PdfOps.merge(this@ScanReviewActivity, listOf(PdfOps.MergeItem.Image(Uri.fromFile(f))), out, PdfOps.PageSize.FIT, 0f, Prefs.jpegQuality) {}
                        val u = FileUtil.saveToPublic(this@ScanReviewActivity, out, out.name, "application/pdf")
                        out.delete()
                        Prefs.addRecent(u.toString())
                    }
                }
                dlg.dismiss()
                saved = true
                Dialogs.message(this@ScanReviewActivity, R.string.saved, getString(R.string.separate_pdfs_saved, list.size, FileUtil.savedWhere(this@ScanReviewActivity, false)))
            } catch (e: Throwable) {
                dlg.dismiss()
                Dialogs.message(this@ScanReviewActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }

    private fun buildPdf(out: File) {
        PdfOps.merge(this, targets().map { PdfOps.MergeItem.Image(Uri.fromFile(it)) }, out, PdfOps.PageSize.FIT, 0f, Prefs.jpegQuality) {}
    }

    private fun savePdf(open: Boolean, finishAfter: Boolean = false) {
        if (pages.isEmpty()) return
        val dlg = MaterialAlertDialogBuilder(this).setMessage(R.string.creating_pdf).setCancelable(false).show()
        lifecycleScope.launch {
            try {
                val uri = withContext(Dispatchers.IO) {
                    val out = File(cacheDir, "$docName.pdf")
                    buildPdf(out)
                    FileUtil.saveToPublic(this@ScanReviewActivity, out, "$docName.pdf", "application/pdf").also { out.delete() }
                }
                dlg.dismiss()
                saved = true
                Prefs.addRecent(uri.toString())
                if (finishAfter) { Toast.makeText(this@ScanReviewActivity, R.string.saved, Toast.LENGTH_SHORT).show(); finish(); return@launch }
                if (open) { openEditor(uri); return@launch }
                MaterialAlertDialogBuilder(this@ScanReviewActivity).setTitle(R.string.saved)
                    .setMessage(getString(R.string.scan_saved_pdf, targets().size))
                    .setPositiveButton(R.string.open_in_editor) { _, _ -> openEditor(uri) }
                    .setNeutralButton(R.string.share) { _, _ -> FileUtil.shareUri(this@ScanReviewActivity, uri, "application/pdf") }
                    .setNegativeButton(R.string.close, null).show()
            } catch (e: Throwable) {
                dlg.dismiss()
                Dialogs.message(this@ScanReviewActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }

    private fun openEditor(uri: Uri) {
        startActivity(Intent(this, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_URI, uri))
    }

    private fun saveImages() {
        if (pages.isEmpty()) return
        val list = targets()
        lifecycleScope.launch {
            try {
                val n = withContext(Dispatchers.IO) {
                    list.forEachIndexed { i, f ->
                        FileUtil.saveToPublic(this@ScanReviewActivity, f, "${docName}_${i + 1}.jpg", "image/jpeg")
                    }
                    list.size
                }
                saved = true
                Dialogs.message(this@ScanReviewActivity, R.string.saved, getString(R.string.scan_saved_images, n, FileUtil.savedWhere(this@ScanReviewActivity, true)))
            } catch (e: Throwable) {
                Dialogs.message(this@ScanReviewActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }

    /** Share the selected (or all) pages as one PDF or as images. */
    private fun shareDialog() {
        if (pages.isEmpty()) return
        MaterialAlertDialogBuilder(this).setTitle(getString(R.string.share_n_pages, targets().size))
            .setItems(arrayOf(getString(R.string.save_one_pdf), getString(R.string.save_as_images))) { _, w ->
                if (w == 0) lifecycleScope.launch {
                    try {
                        val f = withContext(Dispatchers.IO) { File(cacheDir, "$docName.pdf").also { buildPdf(it) } }
                        FileUtil.shareFile(this@ScanReviewActivity, f, "application/pdf")
                    } catch (e: Throwable) {
                        Dialogs.message(this@ScanReviewActivity, R.string.error, e.message ?: e.toString())
                    }
                } else {
                    val uris = ArrayList(targets().map { FileProvider.getUriForFile(this, "$packageName.files", it) })
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = "image/jpeg"
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }, getString(R.string.share)))
                }
            }.show()
    }

    private fun printAll() {
        if (pages.isEmpty()) return
        lifecycleScope.launch {
            try {
                val f = withContext(Dispatchers.IO) { File(cacheDir, "print_scan.pdf").also { buildPdf(it) } }
                PdfOps.print(this@ScanReviewActivity, f, getString(R.string.scanned_pages))
            } catch (e: Throwable) {
                Dialogs.message(this@ScanReviewActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }

    // ---------------------------------------------------------------- menu
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 4, 0, R.string.scan_more).setIcon(R.drawable.ic_add)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(0, 1, 0, R.string.view_pages).setIcon(if (single) R.drawable.ic_grid else R.drawable.ic_view_day)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(0, 3, 0, R.string.share)
        menu.add(0, 5, 0, R.string.print)
        menu.add(0, 2, 0, R.string.open_in_editor)
        menu.add(0, 6, 0, R.string.rename_scan)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> {
                compare(false)
                single = !single
                showView()
                if (single) goTo(current) else { adapter.notifyDataSetChanged(); grid.scrollToPosition(current) }
            }
            2 -> savePdf(open = true)
            3 -> shareDialog()
            4 -> addMore()
            5 -> printAll()
            6 -> rename()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    // ---------------------------------------------------------------- grid
    private val drag = ItemTouchHelper(object : ItemTouchHelper.Callback() {
        override fun getMovementFlags(rv: RecyclerView, vh: RecyclerView.ViewHolder) = makeMovementFlags(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.START or ItemTouchHelper.END, 0
        )
        override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, t: RecyclerView.ViewHolder): Boolean {
            val a = vh.bindingAdapterPosition; val b = t.bindingAdapterPosition
            pages.add(b, pages.removeAt(a))
            adapter.notifyItemMoved(a, b)
            saved = false
            return true
        }
        override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {}
        override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
            super.clearView(rv, vh); adapter.notifyDataSetChanged(); pageAdapter.notifyDataSetChanged(); pageChanged()
        }
    })

    inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val img: ImageView = v.findViewById(R.id.img)
            val num: TextView = v.findViewById(R.id.num)
            val check: com.google.android.material.checkbox.MaterialCheckBox = v.findViewById(R.id.check)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_scan_page, parent, false)
            val h = VH(v)
            v.findViewById<View>(R.id.rotate).setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { rotate(it) } }
            v.findViewById<View>(R.id.edit).setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { edit(it) } }
            v.findViewById<View>(R.id.enhance).setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { chooseLook(it) } }
            v.findViewById<View>(R.id.ink).setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { removeInk(it) } }
            v.findViewById<View>(R.id.delete).setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { delete(it) } }
            h.img.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { preview(it) } }
            h.check.setOnClickListener {
                val p = h.bindingAdapterPosition
                if (p >= 0) {
                    val f = pages[p]
                    if (h.check.isChecked) selected.add(f) else selected.remove(f)
                    update()
                }
            }
            return h
        }

        override fun getItemCount() = pages.size

        override fun onBindViewHolder(h: VH, position: Int) {
            h.num.text = (position + 1).toString()
            val f = pages[position]
            h.check.isChecked = f in selected
            val key = f.path
            h.img.tag = key
            val c = cache.get(key)
            if (c != null) { h.img.setImageBitmap(c); return }
            h.img.setImageDrawable(null)
            val side = 800
            lifecycleScope.launch {
                val b = withContext(Dispatchers.IO) { FileUtil.decodeImage(this@ScanReviewActivity, Uri.fromFile(f), side) }
                if (b != null) {
                    cache.put(key, b)
                    if (h.img.tag == key) h.img.setImageBitmap(b)
                }
            }
        }
    }

    /** One page over the whole width, with the button that deletes it on its corner. */
    inner class PageAdapter : RecyclerView.Adapter<PageAdapter.VH>() {
        inner class VH(val box: FrameLayout, val img: ImageView, val del: View) : RecyclerView.ViewHolder(box) {
            /** Puts the button on the corner of the picture, wherever it ends up in the room there is. */
            fun place() {
                val d = img.drawable ?: return
                val w = img.width - img.paddingLeft - img.paddingRight; val h = img.height - img.paddingTop - img.paddingBottom
                if (w <= 0 || h <= 0 || d.intrinsicWidth <= 0) return
                val k = minOf(w.toFloat() / d.intrinsicWidth, h.toFloat() / d.intrinsicHeight)
                val m = Dialogs.dp(this@ScanReviewActivity, 8f)
                del.translationX = (img.width + d.intrinsicWidth * k) / 2 - del.width - m
                del.translationY = (img.height - d.intrinsicHeight * k) / 2 + m
                del.visibility = View.VISIBLE
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val pad = Dialogs.dp(parent.context, 18f)
            val img = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(pad, pad, pad, pad)
                contentDescription = getString(R.string.preview)
            }
            val del = android.widget.ImageButton(parent.context).apply {
                setImageResource(R.drawable.ic_delete)
                imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x99000000.toInt()) }
                contentDescription = getString(R.string.delete)
                visibility = View.INVISIBLE
            }
            val box = FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(-1, -1)
                addView(img, FrameLayout.LayoutParams(-1, -1))
                val side = Dialogs.dp(context, 44f)
                addView(del, FrameLayout.LayoutParams(side, side, Gravity.TOP or Gravity.LEFT))
            }
            val h = VH(box, img, del)
            img.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { preview(it) } }
            img.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> h.place() }
            del.setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { delete(it) } }
            return h
        }

        override fun getItemCount() = pages.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val f = pages[position]
            val from = if (comparing && position == current) photoOf(f) else f
            val key = "${from.path} ${from.lastModified()}"
            if (h.img.tag == key) return
            h.img.tag = key
            lifecycleScope.launch {
                // the old picture stays until the new one is there
                val b = withContext(Dispatchers.IO) { FileUtil.decodeImage(this@ScanReviewActivity, Uri.fromFile(from), 1600) }
                if (b != null && h.img.tag == key) { h.img.setImageBitmap(b); h.img.post { h.place() } }
            }
        }
    }
}
