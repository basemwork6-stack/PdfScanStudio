package com.bsm.scanner

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Combine images (and PDFs) into one PDF, with reorder / rotate / crop per image. */
class MergeActivity : BaseActivity() {
    companion object {
        const val EXTRA_URIS = "uris"
    }

    private val items = ArrayList<PdfOps.MergeItem>()
    private lateinit var list: RecyclerView
    private lateinit var empty: View
    private val adapter = Adapter()
    private var cropIndex = -1

    private val pickImages = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris ->
        addUris(uris)
    }
    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        addUris(uris)
    }
    private val cropLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val path = r.data?.getStringExtra(CropActivity.RESULT_PATH)
        val it = items.getOrNull(cropIndex)
        if (path != null && it is PdfOps.MergeItem.Image) {
            it.cropped = File(path)
            it.rotation = 0
            adapter.notifyItemChanged(cropIndex)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_merge)
        setupToolbar(findViewById<MaterialToolbar>(R.id.toolbar))
        list = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        touchHelper.attachToRecyclerView(list)
        findViewById<View>(R.id.addImages).setOnClickListener {
            pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        findViewById<View>(R.id.addPdf).setOnClickListener { pickFiles.launch(Office.OPEN_MIMES) }
        findViewById<View>(R.id.create).setOnClickListener { create() }

        val incoming: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableArrayListExtra(EXTRA_URIS, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(EXTRA_URIS)
        incoming?.let { addUris(it) }
        updateEmpty()
    }

    private fun addUris(uris: List<Uri>) {
        val office = ArrayList<Uri>()
        for (u in uris) {
            when (Office.kindOf(this, u)) {
                Office.Kind.PDF -> items += PdfOps.MergeItem.Pdf(u)
                Office.Kind.DOCX, Office.Kind.XLSX, Office.Kind.PPTX -> office += u
                Office.Kind.OLD_OFFICE -> Toast.makeText(this, R.string.old_office_unsupported, Toast.LENGTH_LONG).show()
                else -> items += PdfOps.MergeItem.Image(u)
            }
        }
        adapter.notifyDataSetChanged()
        updateEmpty()
        if (office.isEmpty()) return
        // Word / Excel files are turned into PDF first, then added in the order they were picked
        val dlg = DocTools.progress(this, R.string.converting_office)
        lifecycleScope.launch {
            for (u in office) {
                try {
                    val f = withContext(Dispatchers.IO) { Office.toPdf(this@MergeActivity, u) }
                    officeNames[Uri.fromFile(f).toString()] = FileUtil.displayName(this@MergeActivity, u)
                    items += PdfOps.MergeItem.Pdf(Uri.fromFile(f))
                } catch (e: Throwable) {
                    android.util.Log.e("BSM", "office convert failed", e)
                    Toast.makeText(this@MergeActivity, getString(R.string.convert_failed, FileUtil.displayName(this@MergeActivity, u)), Toast.LENGTH_LONG).show()
                }
            }
            dlg.dismiss()
            adapter.notifyDataSetChanged()
            updateEmpty()
        }
    }

    /** Original names of Word / Excel files that were converted to PDF for the list. */
    private val officeNames = HashMap<String, String>()

    private fun updateEmpty() {
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    private val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
        override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
            val a = vh.bindingAdapterPosition; val b = target.bindingAdapterPosition
            val it = items.removeAt(a); items.add(b, it)
            adapter.notifyItemMoved(a, b)
            return true
        }
        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
        override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
            super.clearView(rv, vh); adapter.notifyDataSetChanged()
        }
    })

    private fun create() {
        if (items.isEmpty()) { Toast.makeText(this, R.string.merge_empty, Toast.LENGTH_SHORT).show(); return }
        val size = when (findViewById<MaterialButtonToggleGroup>(R.id.sizeGroup).checkedButtonId) {
            R.id.sizeA4 -> PdfOps.PageSize.A4
            R.id.sizeLetter -> PdfOps.PageSize.LETTER
            else -> PdfOps.PageSize.FIT
        }
        val margin = if (findViewById<MaterialSwitch>(R.id.margins).isChecked) 24f else 0f
        val bar = com.google.android.material.progressindicator.LinearProgressIndicator(this).apply {
            max = items.size; isIndeterminate = false
            setPadding(Dialogs.dp(context, 24f), Dialogs.dp(context, 16f), Dialogs.dp(context, 24f), 0)
        }
        val dlg = MaterialAlertDialogBuilder(this).setTitle(R.string.creating_pdf).setView(bar).setCancelable(false).show()
        val snapshot = items.toList()
        val stamp = FileUtil.stamp()
        lifecycleScope.launch {
            try {
                val uri = withContext(Dispatchers.IO) {
                    val out = File(cacheDir, "merged_$stamp.pdf")
                    PdfOps.merge(this@MergeActivity, snapshot, out, size, margin, Prefs.jpegQuality) { i ->
                        runOnUiThread { bar.progress = i }
                    }
                    FileUtil.saveToPublic(this@MergeActivity, out, "BSM_$stamp.pdf", "application/pdf").also { out.delete() }
                }
                dlg.dismiss()
                Prefs.addRecent(uri.toString())
                MaterialAlertDialogBuilder(this@MergeActivity).setTitle(R.string.saved)
                    .setMessage(getString(R.string.saved_in_downloads, "BSM_$stamp.pdf", FileUtil.savedWhere(this@MergeActivity, false)))
                    .setPositiveButton(R.string.open) { _, _ ->
                        startActivity(Intent(this@MergeActivity, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_URI, uri))
                    }
                    .setNeutralButton(R.string.share) { _, _ -> FileUtil.shareUri(this@MergeActivity, uri, "application/pdf") }
                    .setNegativeButton(R.string.close, null).show()
            } catch (e: Throwable) {
                dlg.dismiss()
                Dialogs.message(this@MergeActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }

    private val thumbCache = android.util.LruCache<String, Bitmap>(40)

    inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val handle: ImageView = v.findViewById(R.id.handle)
            val thumb: ImageView = v.findViewById(R.id.thumb)
            val name: TextView = v.findViewById(R.id.name)
            val info: TextView = v.findViewById(R.id.info)
            val rotate: View = v.findViewById(R.id.rotate)
            val crop: View = v.findViewById(R.id.crop)
            val delete: View = v.findViewById(R.id.delete)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_merge, parent, false))

        override fun getItemCount() = items.size

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(h: VH, position: Int) {
            val it = items[position]
            h.name.text = officeNames[it.uri.toString()] ?: FileUtil.displayName(this@MergeActivity, it.uri)
            h.info.text = getString(R.string.item_n, position + 1) + "  •  " +
                    getString(if (it is PdfOps.MergeItem.Pdf) R.string.type_pdf else R.string.type_image)
            val isImg = it is PdfOps.MergeItem.Image
            h.rotate.visibility = if (isImg) View.VISIBLE else View.GONE
            h.crop.visibility = if (isImg) View.VISIBLE else View.GONE
            h.thumb.rotation = if (it is PdfOps.MergeItem.Image) it.rotation.toFloat() else 0f
            h.handle.setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN) touchHelper.startDrag(h)
                false
            }
            h.rotate.setOnClickListener { _ ->
                (items[h.bindingAdapterPosition] as? PdfOps.MergeItem.Image)?.let { img ->
                    img.rotation = (img.rotation + 90) % 360
                    notifyItemChanged(h.bindingAdapterPosition)
                }
            }
            h.crop.setOnClickListener { _ ->
                val p = h.bindingAdapterPosition
                val img = items[p] as? PdfOps.MergeItem.Image ?: return@setOnClickListener
                cropIndex = p
                val srcUri = img.cropped?.let { f -> Uri.fromFile(f) } ?: img.uri
                cropLauncher.launch(Intent(this@MergeActivity, CropActivity::class.java)
                    .putExtra(CropActivity.EXTRA_URI, srcUri)
                    .putExtra(CropActivity.EXTRA_ROTATION, img.rotation)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }
            h.delete.setOnClickListener { _ ->
                val p = h.bindingAdapterPosition
                if (p >= 0) { items.removeAt(p); notifyDataSetChanged(); updateEmpty() }
            }
            val key = (if (it is PdfOps.MergeItem.Image) it.cropped?.path else null) ?: it.uri.toString()
            h.thumb.tag = key
            val c = thumbCache.get(key)
            if (c != null) { h.thumb.setImageBitmap(c); return }
            h.thumb.setImageDrawable(null)
            lifecycleScope.launch {
                val b = withContext(Dispatchers.IO) {
                    try {
                        if (it is PdfOps.MergeItem.Pdf) {
                            val f = FileUtil.copyToCache(this@MergeActivity, it.uri, "thumb_${System.nanoTime()}.pdf")
                            val s = PdfSource(f)
                            val bm = s.render(0, 220)
                            s.close(); f.delete(); bm
                        } else {
                            val u = (it as PdfOps.MergeItem.Image).cropped?.let { f -> Uri.fromFile(f) } ?: it.uri
                            FileUtil.decodeImage(this@MergeActivity, u, 300)
                        }
                    } catch (_: Throwable) { null }
                }
                if (b != null) {
                    thumbCache.put(key, b)
                    if (h.thumb.tag == key) h.thumb.setImageBitmap(b)
                }
            }
        }
    }
}
