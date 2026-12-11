package com.bsm.scanner

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.DragEvent
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : BaseActivity() {

    private var scanAsDocument = true
    private var cameraFile: File? = null

    private val openPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            catch (_: Exception) {
                try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            }
            openEditor(uri)
        }
    }

    private val printPick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) printUri(uri)
    }

    private val scanLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) {
            val res = GmsDocumentScanningResult.fromActivityResultIntent(r.data) ?: return@registerForActivityResult
            handleScan(res)
        }
    }

    private val takePicture = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = cameraFile
        if (ok && f != null && f.length() > 0) handleCameraPhoto(f)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        setupToolbar(findViewById<MaterialToolbar>(R.id.toolbar), null, back = false)
        buildActions()
        findViewById<View>(R.id.clearRecent).setOnClickListener { Prefs.clearRecent(); refreshRecent() }
        setupDragAndDrop()
        findViewById<View>(R.id.fabScan).setOnClickListener { scanDefault() }
        if (!Prefs.languageChosen) askLanguage()
        if (savedInstanceState == null) handleIncoming(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncoming(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshRecent()
    }

    private fun askLanguage() {
        val names = arrayOf("العربية", "English")
        MaterialAlertDialogBuilder(this)
            .setTitle("اختر اللغة / Choose language")
            .setCancelable(false)
            .setItems(names) { _, which ->
                Prefs.languageChosen = true
                setLanguage(if (which == 0) "ar" else "en")
            }
            .show()
    }

    // ---------------------------------------------------------------- home actions
    private fun buildActions() {
        val grid = findViewById<GridLayout>(R.id.actions)
        data class A(val icon: Int, val title: Int, val sub: Int, val tint: Int, val run: () -> Unit)
        val actions = listOf(
            A(R.drawable.ic_file_open, R.string.act_open, R.string.act_open_sub, R.color.card_tint_1) {
                openPdf.launch(arrayOf("application/pdf"))
            },
            A(R.drawable.ic_document_scanner, R.string.act_scan_doc, R.string.act_scan_doc_sub, R.color.card_tint_2) {
                startScan(true)
            },
            A(R.drawable.ic_photo_camera, R.string.act_scan_img, R.string.act_scan_img_sub, R.color.card_tint_3) {
                startScan(false)
            },
            A(R.drawable.ic_picture_as_pdf, R.string.act_merge, R.string.act_merge_sub, R.color.card_tint_4) {
                startActivity(Intent(this, MergeActivity::class.java))
            },
            A(R.drawable.ic_auto_fix_high, R.string.act_enhance, R.string.act_enhance_sub, R.color.card_tint_5) {
                startActivity(Intent(this, EnhanceActivity::class.java))
            },
            A(R.drawable.ic_print, R.string.act_print, R.string.act_print_sub, R.color.card_tint_6) {
                printPick.launch(arrayOf("application/pdf", "image/*"))
            },
        )
        val m = Dialogs.dp(this, 5f)
        for (a in actions) {
            val card = MaterialCardView(this).apply {
                radius = Dialogs.dp(context, 20f).toFloat()
                cardElevation = 0f
                strokeWidth = 0
                setCardBackgroundColor(ContextCompat.getColor(context, a.tint))
                isClickable = true
                isFocusable = true
                setOnClickListener { a.run() }
                layoutParams = GridLayout.LayoutParams(
                    GridLayout.spec(GridLayout.UNDEFINED, 1f), GridLayout.spec(GridLayout.UNDEFINED, 1f)
                ).apply { width = 0; setMargins(m, m, m, m) }
            }
            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(Dialogs.dp(context, 16f), Dialogs.dp(context, 16f), Dialogs.dp(context, 16f), Dialogs.dp(context, 16f))
            }
            inner.addView(ImageView(this).apply {
                setImageResource(a.icon)
                imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.brand))
                layoutParams = LinearLayout.LayoutParams(Dialogs.dp(context, 32f), Dialogs.dp(context, 32f))
            })
            inner.addView(TextView(this).apply {
                setText(a.title)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
                setPadding(0, Dialogs.dp(context, 10f), 0, 0)
            })
            inner.addView(TextView(this).apply {
                setText(a.sub)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                alpha = 0.8f
            })
            card.addView(inner)
            grid.addView(card)
        }
    }

    private fun refreshRecent() {
        val list = findViewById<LinearLayout>(R.id.recentList)
        list.removeAllViews()
        val items = Prefs.recent()
        findViewById<View>(R.id.emptyRecent).visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        findViewById<View>(R.id.clearRecent).visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        for (s in items.take(15)) {
            val uri = Uri.parse(s)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(Dialogs.dp(context, 8f), Dialogs.dp(context, 10f), Dialogs.dp(context, 8f), Dialogs.dp(context, 10f))
                val tv = android.util.TypedValue()
                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                setBackgroundResource(tv.resourceId)
            }
            row.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_picture_as_pdf)
                imageTintList = ColorStateList.valueOf(0xFFD32F2F.toInt())
                layoutParams = LinearLayout.LayoutParams(Dialogs.dp(context, 28f), Dialogs.dp(context, 28f))
            })
            row.addView(TextView(this).apply {
                text = FileUtil.displayName(context, uri)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                setPadding(Dialogs.dp(context, 12f), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.setOnClickListener { openEditor(uri) }
            row.setOnLongClickListener {
                MaterialAlertDialogBuilder(this).setMessage(R.string.remove_from_recent)
                    .setPositiveButton(R.string.remove) { _, _ -> Prefs.removeRecent(s); refreshRecent() }
                    .setNegativeButton(R.string.cancel, null).show()
                true
            }
            list.addView(row)
        }
    }

    private fun openEditor(uri: Uri) {
        startActivity(Intent(this, EditorActivity::class.java).apply {
            putExtra(EditorActivity.EXTRA_URI, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        })
    }

    // ---------------------------------------------------------------- incoming files / drag & drop
    private fun handleIncoming(i: Intent?) {
        if (i == null) return
        val uris = ArrayList<Uri>()
        when (i.action) {
            Intent.ACTION_SEND -> {
                val u: Uri? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_STREAM)
                u?.let { uris += it }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val l: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") i.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                l?.let { uris += it }
            }
            else -> return
        }
        routeFiles(uris)
    }

    private fun routeFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val pdfs = uris.filter { FileUtil.mime(this, it) == "application/pdf" }
        if (uris.size == 1 && pdfs.size == 1) {
            openEditor(pdfs[0]); return
        }
        // several files or images: open the merge screen with them
        startActivity(Intent(this, MergeActivity::class.java).apply {
            putParcelableArrayListExtra(MergeActivity.EXTRA_URIS, ArrayList(uris))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }

    private fun setupDragAndDrop() {
        val root = findViewById<View>(R.id.root)
        val hint = findViewById<View>(R.id.dropHint)
        root.setOnDragListener { _, e ->
            when (e.action) {
                DragEvent.ACTION_DRAG_STARTED -> {
                    val d = e.clipDescription
                    d != null && (d.hasMimeType("application/pdf") || d.hasMimeType("image/*") || d.hasMimeType("*/*"))
                }
                DragEvent.ACTION_DRAG_ENTERED -> { hint.setBackgroundResource(R.drawable.drop_bg_active); true }
                DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> { hint.setBackgroundResource(R.drawable.drop_bg); true }
                DragEvent.ACTION_DROP -> {
                    hint.setBackgroundResource(R.drawable.drop_bg)
                    requestDragAndDropPermissions(e)
                    val clip: ClipData = e.clipData ?: return@setOnDragListener false
                    val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
                    routeFiles(uris)
                    true
                }
                else -> true
            }
        }
    }

    // ---------------------------------------------------------------- scanning
    /** Scan button: uses the default chosen in settings (document, image, or ask). */
    private fun scanDefault() {
        when (Prefs.scanDefault) {
            "image" -> launchScanner(false)
            "document" -> launchScanner(true)
            else -> MaterialAlertDialogBuilder(this).setTitle(R.string.scan_as)
                .setItems(arrayOf(getString(R.string.scan_as_document), getString(R.string.scan_as_images))) { _, w ->
                    launchScanner(w == 0)
                }.show()
        }
    }

    private fun startScan(asDocument: Boolean) {
        launchScanner(asDocument)
    }

    fun launchScanner(asDocument: Boolean) {
        scanAsDocument = asDocument
        val b = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(Prefs.scanGallery)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG, GmsDocumentScannerOptions.RESULT_FORMAT_PDF)
            .setScannerMode(
                when (Prefs.scanMode) {
                    "base" -> GmsDocumentScannerOptions.SCANNER_MODE_BASE
                    "filter" -> GmsDocumentScannerOptions.SCANNER_MODE_BASE_WITH_FILTER
                    else -> GmsDocumentScannerOptions.SCANNER_MODE_FULL
                }
            )
        if (Prefs.scanPageLimit > 0) b.setPageLimit(Prefs.scanPageLimit)
        GmsDocumentScanning.getClient(b.build()).getStartScanIntent(this)
            .addOnSuccessListener { sender -> scanLauncher.launch(IntentSenderRequest.Builder(sender).build()) }
            .addOnFailureListener {
                Toast.makeText(this, R.string.scanner_unavailable, Toast.LENGTH_LONG).show()
                val f = File(cacheDir, "camera_${System.nanoTime()}.jpg")
                cameraFile = f
                takePicture.launch(FileProvider.getUriForFile(this, "$packageName.files", f))
            }
    }

    private fun handleScan(res: GmsDocumentScanningResult) {
        val stamp = FileUtil.stamp()
        lifecycleScope.launch {
            try {
                if (scanAsDocument) {
                    val pdfUri = res.pdf?.uri ?: return@launch
                    val saved = withContext(Dispatchers.IO) {
                        val tmp = FileUtil.copyToCache(this@MainActivity, pdfUri, "scan_$stamp.pdf")
                        FileUtil.saveToPublic(this@MainActivity, tmp, "Scan_$stamp.pdf", "application/pdf").also { tmp.delete() }
                    }
                    afterSaved(saved, "application/pdf", getString(R.string.scan_saved_pdf, res.pdf?.pageCount ?: 1))
                } else {
                    val pages = res.pages ?: return@launch
                    val saved = withContext(Dispatchers.IO) {
                        pages.mapIndexed { i, p ->
                            val tmp = FileUtil.copyToCache(this@MainActivity, p.imageUri, "scan_${stamp}_$i.jpg")
                            FileUtil.saveToPublic(this@MainActivity, tmp, "Scan_${stamp}_${i + 1}.jpg", "image/jpeg").also { tmp.delete() }
                        }
                    }
                    imagesSaved(saved)
                }
            } catch (e: Throwable) {
                Dialogs.message(this@MainActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }

    private fun handleCameraPhoto(f: File) {
        val stamp = FileUtil.stamp()
        lifecycleScope.launch {
            try {
                if (scanAsDocument) {
                    val saved = withContext(Dispatchers.IO) {
                        val out = File(cacheDir, "scan_$stamp.pdf")
                        PdfOps.merge(
                            this@MainActivity, listOf(PdfOps.MergeItem.Image(Uri.fromFile(f))), out,
                            PdfOps.PageSize.A4, 0f, Prefs.jpegQuality
                        ) {}
                        FileUtil.saveToPublic(this@MainActivity, out, "Scan_$stamp.pdf", "application/pdf").also { out.delete() }
                    }
                    afterSaved(saved, "application/pdf", getString(R.string.scan_saved_pdf, 1))
                } else {
                    val saved = withContext(Dispatchers.IO) {
                        FileUtil.saveToPublic(this@MainActivity, f, "Scan_$stamp.jpg", "image/jpeg")
                    }
                    imagesSaved(listOf(saved))
                }
            } catch (e: Throwable) {
                Dialogs.message(this@MainActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }

    private fun afterSaved(uri: Uri, mime: String, msg: String) {
        if (mime == "application/pdf") Prefs.addRecent(uri.toString())
        refreshRecent()
        if (mime == "application/pdf" && Prefs.scanOpenAfter) {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            openEditor(uri)
            return
        }
        MaterialAlertDialogBuilder(this).setTitle(R.string.saved).setMessage(msg)
            .setPositiveButton(R.string.open) { _, _ -> openEditor(uri) }
            .setNeutralButton(R.string.share) { _, _ -> FileUtil.shareUri(this, uri, mime) }
            .setNegativeButton(R.string.close, null).show()
    }

    private fun imagesSaved(uris: List<Uri>) {
        MaterialAlertDialogBuilder(this).setTitle(R.string.saved)
            .setMessage(getString(R.string.scan_saved_images, uris.size))
            .setPositiveButton(R.string.make_pdf) { _, _ ->
                startActivity(Intent(this, MergeActivity::class.java).putParcelableArrayListExtra(MergeActivity.EXTRA_URIS, ArrayList(uris)))
            }
            .setNeutralButton(R.string.share) { _, _ ->
                if (uris.size == 1) FileUtil.shareUri(this, uris[0], "image/jpeg")
                else startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "image/jpeg"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }, getString(R.string.share)))
            }
            .setNegativeButton(R.string.close, null).show()
    }

    // ---------------------------------------------------------------- print
    private fun printUri(uri: Uri) {
        val mime = FileUtil.mime(this, uri)
        lifecycleScope.launch {
            try {
                if (mime.startsWith("image/")) {
                    val bmp = withContext(Dispatchers.IO) { FileUtil.decodeImage(this@MainActivity, uri) }
                    if (bmp != null) {
                        val ph = androidx.print.PrintHelper(this@MainActivity).apply { scaleMode = androidx.print.PrintHelper.SCALE_MODE_FIT }
                        ph.printBitmap(FileUtil.displayName(this@MainActivity, uri), bmp)
                    }
                } else {
                    val f = withContext(Dispatchers.IO) { FileUtil.copyToCache(this@MainActivity, uri, "print.pdf") }
                    PdfOps.print(this@MainActivity, f, FileUtil.displayName(this@MainActivity, uri))
                }
            } catch (e: Throwable) {
                Dialogs.message(this@MainActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }

    // ---------------------------------------------------------------- menu
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.m_settings -> startActivity(Intent(this, SettingsActivity::class.java))
            R.id.m_about -> showAbout(this)
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }
}

fun setLanguage(tag: String) {
    AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
}

fun showAbout(act: Activity) {
    val v = try { act.packageManager.getPackageInfo(act.packageName, 0).versionName } catch (_: Exception) { "" }
    MaterialAlertDialogBuilder(act)
        .setIcon(R.mipmap.ic_launcher)
        .setTitle(R.string.app_name)
        .setMessage(act.getString(R.string.about_text, v))
        .setPositiveButton(R.string.ok, null)
        .show()
}
