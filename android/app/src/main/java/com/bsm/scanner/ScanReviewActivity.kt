package com.bsm.scanner

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Scanned pages shown large: preview, reorder (long-press and drag), rotate, crop, clarify, delete,
 * scan more, then save everything as ONE PDF, as images, or print.
 */
class ScanReviewActivity : BaseActivity() {
    companion object {
        const val EXTRA_START_SCAN = "start_scan"
        const val EXTRA_AS_DOCUMENT = "as_document"
        const val EXTRA_IMAGES = "images"
    }

    private val pages = ArrayList<File>()
    private val selected = HashSet<File>()
    private lateinit var saveBtn: MaterialButton
    private lateinit var selectAllBtn: MaterialButton
    private lateinit var grid: RecyclerView
    private lateinit var empty: View
    private val adapter = Adapter()
    private var columns = 2
    private var asDocument = true
    private var saved = false
    private var editIndex = -1
    private val dir by lazy { File(cacheDir, "scan_session").apply { mkdirs() } }
    private val cache = object : android.util.LruCache<String, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private val scanLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) {
            val res = GmsDocumentScanningResult.fromActivityResultIntent(r.data)
            val uris = res?.pages?.map { it.imageUri } ?: emptyList()
            addPages(uris)
        } else if (pages.isEmpty()) finish()
    }

    private val ownCamera = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val paths = r.data?.getStringArrayListExtra(CameraActivity.RESULT_PATHS)
        if (r.resultCode == Activity.RESULT_OK && !paths.isNullOrEmpty()) addPages(paths.map { Uri.fromFile(File(it)) })
        else if (pages.isEmpty()) finish()
    }

    private val editLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val path = r.data?.getStringExtra(CropActivity.RESULT_PATH) ?: return@registerForActivityResult
        val i = editIndex
        if (i in pages.indices) {
            File(path).copyTo(pages[i], overwrite = true)
            File(path).delete()
            touched(i)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scan_review)
        setupToolbar(findViewById<MaterialToolbar>(R.id.toolbar))
        asDocument = intent.getBooleanExtra(EXTRA_AS_DOCUMENT, true)
        grid = findViewById(R.id.grid)
        empty = findViewById(R.id.empty)
        columns = Prefs.sp.getInt("scan_review_columns", 2)
        grid.layoutManager = GridLayoutManager(this, columns)
        grid.adapter = adapter
        drag.attachToRecyclerView(grid)

        saveBtn = findViewById(R.id.savePdf)
        selectAllBtn = findViewById(R.id.selectAll)
        saveBtn.setOnClickListener { chooseSave() }
        selectAllBtn.setOnClickListener {
            if (selected.size == pages.size) selected.clear() else { selected.clear(); selected.addAll(pages) }
            adapter.notifyDataSetChanged(); update()
        }
        findViewById<View>(R.id.print).setOnClickListener { printAll() }
        findViewById<View>(R.id.scanMore).setOnClickListener { scan() }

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
            dir.listFiles()?.forEach { it.delete() }
            if (intent.getBooleanExtra(EXTRA_START_SCAN, false)) scan()
            intent.getStringArrayListExtra(EXTRA_IMAGES)?.let { l -> addPages(l.map { Uri.fromFile(File(it)) }) }
        } else {
            dir.listFiles()?.sortedBy { it.name }?.let { pages.addAll(it) }
        }
        update()
    }

    private fun update() {
        empty.visibility = if (pages.isEmpty()) View.VISIBLE else View.GONE
        selected.retainAll(pages.toSet())
        supportActionBar?.subtitle = if (pages.isEmpty()) null else getString(R.string.n_pages, pages.size)
        if (::saveBtn.isInitialized) {
            saveBtn.text = if (selected.isEmpty()) getString(R.string.save_all) else getString(R.string.save_selected, selected.size)
            selectAllBtn.text = getString(if (selected.size == pages.size && pages.isNotEmpty()) R.string.select_none else R.string.select_all)
        }
    }

    // ---------------------------------------------------------------- scanning
    private fun scan() {
        try {
            val b = GmsDocumentScannerOptions.Builder()
                .setGalleryImportAllowed(Prefs.scanGallery)
                .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                .setScannerMode(
                    when (Prefs.scanMode) {
                        "base" -> GmsDocumentScannerOptions.SCANNER_MODE_BASE
                        "filter" -> GmsDocumentScannerOptions.SCANNER_MODE_BASE_WITH_FILTER
                        else -> GmsDocumentScannerOptions.SCANNER_MODE_FULL
                    }
                )
            if (Prefs.scanPageLimit > 0) b.setPageLimit(Prefs.scanPageLimit)
            GmsDocumentScanning.getClient(b.build()).getStartScanIntent(this)
                .addOnSuccessListener { sender ->
                    try { scanLauncher.launch(IntentSenderRequest.Builder(sender).build()) } catch (_: Throwable) { cameraScan() }
                }
                .addOnFailureListener { cameraScan() }
        } catch (_: Throwable) {
            // phones without Google Play services (e.g. new Honor/Huawei)
            cameraScan()
        }
    }

    private fun cameraScan() {
        Toast.makeText(this, R.string.scanner_unavailable, Toast.LENGTH_LONG).show()
        ownCamera.launch(Intent(this, CameraActivity::class.java).putExtra(CameraActivity.EXTRA_RETURN, true))
    }

    private fun addPages(uris: List<Uri>) {
        if (uris.isEmpty()) return
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                for (u in uris) {
                    val f = File(dir, "p_${System.nanoTime()}.jpg")
                    try {
                        contentResolver.openInputStream(u)?.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                        if (f.length() > 0) pages += f
                    } catch (_: Exception) {}
                }
            }
            saved = false
            adapter.notifyDataSetChanged()
            update()
            grid.scrollToPosition(pages.size - 1)
        }
    }

    // ---------------------------------------------------------------- page actions
    private fun touched(i: Int) {
        saved = false
        cache.remove(pages[i].path)
        adapter.notifyItemChanged(i)
    }

    private fun rotate(i: Int) {
        val f = pages[i]
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val b = BitmapFactory.decodeFile(f.path) ?: return@withContext
                val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(90f) }, true)
                FileUtil.saveBitmap(r, f, quality = 95)
                b.recycle(); r.recycle()
            }
            touched(i)
        }
    }

    private fun clarify(i: Int) {
        val f = pages[i]
        val dlg = MaterialAlertDialogBuilder(this).setMessage(R.string.enhancing).setCancelable(false).show()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.Default) {
                    val b = BitmapFactory.decodeFile(f.path) ?: return@withContext
                    val r = Enhance.process(b, Enhance.Options(scale = 1, sharpen = 1, autoContrast = true, document = true))
                    FileUtil.saveBitmap(r, f, quality = 95)
                    b.recycle(); r.recycle()
                }
                touched(i)
            } catch (e: Throwable) {
                Dialogs.message(this@ScanReviewActivity, R.string.error, e.message ?: e.toString())
            } finally { dlg.dismiss() }
        }
    }

    private fun removeInk(i: Int) = Ink.ask(this) { pencil ->
        val f = pages[i]
        val dlg = DocTools.progress(this, R.string.removing)
        lifecycleScope.launch {
            try {
                val changed = withContext(Dispatchers.Default) {
                    val b = BitmapFactory.decodeFile(f.path) ?: return@withContext false
                    val patch = Ink.patch(b, pencil) ?: return@withContext false
                    val r = b.copy(Bitmap.Config.ARGB_8888, true); b.recycle()
                    android.graphics.Canvas(r).drawBitmap(patch, 0f, 0f, null)
                    FileUtil.saveBitmap(r, f, quality = 95)
                    patch.recycle(); r.recycle()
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
                pages.removeAt(i).delete()
                adapter.notifyDataSetChanged(); update()
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun edit(i: Int) {
        editIndex = i
        editLauncher.launch(Intent(this, CropActivity::class.java).putExtra(CropActivity.EXTRA_URI, Uri.fromFile(pages[i])))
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
        val stamp = FileUtil.stamp()
        val dlg = MaterialAlertDialogBuilder(this).setMessage(R.string.creating_pdf).setCancelable(false).show()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    list.forEachIndexed { i, f ->
                        val out = File(cacheDir, "Scan_${stamp}_${i + 1}.pdf")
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
        val stamp = FileUtil.stamp()
        val dlg = MaterialAlertDialogBuilder(this).setMessage(R.string.creating_pdf).setCancelable(false).show()
        lifecycleScope.launch {
            try {
                val uri = withContext(Dispatchers.IO) {
                    val out = File(cacheDir, "Scan_$stamp.pdf")
                    buildPdf(out)
                    FileUtil.saveToPublic(this@ScanReviewActivity, out, "Scan_$stamp.pdf", "application/pdf").also { out.delete() }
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
        val stamp = FileUtil.stamp()
        val list = targets()
        lifecycleScope.launch {
            try {
                val n = withContext(Dispatchers.IO) {
                    list.forEachIndexed { i, f ->
                        FileUtil.saveToPublic(this@ScanReviewActivity, f, "Scan_${stamp}_${i + 1}.jpg", "image/jpeg")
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
                        val f = withContext(Dispatchers.IO) { File(cacheDir, "Scan_${FileUtil.stamp()}.pdf").also { buildPdf(it) } }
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
        menu.add(0, 1, 0, R.string.view_size).setIcon(R.drawable.ic_zoom_in)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(0, 3, 0, R.string.share).setIcon(R.drawable.ic_share)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(0, 2, 0, R.string.open_in_editor)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> {
                columns = if (columns == 1) 2 else 1
                Prefs.sp.edit().putInt("scan_review_columns", columns).apply()
                (grid.layoutManager as GridLayoutManager).spanCount = columns
                adapter.notifyDataSetChanged()
            }
            2 -> savePdf(open = true)
            3 -> shareDialog()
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
            super.clearView(rv, vh); adapter.notifyDataSetChanged()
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
            v.findViewById<View>(R.id.enhance).setOnClickListener { h.bindingAdapterPosition.takeIf { it >= 0 }?.let { clarify(it) } }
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
            val side = if (columns == 1) 1400 else 800
            lifecycleScope.launch {
                val b = withContext(Dispatchers.IO) { FileUtil.decodeImage(this@ScanReviewActivity, Uri.fromFile(f), side) }
                if (b != null) {
                    cache.put(key, b)
                    if (h.img.tag == key) h.img.setImageBitmap(b)
                }
            }
        }
    }
}
