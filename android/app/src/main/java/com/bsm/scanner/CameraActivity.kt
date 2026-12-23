package com.bsm.scanner

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.min

/**
 * Our own camera: document, batch, ID card, book, timestamp, text (OCR), translate and QR modes.
 * With [EXTRA_RETURN] it only takes photos and returns their paths in [RESULT_PATHS].
 */
class CameraActivity : BaseActivity() {

    companion object {
        /** Points on each side of the outline that follows the paper. */
        private const val SIDE = 16
        const val EXTRA_MODE = "mode"
        const val EXTRA_RETURN = "return"
        /** With [EXTRA_RETURN]: goes back after the first photo. */
        const val EXTRA_SINGLE = "single"
        const val RESULT_PATHS = "paths"
        const val DOC = "doc"; const val BATCH = "batch"; const val ID = "id"; const val BOOK = "book"
        const val TIME = "time"; const val OCR = "ocr"; const val TRANSLATE = "translate"; const val QR = "qr"
        const val PHOTO = "photo"; const val BOARD = "board"; const val WORD = "word"; const val EXCEL = "excel"; const val NOTES = "notes"
        const val ERASE = "erase"; const val SIGN = "sign"; const val COUNT = "count"; const val RESTORE = "restore"
        const val EXAM = "exam"; const val PPT = "ppt"; const val CONVERT = "convert"
        const val EXTRA_OPTION = "option"

        /** What the exam mode does with a photo. */
        const val EXAM_KEEP = 0; const val EXAM_INK = 1; const val EXAM_PENCIL = 2; const val EXAM_MISTAKES = 3
        /** What the convert mode makes. [WORD] and [EXCEL] open it with that choice. */
        const val TO_WORD = 0; const val TO_PDF = 1; const val TO_TABLE = 2
        const val ID_PASSPORT = 4; const val ID_CERTIFICATE = 5

        /** Personal photo sizes in millimetres (width, height). */
        val PHOTO_SIZES = listOf(35 to 45, 40 to 60, 30 to 40, 51 to 51, 25 to 35, 33 to 48)

        fun open(ctx: Context, mode: String, option: Int = -1) =
            ctx.startActivity(Intent(ctx, CameraActivity::class.java).putExtra(EXTRA_MODE, mode).putExtra(EXTRA_OPTION, option))
    }

    private data class Mode(val key: String, val label: Int, val hint: Int)

    /** Kinds of ID papers. [ratio] = width / height of the frame, 0 for a whole page without a frame. */
    private class IdKind(val label: Int, val ratio: Float, val sides: Int, val part: Float)

    private val idKinds = listOf(
        IdKind(R.string.id_general, 1.586f, 2, 0.62f),
        IdKind(R.string.id_national, 1.586f, 2, 0.62f),
        IdKind(R.string.id_licence, 1.586f, 2, 0.62f),
        IdKind(R.string.id_bank, 1.586f, 2, 0.62f),
        IdKind(R.string.id_passport, 125f / 88f, 1, 0.8f),
        IdKind(R.string.id_certificate, 0f, 1, 1f),
    )
    private var idKind = 0
    private var examOption = EXAM_INK
    private var convertOption = TO_PDF

    /** Photographed questions go to the notebook (its own mode, or "collect mistakes" of the exam mode). */
    private val toNotebook get() = mode == NOTES || (mode == EXAM && examOption == EXAM_MISTAKES)

    private val allModes = listOf(
        Mode(DOC, R.string.cam_doc, R.string.cam_hint_doc),
        Mode(BATCH, R.string.cam_batch, R.string.cam_hint_batch),
        Mode(ERASE, R.string.t_smart_erase, R.string.cam_hint_erase),
        Mode(SIGN, R.string.tool_signature, R.string.cam_hint_sign),
        Mode(EXAM, R.string.cam_exam, R.string.cam_hint_exam),
        Mode(ID, R.string.cam_id, R.string.cam_hint_id_front),
        Mode(BOOK, R.string.cam_book, R.string.cam_hint_book),
        Mode(RESTORE, R.string.t_restore, R.string.cam_hint_restore),
        Mode(PHOTO, R.string.cam_photo, R.string.cam_hint_photo),
        Mode(BOARD, R.string.cam_board, R.string.cam_hint_board),
        Mode(PPT, R.string.cam_ppt, R.string.cam_hint_ppt),
        Mode(CONVERT, R.string.cam_convert, R.string.cam_hint_convert_pdf),
        Mode(TIME, R.string.cam_time, R.string.cam_hint_time),
        Mode(OCR, R.string.cam_ocr, R.string.cam_hint_ocr),
        Mode(TRANSLATE, R.string.cam_translate, R.string.cam_hint_translate),
        Mode(NOTES, R.string.cam_notes, R.string.cam_hint_notes),
        Mode(QR, R.string.cam_qr, R.string.cam_hint_qr),
        Mode(COUNT, R.string.cam_count, R.string.cam_hint_count),
    )
    private lateinit var modes: List<Mode>
    private var mode = DOC
    private var returnMode = false
    private val single by lazy { intent.getBooleanExtra(EXTRA_SINGLE, false) }

    private lateinit var preview: PreviewView
    private lateinit var guide: GuideView
    private lateinit var hint: TextView
    private lateinit var shutter: View
    private lateinit var doneBtn: TextView
    private lateinit var flashBtn: ImageButton
    private lateinit var modeRow: LinearLayout
    private lateinit var optionRow: LinearLayout
    private lateinit var optionScroll: HorizontalScrollView
    private lateinit var modeScroll: HorizontalScrollView
    private val modeViews = HashMap<String, TextView>()

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private var flashOn = false
    private val analysisExec: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile private var qrPaused = false
    private var busy = false

    /** Photos taken in this session (document / batch / book / timestamp). */
    private val shots = ArrayList<File>()
    /** One side of a card: its photo, the card cut out of it, and its corners on the photo. */
    private class Side(val photo: File, val card: File, val quad: FloatArray?)
    private var idFront: Side? = null
    private var cornersWait: kotlinx.coroutines.CompletableDeferred<Intent?>? = null
    private val askCorners = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        cornersWait?.complete(r.data?.takeIf { r.resultCode == Activity.RESULT_OK }); cornersWait = null
    }
    private var lensBack = true
    private var photoSize = 0
    private var bookAuto = false
    private lateinit var lensBtn: ImageButton
    private lateinit var autoBtn: TextView
    private val notebook by lazy { File(filesDir, "questions/notebook.pdf").apply { parentFile?.mkdirs() } }
    private var notesAdded = 0
    private val dir by lazy { File(cacheDir, "camera").apply { mkdirs() } }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else {
            Toast.makeText(this, R.string.camera_permission_needed, Toast.LENGTH_LONG).show()
            hint.setText(R.string.camera_permission_needed)
        }
    }

    private val pickGallery = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) fromGallery(uris)
    }

    /** A file instead of a photo: pictures go through the chosen mode, documents open in their editor. */
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val kind = Office.kindOf(this, uri)
        if (kind == Office.Kind.IMAGE) { fromGallery(listOf(uri)); return@registerForActivityResult }
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        if (OfficeEditActivity.canEdit(kind)) OfficeEditActivity.open(this, uri)
        else startActivity(Intent(this, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_URI, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
    }

    private val smartScan = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val res = com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult.fromActivityResultIntent(r.data)
        val uris = res?.pages?.map { it.imageUri } ?: return@registerForActivityResult
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                for (u in uris) {
                    val f = File(dir, "shot_${System.nanoTime()}.jpg")
                    contentResolver.openInputStream(u)?.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                    if (f.length() > 0) shots += f
                }
            }
            finishShots()
        }
    }

    private val cropQuestion = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val path = r.data?.getStringExtra(CropActivity.RESULT_PATH)
        if (r.resultCode != Activity.RESULT_OK || path == null) return@registerForActivityResult
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { addToNotebook(File(path)) }
                notesAdded++
                Toast.makeText(this@CameraActivity, getString(R.string.notes_added, notebookPages()), Toast.LENGTH_SHORT).show()
            } catch (e: Throwable) {
                Dialogs.message(this@CameraActivity, R.string.error, e.message ?: e.toString())
            }
            updateDone()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        photoSize = Prefs.sp.getInt("photo_size", 0).coerceIn(0, PHOTO_SIZES.size - 1)
        bookAuto = Prefs.sp.getBoolean("book_auto", false)
        returnMode = intent.getBooleanExtra(EXTRA_RETURN, false)
        modes = if (returnMode) allModes.filter { it.key == DOC || it.key == BATCH } else allModes
        val asked = intent.getStringExtra(EXTRA_MODE)
        val target = when (asked) { WORD -> TO_WORD; EXCEL -> TO_TABLE; else -> intent.getIntExtra(EXTRA_OPTION, -1) }
        mode = (if (asked == WORD || asked == EXCEL) CONVERT else asked)?.takeIf { m -> modes.any { it.key == m } } ?: if (returnMode) BATCH else DOC
        val option = intent.getIntExtra(EXTRA_OPTION, -1)
        examOption = if (mode == EXAM && option in EXAM_KEEP..EXAM_MISTAKES) option else Prefs.sp.getInt("exam_option", EXAM_INK).coerceIn(EXAM_KEEP, EXAM_MISTAKES)
        convertOption = if (mode == CONVERT && target in TO_WORD..TO_TABLE) target else Prefs.sp.getInt("convert_option", TO_PDF).coerceIn(TO_WORD, TO_TABLE)
        idKind = if (mode == ID && option in idKinds.indices) option else 0
        buildUi()
        selectMode(mode)
        if (intent.getBooleanExtra("bsm_test_outline", false)) { /* emulator test without a camera, see below */ }
        else if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else askCamera.launch(Manifest.permission.CAMERA)
        // emulator test: a picture instead of the camera's
        intent.getStringExtra("bsm_test_image")?.takeIf { it.startsWith("/data/local/tmp/") && savedInstanceState == null }?.let { p ->
            val f = File(dir, "test_${System.nanoTime()}.jpg")
            if (intent.getBooleanExtra("bsm_test_outline", false)) { testOutline(File(p)); return@let }
            try { File(p).copyTo(f, true); onShot(f) } catch (e: Exception) { android.util.Log.e("BSM", "test image", e) }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        analysisExec.shutdown()
    }

    // ---------------------------------------------------------------- UI
    private fun dp(v: Float) = Dialogs.dp(this, v)

    private fun roundBtn(icon: Int, desc: Int, click: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x55000000) }
        contentDescription = getString(desc)
        Compat.tooltip(this, contentDescription)
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(dp(44f), dp(44f))
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        window.decorView.setBackgroundColor(Color.BLACK)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        root.addView(preview, FrameLayout.LayoutParams(-1, -1))
        guide = GuideView(this)
        // a touch on the preview: sharp there
        guide.setOnTouchListener { v, e ->
            if (e.actionMasked == android.view.MotionEvent.ACTION_UP && !busy) { v.performClick(); focus(e.x, e.y) }
            true
        }
        root.addView(guide, FrameLayout.LayoutParams(-1, -1))

        // top bar
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        }
        top.addView(roundBtn(R.drawable.ic_close, R.string.close) { finish() })
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        if (!returnMode) top.addView(roundBtn(R.drawable.ic_auto_awesome, R.string.cam_smart) { launchSmart() }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(10f)
        })
        autoBtn = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 13f; gravity = Gravity.CENTER
            setPadding(dp(14f), 0, dp(14f), 0)
            setOnClickListener { toggleBookAuto() }
        }
        top.addView(autoBtn, LinearLayout.LayoutParams(-2, dp(44f)).apply { marginEnd = dp(10f) })
        val gridBtn = roundBtn(R.drawable.ic_grid, R.string.cam_grid) { }
        fun showGrid(on: Boolean) {
            guide.grid = on
            gridBtn.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (on) ContextCompat.getColor(this@CameraActivity, R.color.brand) else 0x55000000) }
        }
        gridBtn.setOnClickListener { showGrid(!guide.grid); Prefs.sp.edit().putBoolean("camera_grid", guide.grid).apply() }
        showGrid(Prefs.sp.getBoolean("camera_grid", false))
        top.addView(gridBtn.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(10f) })
        lensBtn = roundBtn(R.drawable.ic_cameraswitch, R.string.cam_switch) { lensBack = !lensBack; bindUseCases() }
        top.addView(lensBtn.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(10f) })
        flashBtn = roundBtn(R.drawable.ic_flash_off, R.string.cam_flash) { toggleFlash() }
        top.addView(flashBtn)
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        hint = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
            background = GradientDrawable().apply { cornerRadius = dp(16f).toFloat(); setColor(0x88000000.toInt()) }
            setOnClickListener { if (mode == PHOTO) choosePhotoSize() }
        }
        root.addView(hint, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(72f) })

        // bottom panel: modes + shutter row
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xCC000000.toInt())
            setPadding(0, dp(8f), 0, dp(18f))
        }
        optionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12f), 0, dp(12f), dp(6f))
        }
        optionScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(optionRow)
        }
        bottom.addView(optionScroll, LinearLayout.LayoutParams(-1, -2))
        modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(80f), 0, dp(80f), 0)
        }
        for (m in modes) {
            val tv = TextView(this).apply {
                setText(m.label)
                textSize = 14f
                setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
                setOnClickListener { selectMode(m.key) }
            }
            modeViews[m.key] = tv
            modeRow.addView(tv)
        }
        modeScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(modeRow)
        }
        bottom.addView(modeScroll, LinearLayout.LayoutParams(-1, -2))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), dp(12f), dp(8f), 0)
        }
        // two buttons on each side, the shutter always in the middle
        fun side(vararg v: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            for (b in v) addView(b, LinearLayout.LayoutParams(dp(48f), dp(48f)).apply { setMargins(dp(3f), 0, dp(3f), 0) })
            row.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val gallery = roundBtn(R.drawable.ic_photo_library, R.string.cam_gallery) { openGallery() }
        if (returnMode) side(gallery) else side(gallery, roundBtn(R.drawable.ic_upload_file, R.string.import_files) { try { pickFile.launch(Office.OPEN_MIMES) } catch (_: Exception) {} })
        shutter = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(dp(5f), ContextCompat.getColor(context, R.color.brand))
            }
            contentDescription = getString(R.string.cam_shutter)
            setOnClickListener { shoot() }
        }
        row.addView(shutter, LinearLayout.LayoutParams(dp(74f), dp(74f)))
        doneBtn = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            maxLines = 1
            background = GradientDrawable().apply { cornerRadius = dp(26f).toFloat(); setColor(ContextCompat.getColor(context, R.color.brand)) }
            setOnClickListener { finishShots() }
        }
        if (returnMode) side(doneBtn) else side(doneBtn, roundBtn(R.drawable.ic_apps, R.string.cam_all) { allFeatures() })
        bottom.addView(row)
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, ins ->
            val b = ins.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            top.setPadding(dp(12f), dp(10f) + b.top, dp(12f), dp(10f))
            (hint.layoutParams as FrameLayout.LayoutParams).topMargin = dp(72f) + b.top
            bottom.setPadding(0, dp(8f), 0, dp(18f) + b.bottom)
            ins
        }
        setContentView(root)
        updateDone()
    }

    /** Every mode at a glance, to jump to one. */
    private fun allFeatures() {
        if (busy) return
        val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val grid = android.widget.GridLayout(this).apply { columnCount = 4; setPadding(dp(8f), dp(4f), dp(8f), dp(20f)) }
        for (m in modes) grid.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(2f), dp(10f), dp(2f), dp(6f))
            contentDescription = getString(m.label)
            val c = ContextCompat.getColor(context, if (m.key == mode) R.color.accent else R.color.brand)
            addView(FrameLayout(context).apply {
                background = GradientDrawable().apply { cornerRadius = dp(16f).toFloat(); setColor((c and 0xFFFFFF) or ((if (m.key == mode) 0x55 else 0x22) shl 24)) }
                addView(android.widget.ImageView(context).apply { setImageResource(m.icon()); imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.accent)) },
                    FrameLayout.LayoutParams(dp(26f), dp(26f), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dp(50f), dp(50f)))
            addView(TextView(context).apply { setText(m.label); textSize = 12f; gravity = Gravity.CENTER; maxLines = 2; setPadding(0, dp(5f), 0, 0) }, LinearLayout.LayoutParams(-1, -2))
            setOnClickListener { sheet.dismiss(); selectMode(m.key) }
        }, android.widget.GridLayout.LayoutParams(android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED), android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f)).apply { width = 0 })
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply { setText(R.string.cam_all); textSize = 18f; setPadding(dp(18f), dp(18f), dp(18f), dp(4f)) })
            addView(grid)
        }
        sheet.setContentView(androidx.core.widget.NestedScrollView(this).apply { addView(col) })
        sheet.behavior.skipCollapsed = true
        sheet.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        sheet.show()
    }

    private fun Mode.icon() = when (key) {
        DOC -> R.drawable.ic_document_scanner; BATCH -> R.drawable.ic_burst_mode; ERASE -> R.drawable.ic_auto_fix_high; SIGN -> R.drawable.ic_draw
        EXAM -> R.drawable.ic_exam; ID -> R.drawable.ic_badge; BOOK -> R.drawable.ic_menu_book; RESTORE -> R.drawable.ic_history
        PHOTO -> R.drawable.ic_person; BOARD -> R.drawable.ic_slideshow; PPT -> R.drawable.ic_ppt; CONVERT -> R.drawable.ic_word
        TIME -> R.drawable.ic_schedule; OCR -> R.drawable.ic_text_snippet; TRANSLATE -> R.drawable.ic_translate; NOTES -> R.drawable.ic_collections
        QR -> R.drawable.ic_qr_code_scanner; else -> R.drawable.ic_grid
    }

    private fun selectMode(key: String) {
        if (busy) return
        mode = key
        idFront = null
        for ((k, tv) in modeViews) {
            val on = k == key
            tv.setTextColor(if (on) Color.WHITE else 0xAAFFFFFF.toInt())
            tv.background = if (on) GradientDrawable().apply {
                cornerRadius = dp(16f).toFloat(); setColor(ContextCompat.getColor(this@CameraActivity, R.color.brand))
            } else null
        }
        modeViews[key]?.let { v -> modeScroll.post { modeScroll.smoothScrollTo(v.left + v.width / 2 - modeScroll.width / 2, 0) } }
        hint.setText(allModes.first { it.key == key }.hint)
        if (key == PHOTO) showPhotoHint()
        guide.kind = when (key) { ID, SIGN -> GuideView.Kind.CARD; QR -> GuideView.Kind.SQUARE; BOOK -> GuideView.Kind.BOOK; PHOTO -> GuideView.Kind.PHOTO; else -> GuideView.Kind.NONE }
        if (key == SIGN) guide.cardRatio = 2f
        PHOTO_SIZES[photoSize].let { (w, h) -> guide.ratio = w.toFloat() / h }
        buildOptions()
        autoBtn.visibility = if (key == BOOK) View.VISIBLE else View.GONE
        updateAutoBtn()
        val turned = key != PHOTO && !lensBack
        if (turned) lensBack = true
        lensBtn.visibility = if (key == PHOTO) View.VISIBLE else View.GONE
        shutter.visibility = if (key == QR) View.INVISIBLE else View.VISIBLE
        updateDone()
        if (provider != null && (turned || watcher() != watching)) bindUseCases()
    }

    // ---------------------------------------------------------------- choices of a mode
    private fun chip(label: String, on: Boolean, click: () -> Unit) = TextView(this).apply {
        text = label; textSize = 13f; gravity = Gravity.CENTER
        setTextColor(if (on) Color.BLACK else Color.WHITE)
        setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
        background = GradientDrawable().apply { cornerRadius = dp(18f).toFloat(); setColor(if (on) Color.WHITE else 0x44FFFFFF) }
        setOnClickListener { if (!busy) click() }
        optionRow.addView(this, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8f) })
    }

    private fun buildOptions() {
        optionRow.removeAllViews()
        when (mode) {
            EXAM -> {
                listOf(R.string.exam_keep, R.string.exam_ink, R.string.exam_pencil, R.string.exam_mistakes).forEachIndexed { i, label ->
                    chip(getString(label), i == examOption) {
                        examOption = i
                        Prefs.sp.edit().putInt("exam_option", i).apply()
                        buildOptions(); updateDone()
                    }
                }
                hint.setText(when (examOption) {
                    EXAM_INK -> R.string.cam_hint_exam_ink
                    EXAM_PENCIL -> R.string.cam_hint_exam_pencil
                    EXAM_MISTAKES -> R.string.cam_hint_notes
                    else -> R.string.cam_hint_exam
                })
            }
            CONVERT -> {
                listOf(R.string.convert_word, R.string.convert_pdf, R.string.convert_table).forEachIndexed { i, label ->
                    chip(getString(label), i == convertOption) {
                        convertOption = i
                        Prefs.sp.edit().putInt("convert_option", i).apply()
                        buildOptions()
                    }
                }
                hint.setText(when (convertOption) {
                    TO_WORD -> R.string.cam_hint_word
                    TO_TABLE -> R.string.cam_hint_excel
                    else -> R.string.cam_hint_convert_pdf
                })
            }
            ID -> {
                idKinds.forEachIndexed { i, k -> chip(getString(k.label), i == idKind) { idKind = i; idFront = null; buildOptions(); updateDone() } }
                val k = idKinds[idKind]
                guide.kind = if (k.ratio > 0) GuideView.Kind.CARD else GuideView.Kind.NONE
                if (k.ratio > 0) guide.cardRatio = k.ratio
                guide.sheet = k.sides
                hint.setText(when {
                    k.ratio == 0f -> R.string.cam_hint_certificate
                    k.sides == 1 -> R.string.cam_hint_passport
                    else -> R.string.cam_hint_id_front
                })
            }
            TRANSLATE -> {
                chip(Translate.fromLabel(this), false) { Translate.chooseFrom(this) { buildOptions() } }
                chip(Translate.toLabel(this), false) { Translate.chooseTo(this) { buildOptions() } }
            }
        }
        if (mode != ID) guide.sheet = 0
        optionScroll.visibility = if (optionRow.childCount > 0) View.VISIBLE else View.GONE
    }

    private fun showPhotoHint() {
        val (w, h) = PHOTO_SIZES[photoSize]
        hint.text = getString(R.string.cam_hint_photo, "$w×$h")
    }

    private fun choosePhotoSize() {
        val names = PHOTO_SIZES.map { (w, h) -> getString(R.string.photo_size_item, "$w×$h") + when ("$w×$h") {
            "35×45" -> " · " + getString(R.string.photo_size_passport)
            "51×51" -> " · " + getString(R.string.photo_size_us)
            "40×60" -> " · " + getString(R.string.photo_size_4x6)
            "33×48" -> " · " + getString(R.string.photo_size_cn)
            else -> ""
        } }.toTypedArray()
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this).setTitle(R.string.photo_size_title)
            .setSingleChoiceItems(names, photoSize) { d, i ->
                photoSize = i; Prefs.sp.edit().putInt("photo_size", i).apply()
                PHOTO_SIZES[i].let { (w, h) -> guide.ratio = w.toFloat() / h }
                showPhotoHint(); d.dismiss()
            }.show()
    }

    private fun toggleBookAuto() {
        bookAuto = !bookAuto
        Prefs.sp.edit().putBoolean("book_auto", bookAuto).apply()
        updateAutoBtn()
        if (bookAuto) Toast.makeText(this, R.string.book_auto_on, Toast.LENGTH_LONG).show()
        bindUseCases()
    }

    private fun updateAutoBtn() {
        autoBtn.text = getString(if (bookAuto) R.string.book_auto_state_on else R.string.book_auto_state_off)
        autoBtn.background = GradientDrawable().apply {
            cornerRadius = dp(22f).toFloat()
            setColor(if (bookAuto) ContextCompat.getColor(this@CameraActivity, R.color.brand) else 0x55000000)
        }
    }

    private fun updateDone() {
        val n = shots.size
        val show = n > 0 || (mode == ID && idFront != null) || (toNotebook && notebook.exists())
        doneBtn.visibility = if (show && mode != QR) View.VISIBLE else View.INVISIBLE
        doneBtn.text = when {
            mode == ID && idFront != null && n == 0 -> getString(R.string.cam_skip)
            toNotebook -> "✓ " + notebookPages()
            else -> "✓ $n"
        }
    }

    private fun toggleFlash() {
        flashOn = !flashOn
        flashBtn.setImageResource(if (flashOn) R.drawable.ic_flash_on else R.drawable.ic_flash_off)
        capture?.flashMode = if (flashOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
        if (mode == QR) camera?.cameraControl?.enableTorch(flashOn)
    }

    // ---------------------------------------------------------------- camera
    private fun startCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            try {
                provider = f.get()
                bindUseCases()
            } catch (e: Throwable) {
                Dialogs.message(this, R.string.error, e.message ?: e.toString())
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** What the frames of the preview are looked at for. */
    private enum class Watch { NOTHING, CODE, PAGE_TURN, SHEET }
    private var watching = Watch.NOTHING
    private fun watcher() = when (mode) {
        QR -> Watch.CODE
        BOOK -> if (bookAuto) Watch.PAGE_TURN else Watch.NOTHING
        PHOTO, ERASE, SIGN, COUNT, RESTORE -> Watch.NOTHING   // things and photographs, no sheet to follow
        else -> Watch.SHEET
    }

    private fun bindUseCases() {
        val p = provider ?: return
        watching = watcher()
        sheet.reset(); guide.sheetLine = null
        val sel = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build()
        val pv = Preview.Builder().setResolutionSelector(sel).build().also { it.setSurfaceProvider(preview.surfaceProvider) }
        val cap = ImageCapture.Builder()
            .setResolutionSelector(sel)
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setFlashMode(if (flashOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF)
            .build()
        capture = cap
        try {
            p.unbindAll()
            val lens = if (lensBack || mode != PHOTO) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
            camera = if (mode == QR) {
                val an = ImageAnalysis.Builder().setResolutionSelector(sel)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                an.setAnalyzer(analysisExec) { img -> analyze(img) }
                p.bindToLifecycle(this, lens, pv, an)
            } else if (watching != Watch.NOTHING) {
                // page turns or the edges of the paper, seen next to the photo use case (small frames are enough)
                val an = ImageAnalysis.Builder()
                    .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(androidx.camera.core.resolutionselector.ResolutionStrategy(android.util.Size(640, 480),
                            androidx.camera.core.resolutionselector.ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build())
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                motion.reset()
                val turns = watching == Watch.PAGE_TURN
                an.setAnalyzer(analysisExec) { img -> if (turns) watchPages(img) else watchSheet(img) }
                try { p.bindToLifecycle(this, lens, pv, cap, an) } catch (e: Throwable) {
                    // a camera without a third stream still takes photos
                    p.unbindAll()
                    if (turns) runOnUiThread { Toast.makeText(this, R.string.book_auto_unavailable, Toast.LENGTH_LONG).show() }
                    p.bindToLifecycle(this, lens, pv, cap)
                }
            } else p.bindToLifecycle(this, lens, pv, cap)
            if (mode == QR && flashOn) camera?.cameraControl?.enableTorch(true)
        } catch (e: Throwable) {
            Dialogs.message(this, R.string.error, getString(R.string.camera_unavailable) + "\n" + (e.message ?: ""))
        }
    }

    private fun shoot() {
        val cap = capture ?: return
        if (busy) return
        busy = true
        shutter.alpha = 0.4f
        val f = File(dir, "shot_${System.nanoTime()}.jpg")
        // a card is held close to the lens: sharp on its middle first
        val g = if (mode == ID) guide.guideRect() else null
        if (g == null) { take(cap, f); return }
        var gone = false
        val go = { if (!gone) { gone = true; take(cap, f) } }
        focus(g.centerX(), g.centerY(), show = false)?.addListener({ go() }, ContextCompat.getMainExecutor(this))
        guide.postDelayed({ go() }, 1500)
    }

    /** Sharpness and light for the point [x], [y] of the preview. */
    private fun focus(x: Float, y: Float, show: Boolean = true): com.google.common.util.concurrent.ListenableFuture<androidx.camera.core.FocusMeteringResult>? = try {
        if (show) guide.focusAt(x, y)
        camera?.cameraControl?.startFocusAndMetering(androidx.camera.core.FocusMeteringAction.Builder(preview.meteringPointFactory.createPoint(x, y))
            .setAutoCancelDuration(5, java.util.concurrent.TimeUnit.SECONDS).build())
    } catch (_: Throwable) { null }

    private fun take(cap: ImageCapture, f: File) {
        cap.takePicture(ImageCapture.OutputFileOptions.Builder(f).build(), ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(r: ImageCapture.OutputFileResults) { onShot(f) }
                override fun onError(e: ImageCaptureException) {
                    busy = false; shutter.alpha = 1f
                    Dialogs.message(this@CameraActivity, R.string.error, e.message ?: e.toString())
                }
            })
    }

    /** Reads a photo upright (EXIF), limited to [maxSide]. */
    private fun decode(f: File, maxSide: Int = 3200): Bitmap? = FileUtil.decodeImage(this, Uri.fromFile(f), maxSide)

    private fun onShot(f: File) {
        lifecycleScope.launch {
            try {
                handlePhoto(f)
            } catch (e: Throwable) {
                Dialogs.message(this@CameraActivity, R.string.error, e.message ?: e.toString())
            } finally {
                busy = false; shutter.alpha = 1f
                updateDone()
            }
        }
    }

    /** [framed]: photographed here, inside the frame on the screen (not a picture of the gallery). */
    private suspend fun handlePhoto(f: File, framed: Boolean = true) {
        when (mode) {
            // the review screen (or the editor) turns these photos into scanned pages
            DOC -> { shots += f; if (!returnMode || single) finishShots() else updateDone() }
            BATCH -> { shots += f; Toast.makeText(this, getString(R.string.cam_taken, shots.size), Toast.LENGTH_SHORT).show() }
            TIME -> {
                withContext(Dispatchers.IO) {
                    var b = decode(f) ?: return@withContext
                    val text = SimpleDateFormat("yyyy-MM-dd  HH:mm", Locale.US).format(Date(f.lastModified()))
                    // a sheet of paper is scanned first; other things stay a photo with its date
                    try { ScanPage.find(b).takeIf { it.corners != null }?.let { ScanPage.page(b, it) }?.let { b = ScanPage.clean(it, Prefs.scanLook) } }
                    catch (e: Throwable) { android.util.Log.e("BSM", "time scan", e) }
                    FileUtil.saveBitmap(PdfTools.timestamp(b, text), f, quality = 92)
                }
                shots += f
                Toast.makeText(this, getString(R.string.cam_taken, shots.size), Toast.LENGTH_SHORT).show()
            }
            BOOK -> {
                withContext(Dispatchers.IO) {
                    val b = decode(f) ?: return@withContext
                    val rtl = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
                    for (half in PdfTools.splitBook(b, rtl)) {
                        val o = File(dir, "book_${System.nanoTime()}.jpg")
                        FileUtil.saveBitmap(half, o, quality = 92)
                        shots += o
                    }
                    f.delete()
                }
                Toast.makeText(this, getString(R.string.cam_taken, shots.size), Toast.LENGTH_SHORT).show()
            }
            EXAM -> {
                if (toNotebook) { cropQuestion(f); return }
                val dlg = DocTools.progress(this, R.string.enhancing)
                try {
                    withContext(Dispatchers.Default) {
                        // even light and white paper come from the review screen
                        straightenFile(f)
                        if (examOption == EXAM_KEEP) return@withContext
                        val b = decode(f) ?: return@withContext
                        FileUtil.saveBitmap(Ink.remove(b, examOption == EXAM_PENCIL), f, quality = 95)
                    }
                } finally { dlg.dismiss() }
                shots += f
                taken()
            }
            PPT -> { withContext(Dispatchers.IO) { straightenFile(f) }; shots += f; taken() }
            CONVERT -> { shots += f; taken() }
            ID -> {
                if (idKinds[idKind].ratio == 0f) {
                    shots += f
                    finishShots()
                    return
                }
                val card = scanCard(f) ?: return
                if (idKinds[idKind].sides == 1) { saveIdCard(card, null); return }
                val front = idFront
                if (front == null) {
                    idFront = card
                    hint.setText(R.string.cam_hint_id_back)
                    updateDone()
                } else {
                    saveIdCard(front, card)
                }
            }
            OCR, TRANSLATE -> {
                val b = withContext(Dispatchers.IO) { if (mode == TRANSLATE) straightenFile(f); decode(f, 3000) } ?: return
                f.delete()
                if (mode == TRANSLATE) Translate.picture(this, b) else runOcr(b)
            }
            BOARD -> {
                withContext(Dispatchers.IO) {
                    val b0 = decode(f) ?: return@withContext
                    val b = try { straighten(b0) } catch (_: Throwable) { null } ?: b0
                    FileUtil.saveBitmap(cleanBoard(b), f, quality = 92)
                }
                shots += f
                Toast.makeText(this, getString(R.string.cam_taken, shots.size), Toast.LENGTH_SHORT).show()
            }
            PHOTO -> {
                val (wMm, hMm) = PHOTO_SIZES[photoSize]
                val made = withContext(Dispatchers.IO) {
                    val b = decode(f) ?: return@withContext null
                    f.delete()
                    PersonalPhoto.make(cropToGuide(b), wMm, hMm, dir)
                } ?: return
                shots += made
                finishShots()
            }
            NOTES -> cropQuestion(f)
            ERASE -> PictureActivity.open(this, PictureActivity.ERASE, Uri.fromFile(f))
            RESTORE -> PictureActivity.open(this, PictureActivity.RESTORE, Uri.fromFile(f))
            COUNT -> PictureActivity.open(this, PictureActivity.COUNT, Uri.fromFile(f))
            SIGN -> {
                if (framed) withContext(Dispatchers.IO) { decode(f)?.let { FileUtil.saveBitmap(cropToGuide(it), f, quality = 95) } }
                PictureActivity.open(this, PictureActivity.SIGN, Uri.fromFile(f))
            }
        }
    }

    private fun cropQuestion(f: File) =
        cropQuestion.launch(Intent(this, CropActivity::class.java).putExtra(CropActivity.EXTRA_URI, Uri.fromFile(f)))

    private fun taken() = Toast.makeText(this, getString(R.string.cam_taken, shots.size), Toast.LENGTH_SHORT).show()

    /** Finds the sheet of paper in the photo and turns it into a straight, flat page (or returns null). */
    private fun straighten(b: Bitmap): Bitmap? = ScanPage.corners(b)?.let { ScanPage.cut(b, it, paper = false) }

    /** Document photo: straightened page when the paper's edges are clear. */
    private fun straightenFile(f: File) {
        val b = decode(f) ?: return
        val st = try { straighten(b) } catch (_: Throwable) { null } ?: return
        FileUtil.saveBitmap(st, f, quality = 92)
        st.recycle()
    }

    /** Whiteboard / slide photo: even white background, stronger strokes. */
    private fun cleanBoard(b: Bitmap): Bitmap =
        Enhance.process(b, Enhance.Options(scale = 1, sharpen = 1, autoContrast = true, document = true, maxSide = 3200))

    // ---------------------------------------------------------------- question notebook
    private fun notebookPages(): Int = if (!notebook.exists()) 0 else try {
        com.tom_roush.pdfbox.pdmodel.PDDocument.load(notebook).use { it.numberOfPages }
    } catch (_: Throwable) { 0 }

    /** Adds a cropped question to the notebook: the question on top, room to write the answer below. */
    private fun addToNotebook(img: File) {
        val q = decode(img, 2000) ?: return
        val page = Bitmap.createBitmap(1240, 1754, Bitmap.Config.ARGB_8888)
        val c = Canvas(page)
        c.drawColor(Color.WHITE)
        val m = 90f
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF777777.toInt(); textSize = 26f }
        val date = SimpleDateFormat("yyyy-MM-dd  HH:mm", Locale.US).format(Date())
        c.drawText(date, m, m - 20f, p)
        val maxW = 1240 - 2 * m; val maxH = 1754 * 0.55f
        val k = min(maxW / q.width, maxH / q.height).coerceAtMost(2.5f)
        val w = q.width * k; val h = q.height * k
        c.drawBitmap(q, null, RectF(m, m, m + w, m + h), Paint(Paint.FILTER_BITMAP_FLAG))
        p.color = ContextCompat.getColor(this, R.color.brand); p.strokeWidth = 3f
        c.drawLine(m, m + h + 30f, 1240 - m, m + h + 30f, p)
        p.color = 0xFFDDDDDD.toInt(); p.strokeWidth = 2f
        var y = m + h + 100f
        while (y < 1754 - m) { c.drawLine(m, y, 1240 - m, y, p); y += 64f }
        val doc = if (notebook.exists()) com.tom_roush.pdfbox.pdmodel.PDDocument.load(notebook) else com.tom_roush.pdfbox.pdmodel.PDDocument()
        val tmp = File(notebook.path + ".tmp")
        doc.use {
            PdfOps.addImagePage(it, page, PdfOps.PageSize.A4, 0f, 88)
            it.save(tmp)
        }
        tmp.renameTo(notebook)
        page.recycle(); img.delete()
    }

    // ---------------------------------------------------------------- photo to Word / Excel
    private fun convertShots(kind: String) {
        if (!storageReady()) return   // the photos stay until the permission is given
        val list = ArrayList(shots); shots.clear(); updateDone()
        val dlg = DocTools.progress(this, R.string.creating_pdf)
        lifecycleScope.launch {
            try {
                val pdf = withContext(Dispatchers.IO) {
                    val out = File(dir, "Scan_${FileUtil.stamp()}.pdf")
                    com.tom_roush.pdfbox.pdmodel.PDDocument().use { doc ->
                        for (f in list) {
                            val clean = when (kind) {
                                "pdf" -> ScanPage.scan(this@CameraActivity, Uri.fromFile(f), PaperScan.MAGIC)
                                "pptx" -> decode(f, 2600)   // slides keep their colours
                                else -> { straightenFile(f); decode(f, 2600)?.let { cleanBoard(it) } }
                            } ?: continue
                            PdfOps.addImagePage(doc, clean, PdfOps.PageSize.FIT, 0f, 88)
                            clean.recycle(); f.delete()
                        }
                        doc.save(out)
                    }
                    out
                }
                if (kind == "pdf") {
                    val uri = withContext(Dispatchers.IO) { FileUtil.saveToPublic(this@CameraActivity, pdf, pdf.name, "application/pdf").also { pdf.delete() } }
                    dlg.dismiss()
                    Prefs.addRecent(uri.toString())
                    DocTools.savedDialog(this@CameraActivity, uri, FileUtil.displayName(this@CameraActivity, uri).ifBlank { pdf.name }, "application/pdf")
                    return@launch
                }
                dlg.dismiss()
                // photos convert best as an editable document (a photo background would look blurred)
                DocTools.convertPdf(this@CameraActivity, pdf, pdf.name, kind, exact = kind == "pptx")
            } catch (e: Throwable) {
                dlg.dismiss()
                Dialogs.message(this@CameraActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }

    // ---------------------------------------------------------------- the paper's edges on the preview
    /** The outline of the paper from frame to frame: moves smoothly and does not blink. */
    private class Sheet {
        private var shown: FloatArray? = null
        private var other: FloatArray? = null
        private var missed = 0
        fun reset() { shown = null; other = null; missed = 0 }

        /** [q]: points of the outline seen in the newest frame (0..1), always as many, or null. Returns those to draw. */
        fun next(q: FloatArray?): FloatArray? {
            val old = shown?.takeIf { q == null || it.size == q.size }
            if (q == null) {
                if (++missed > 3) reset()
                return shown
            }
            missed = 0
            fun far(a: FloatArray) = q.indices.maxOf { kotlin.math.abs(q[it] - a[it]) }
            if (old == null) shown = q
            else if (far(old) < 0.12f) { shown = FloatArray(q.size) { old[it] + (q[it] - old[it]) * 0.6f }; other = null }
            else {
                // a jump counts only when the next frame agrees
                val o = other?.takeIf { it.size == q.size }
                if (o != null && far(o) < 0.12f) { shown = q; other = null } else other = q
            }
            return shown
        }
    }
    private val sheet = Sheet()

    private fun watchSheet(img: ImageProxy) {
        try {
            if (busy) return
            val plane = img.planes[0]
            val buf = plane.buffer; val stride = plane.rowStride
            val step = kotlin.math.max(1, kotlin.math.max(img.width, img.height) / 320)
            val w = img.width / step; val h = img.height / step
            val turn = img.imageInfo.rotationDegrees
            val rw = if (turn % 180 == 0) w else h; val rh = if (turn % 180 == 0) h else w
            val lum = IntArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                // middle of a block of 2 x 2: less grain than a single pixel
                val o = y * step * stride + x * step
                val v = if (step == 1) buf.get(o).toInt() and 255 else
                    ((buf.get(o).toInt() and 255) + (buf.get(o + 1).toInt() and 255) + (buf.get(o + stride).toInt() and 255) + (buf.get(o + stride + 1).toInt() and 255)) / 4
                lum[when (turn) {
                    90 -> x * rw + (rw - 1 - y)
                    180 -> (rh - 1 - y) * rw + (rw - 1 - x)
                    270 -> (rh - 1 - x) * rw + y
                    else -> y * rw + x
                }] = v
            }
            if (mode == ID && idKinds[idKind].ratio > 0) showCard(lum, rw, rh) else showSheet(lum, rw, rh)
        } catch (_: Throwable) {
        } finally { img.close() }
    }

    private fun showCard(lum: IntArray, w: Int, h: Int) {
        for (i in lum.indices) lum[i] = lum[i] * 0x10101
        val q = CardScan.find(lum, w, h, idKinds[idKind].ratio)?.takeIf { it.sure }?.quad
        if (q != null) for (i in 0 until 4) { q[2 * i] /= w; q[2 * i + 1] /= h }
        runOnUiThread { if (watching == Watch.SHEET && !busy) guide.sheetLine = sheet.next(q?.takeIf { guide.accepts(it) }) }
    }

    private fun showSheet(lum: IntArray, w: Int, h: Int) {
        // along the bent edges when they are seen; otherwise four straight sides
        val px = IntArray(w * h) { lum[it] * 0x10101 }
        val sides = Unwarp.outline(px, w, h, quick = true)?.frame ?: DocDetect.quad(lum, w, h)?.let(ScanPage::straight)
        val q = sides?.let { evenly(it, w, h) }
        runOnUiThread { if (watching == Watch.SHEET && !busy) guide.sheetLine = sheet.next(q?.takeIf { guide.accepts(it) }) }
    }

    /** The outline [sides] on a picture of [w] x [h] as [SIDE] points for each side, as parts (0..1) of the picture. */
    private fun evenly(sides: List<FloatArray>, w: Int, h: Int): FloatArray {
        val out = FloatArray(8 * SIDE)
        for ((n, s) in sides.withIndex()) for (i in 0 until SIDE) {
            val a = i * (s.size / 2 - 1f) / SIDE; val j = 2 * a.toInt(); val p = a - a.toInt(); val o = 2 * (n * SIDE + i)
            out[o] = (s[j] + (s[j + 2] - s[j]) * p) / w; out[o + 1] = (s[j + 1] + (s[j + 3] - s[j + 1]) * p) / h
        }
        return out
    }

    /** Emulator test: the outline on a picture shown in place of the preview. */
    private fun testOutline(f: File) {
        val b = decode(f, 1600) ?: return
        val k = 320f / kotlin.math.max(b.width, b.height)
        val s = Bitmap.createScaledBitmap(b, (b.width * k).toInt(), (b.height * k).toInt(), true)
        val px = IntArray(s.width * s.height); s.getPixels(px, 0, s.width, 0, 0, s.width, s.height)
        for (i in px.indices) px[i] = (Color.red(px[i]) * 77 + Color.green(px[i]) * 150 + Color.blue(px[i]) * 29) shr 8
        guide.background = android.graphics.drawable.BitmapDrawable(resources, b).apply { gravity = Gravity.FILL }
        guide.post {
            watching = Watch.SHEET
            guide.fitBackground()
            analysisExec.execute { showSheet(px, s.width, s.height) }
        }
    }

    // ---------------------------------------------------------------- book: shoot when a page was turned
    private class Motion {
        var prev: IntArray? = null
        var moved = false
        var stillSince = 0L
        var lastShot = 0L
        fun reset() { prev = null; moved = false; stillSince = 0L }
    }
    private val motion = Motion()

    private fun watchPages(img: ImageProxy) {
        try {
            if (busy) return
            val plane = img.planes[0]
            val buf = plane.buffer; val stride = plane.rowStride
            val gw = 24; val gh = 18
            val cells = IntArray(gw * gh)
            for (gy in 0 until gh) for (gx in 0 until gw) {
                var sum = 0; var n = 0
                val y0 = gy * img.height / gh; val y1 = (gy + 1) * img.height / gh
                val x0 = gx * img.width / gw; val x1 = (gx + 1) * img.width / gw
                var y = y0
                while (y < y1) { var x = x0; while (x < x1) { sum += buf.get(y * stride + x).toInt() and 0xFF; n++; x += 4 }; y += 4 }
                cells[gy * gw + gx] = if (n > 0) sum / n else 0
            }
            val prev = motion.prev
            motion.prev = cells
            if (prev == null) return
            var diff = 0
            for (i in cells.indices) diff += kotlin.math.abs(cells[i] - prev[i])
            val mean = diff / cells.size
            val now = System.currentTimeMillis()
            if (mean > 10) { motion.moved = true; motion.stillSince = 0L; return }
            if (mean > 3) { motion.stillSince = 0L; return }
            if (motion.stillSince == 0L) motion.stillSince = now
            // after a page turn, wait until the book is still for a moment, then take the photo
            if (motion.moved && now - motion.stillSince > 800 && now - motion.lastShot > 1500) {
                motion.moved = false; motion.lastShot = now
                runOnUiThread { if (mode == BOOK && !busy) { vibrate(); shoot() } }
            }
        } catch (_: Throwable) {
        } finally { img.close() }
    }

    private fun saveIdCard(front: Side, back: Side?) {
        idFront = null
        val sides = listOfNotNull(front, back)
        startActivity(Intent(this, ScanReviewActivity::class.java)
            .putStringArrayListExtra(ScanReviewActivity.EXTRA_CARD, ArrayList(sides.flatMap { listOf(it.photo.path, it.card.path, it.quad?.joinToString(" ") ?: "") }))
            .putExtra(ScanReviewActivity.EXTRA_CARD_PART, idKinds[idKind].part).putExtra(ScanReviewActivity.EXTRA_CARD_RATIO, idKinds[idKind].ratio)
            .putExtra(ScanReviewActivity.EXTRA_FROM, mode).putExtra(ScanReviewActivity.EXTRA_OPTION, idKind))
        finish()
    }

    /**
     * The card on the photo [f], cut along its edges and straight; shows how it is scanned. When the edges are not
     * clear the user puts the corners right first. [framed]: it was photographed inside the frame on the screen.
     */
    private suspend fun scanCard(f: File, framed: Boolean = true): Side? {
        val photo = withContext(Dispatchers.IO) { ScanPage.load(this@CameraActivity, Uri.fromFile(f)) } ?: return null
        val kind = idKinds[idKind]
        val out = File(dir, "card_${System.nanoTime()}.jpg")
        val all = android.graphics.Rect(0, 0, photo.width, photo.height)
        val room = (if (framed) guideOn(photo, 0.14f) else null) ?: all
        val guess = (if (framed) guideOn(photo) else null) ?: all
        val found = withContext(Dispatchers.Default) { ScanPage.card(photo, kind.ratio, room, guess) }
        var quad: FloatArray? = found.quad
        val flat = if (found.sure) withContext(Dispatchers.Default) { ScanPage.cutCard(photo, found.quad, kind.ratio, ScanPage.cardWidth(kind.part)) } else {
            Toast.makeText(this, R.string.card_corners, Toast.LENGTH_LONG).show()
            val wait = kotlinx.coroutines.CompletableDeferred<Intent?>(); cornersWait = wait
            askCorners.launch(Intent(this, CropActivity::class.java).putExtra(CropActivity.EXTRA_URI, Uri.fromFile(f))
                .putExtra(CropActivity.EXTRA_CORNERS, true).putExtra(CropActivity.EXTRA_QUAD, found.quad).putExtra(CropActivity.EXTRA_RATIO, kind.ratio))
            val r = wait.await() ?: return null
            quad = r.getFloatArrayExtra(CropActivity.RESULT_QUAD)
            withContext(Dispatchers.IO) {
                val c = File(r.getStringExtra(CropActivity.RESULT_PATH)!!)
                FileUtil.decodeImage(this@CameraActivity, Uri.fromFile(c)).also { c.delete() }
            } ?: return null
        }
        val stage = ScanAnimView(this)
        addContentView(stage, FrameLayout.LayoutParams(-1, -1))
        try {
            // a copy the size of the screen is enough for the show
            val k = min(1f, 1600f / kotlin.math.max(photo.width, photo.height))
            val small = Bitmap.createScaledBitmap(photo, (photo.width * k).toInt(), (photo.height * k).toInt(), true)
            stage.show(small, ScanPage.Found(quad?.let { q -> FloatArray(8) { q[it] * k } }, null, null, 1f), getString(R.string.scan_working))
            val clean = withContext(Dispatchers.Default) {
                FileUtil.saveBitmap(flat, out, quality = 96)
                ScanPage.cleanCard(flat, Prefs.scanLook)
            }
            stage.flatten(flat, 420)
            stage.sweep(clean, 1000)
        } finally { stage.animate().alpha(0f).setDuration(220).withEndAction { (stage.parent as? ViewGroup)?.removeView(stage) }.start() }
        return Side(f, out, quad)
    }

    /** Cuts the part of the photo that was inside the guide on screen. */
    private fun cropToGuide(b: Bitmap): Bitmap = guideOn(b)?.let { Bitmap.createBitmap(b, it.left, it.top, it.width(), it.height()) } ?: b

    /** The guide on the screen in pixels of the photo [b], with [more] of its width around it. */
    private fun guideOn(b: Bitmap, more: Float = 0f): android.graphics.Rect? {
        val g = guide.guideRect() ?: return null
        g.inset(-g.width() * more, -g.width() * more)
        // the preview shows the whole photo fitted (FIT_CENTER) in the view
        val vw = guide.width.toFloat(); val vh = guide.height.toFloat()
        val k = min(vw / b.width, vh / b.height)
        val ox = (vw - b.width * k) / 2; val oy = (vh - b.height * k) / 2
        val l = ((g.left - ox) / k).toInt().coerceIn(0, b.width - 1)
        val t = ((g.top - oy) / k).toInt().coerceIn(0, b.height - 1)
        val r = ((g.right - ox) / k).toInt().coerceIn(l + 1, b.width)
        val bt = ((g.bottom - oy) / k).toInt().coerceIn(t + 1, b.height)
        return android.graphics.Rect(l, t, r, bt)
    }

    private fun finishShots() {
        if (toNotebook) {
            if (notebook.exists()) startActivity(Intent(this, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_URI, Uri.fromFile(notebook)))
            return
        }
        val kind = when (mode) {
            CONVERT -> when (convertOption) { TO_WORD -> "docx"; TO_TABLE -> "xlsx"; else -> "pdf" }
            PPT -> "pptx"
            else -> null
        }
        if (kind != null && shots.isNotEmpty() && !returnMode) { convertShots(kind); return }
        if (mode == ID && idFront != null && shots.isEmpty()) {
            saveIdCard(idFront!!, null)
            return
        }
        if (shots.isEmpty()) return
        val paths = ArrayList(shots.map { it.path })
        shots.clear()
        if (returnMode) {
            setResult(RESULT_OK, Intent().putStringArrayListExtra(RESULT_PATHS, paths))
        } else {
            startActivity(Intent(this, ScanReviewActivity::class.java).putStringArrayListExtra(ScanReviewActivity.EXTRA_IMAGES, paths)
                // portraits, boards and photos with a date are finished pictures
                .putExtra(ScanReviewActivity.EXTRA_KEEP, mode == PHOTO || mode == BOARD || mode == TIME)
                .putExtra(ScanReviewActivity.EXTRA_FROM, mode).putExtra(ScanReviewActivity.EXTRA_OPTION, if (mode == ID) idKind else -1)
                // exam papers are cut out already
                .putExtra(ScanReviewActivity.EXTRA_CUT, mode != EXAM))
        }
        finish()
    }

    private fun launchSmart() {
        try {
            val o = com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.Builder()
                .setGalleryImportAllowed(Prefs.scanGallery)
                .setResultFormats(com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                .setScannerMode(when (Prefs.scanMode) {
                    "base" -> com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_BASE
                    "filter" -> com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_BASE_WITH_FILTER
                    else -> com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_FULL
                })
                .apply { if (Prefs.scanPageLimit > 0) setPageLimit(Prefs.scanPageLimit) }.build()
            com.google.mlkit.vision.documentscanner.GmsDocumentScanning.getClient(o).getStartScanIntent(this)
                .addOnSuccessListener { s -> smartScan.launch(androidx.activity.result.IntentSenderRequest.Builder(s).build()) }
                .addOnFailureListener { Toast.makeText(this, R.string.smart_unavailable, Toast.LENGTH_LONG).show() }
        } catch (_: Throwable) {
            Toast.makeText(this, R.string.smart_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    // ---------------------------------------------------------------- gallery
    private fun openGallery() = try { pickGallery.launch("image/*") } catch (_: Exception) {}

    private fun fromGallery(uris: List<Uri>) {
        lifecycleScope.launch {
            try {
                when (mode) {
                    QR -> {
                        val text = withContext(Dispatchers.IO) {
                            FileUtil.decodeImage(this@CameraActivity, uris[0], 2000)?.let { decodeBitmap(it) }
                        }
                        if (text != null) showCode(text) else Toast.makeText(this@CameraActivity, R.string.qr_not_found, Toast.LENGTH_LONG).show()
                    }
                    OCR, TRANSLATE -> {
                        val b = withContext(Dispatchers.IO) { FileUtil.decodeImage(this@CameraActivity, uris[0], 3000) } ?: return@launch
                        if (mode == TRANSLATE) Translate.picture(this@CameraActivity, b) else runOcr(b)
                    }
                    else -> {
                        for (u in uris) {
                            val f = File(dir, "pick_${System.nanoTime()}.jpg")
                            withContext(Dispatchers.IO) {
                                contentResolver.openInputStream(u)?.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                            }
                            if (f.length() == 0L) continue
                            if (mode == ID && idKinds[idKind].ratio > 0) {
                                // one side of the card: cut out when its edges are seen, else the whole picture
                                val b = scanCard(f, framed = false) ?: continue
                                if (idKinds[idKind].sides == 1) { saveIdCard(b, null); return@launch }
                                val front = idFront
                                if (front == null) { idFront = b; hint.setText(R.string.cam_hint_id_back) } else { saveIdCard(front, b); return@launch }
                            } else if (mode == DOC || mode == BATCH) {
                                shots += f
                            } else {
                                busy = true
                                try { handlePhoto(f, framed = false) } finally { busy = false }
                                // these open one picture at a time
                                if (mode == ERASE || mode == SIGN || mode == COUNT || mode == RESTORE) return@launch
                            }
                        }
                        if (mode == DOC && (!returnMode || single)) finishShots() else updateDone()
                    }
                }
            } catch (e: Throwable) {
                Dialogs.message(this@CameraActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }

    // ---------------------------------------------------------------- text
    private fun runOcr(b: Bitmap) {
        Ocr.ensure(this) {
            val dlg = DocTools.progress(this, R.string.reading_text)
            lifecycleScope.launch {
                try {
                    val text = withContext(Dispatchers.Default) { Ocr.recognize(this@CameraActivity, b) }
                    dlg.dismiss()
                    if (text.isBlank()) { Toast.makeText(this@CameraActivity, R.string.no_text_found, Toast.LENGTH_LONG).show(); return@launch }
                    DocTools.textResult(this@CameraActivity, text)
                } catch (e: Throwable) {
                    dlg.dismiss()
                    Dialogs.message(this@CameraActivity, R.string.error, e.message ?: e.toString())
                }
            }
        }
    }

    // ---------------------------------------------------------------- QR / barcode
    private val reader = MultiFormatReader().apply {
        setHints(mapOf(
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.CHARACTER_SET to "UTF-8",
            DecodeHintType.POSSIBLE_FORMATS to listOf(
                BarcodeFormat.QR_CODE, BarcodeFormat.DATA_MATRIX, BarcodeFormat.AZTEC, BarcodeFormat.PDF_417,
                BarcodeFormat.EAN_13, BarcodeFormat.EAN_8, BarcodeFormat.UPC_A, BarcodeFormat.UPC_E,
                BarcodeFormat.CODE_128, BarcodeFormat.CODE_39, BarcodeFormat.CODE_93, BarcodeFormat.ITF, BarcodeFormat.CODABAR
            )
        ))
    }
    private var frameNo = 0

    private fun analyze(img: ImageProxy) {
        try {
            if (qrPaused) return
            val plane = img.planes[0]
            val buf = plane.buffer
            val stride = plane.rowStride
            val w = img.width; val h = img.height
            val data = ByteArray(buf.remaining()).also { buf.get(it) }
            var result = tryDecode(PlanarYUVLuminanceSource(data, stride, h, 0, 0, w, h, false))
            if (result == null && (frameNo++ % 2 == 1)) {
                // 1-D barcodes held across the phone: look at the frame turned a quarter
                val rot = ByteArray(w * h)
                for (y in 0 until h) for (x in 0 until w) rot[x * h + (h - 1 - y)] = data[y * stride + x]
                result = tryDecode(PlanarYUVLuminanceSource(rot, h, w, 0, 0, h, w, false))
            }
            val found = result
            if (found != null) {
                qrPaused = true
                runOnUiThread { showCode(found) }
            }
        } catch (_: Throwable) {
        } finally {
            img.close()
        }
    }

    private fun tryDecode(src: com.google.zxing.LuminanceSource): String? = try {
        reader.decodeWithState(BinaryBitmap(HybridBinarizer(src))).text
    } catch (_: Exception) { null } finally { reader.reset() }

    private fun decodeBitmap(b: Bitmap): String? {
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        val src = RGBLuminanceSource(b.width, b.height, px)
        return tryDecode(src) ?: tryDecode(src.invert())
    }

    private fun showCode(text: String) {
        vibrate()
        DocTools.codeResult(this, text) { qrPaused = false }
    }

    private fun vibrate() {
        try {
            val v = if (Build.VERSION.SDK_INT >= 31) (getSystemService(android.os.VibratorManager::class.java)).defaultVibrator
                else @Suppress("DEPRECATION") (getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)
            if (Build.VERSION.SDK_INT >= 26) v?.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
            else @Suppress("DEPRECATION") v?.vibrate(60)
        } catch (_: Throwable) {}
    }
}

/** Draws the framing guide over the camera preview. */
class GuideView(ctx: Context) : View(ctx) {
    enum class Kind { NONE, CARD, SQUARE, BOOK, PHOTO }
    var kind = Kind.NONE
        set(v) { field = v; invalidate() }
    /** Width / height of the personal photo frame. */
    var ratio = 35f / 45f
        set(v) { field = v; invalidate() }
    /** Width / height of the card frame. */
    var cardRatio = 1.586f
        set(v) { field = v; invalidate() }
    /** Lines that divide the picture in thirds, to hold the phone straight. */
    var grid = false
        set(v) { field = v; invalidate() }
    /** Number of card sides on the small drawing of the finished sheet; 0 hides it. */
    var sheet = 0
        set(v) { field = v; invalidate() }
    /** The outline of the paper seen by the camera, points x, y as parts (0..1) of the picture; null when there is none. */
    var sheetLine: FloatArray? = null
        set(v) { if (field == null && v == null) return; field = v; invalidate() }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(ctx, R.color.scan_line); style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND
        strokeWidth = 2.5f * ctx.resources.displayMetrics.density
    }
    private val inside = Paint().apply { color = (ContextCompat.getColor(ctx, R.color.scan_line) and 0xFFFFFF) or 0x14000000 }
    private val thin = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99FFFFFF.toInt(); strokeWidth = ctx.resources.displayMetrics.density }
    private val dim = Paint().apply { color = 0x88000000.toInt() }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 3 * ctx.resources.displayMetrics.density
    }
    private val dash = Paint(line).apply { pathEffect = DashPathEffect(floatArrayOf(24f, 16f), 0f) }

    /** The guide rectangle in view coordinates (card and square modes). */
    fun guideRect(): RectF? {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return null
        return when (kind) {
            Kind.CARD -> { val cw = w * 0.86f; val ch = cw / cardRatio; RectF((w - cw) / 2, (h - ch) / 2, (w + cw) / 2, (h + ch) / 2) }
            Kind.SQUARE -> { val s = min(w, h) * 0.66f; RectF((w - s) / 2, (h - s) / 2.2f, (w + s) / 2, (h - s) / 2.2f + s) }
            Kind.PHOTO -> {
                var ph = h * 0.52f; var pw = ph * ratio
                if (pw > w * 0.8f) { pw = w * 0.8f; ph = pw / ratio }
                RectF((w - pw) / 2, (h - ph) / 2.3f, (w + pw) / 2, (h - ph) / 2.3f + ph)
            }
            else -> null
        }
    }

    /** The 3:4 picture as it is shown on the screen. */
    private fun pictureRect(): RectF {
        val w = width.toFloat(); val h = height.toFloat()
        val k = min(w / 3f, h / 4f)
        return RectF((w - 3 * k) / 2, (h - 4 * k) / 2, (w + 3 * k) / 2, (h + 4 * k) / 2)
    }

    private var focusX = -1f; private var focusY = 0f
    private val focusOff = Runnable { focusX = -1f; invalidate() }
    /** A small ring where the camera is made sharp. */
    fun focusAt(x: Float, y: Float) { focusX = x; focusY = y; invalidate(); removeCallbacks(focusOff); postDelayed(focusOff, 900) }

    override fun dispatchDraw(c: Canvas) {
        super.dispatchDraw(c)
        if (focusX >= 0) c.drawCircle(focusX, focusY, 30 * resources.displayMetrics.density, ring)
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2 * ctx.resources.displayMetrics.density }

    /** With a card frame on the screen only an outline that fills the frame is shown. */
    fun accepts(q: FloatArray): Boolean {
        val g = guideRect() ?: return true
        val p = pictureRect()
        val xs = (0 until q.size / 2).map { p.left + q[2 * it] * p.width() }; val ys = (0 until q.size / 2).map { p.top + q[2 * it + 1] * p.height() }
        val r = RectF(xs.min(), ys.min(), xs.max(), ys.max())
        val m = g.width() * 0.14f
        return r.left > g.left - m && r.right < g.right + m && r.top > g.top - m && r.bottom < g.bottom + m && r.width() * r.height() > 0.3f * g.width() * g.height()
    }

    /** Emulator test: puts the background picture where the preview would be. */
    fun fitBackground() {
        val b = (background as? android.graphics.drawable.BitmapDrawable) ?: return
        val r = pictureRect()
        background = android.graphics.drawable.InsetDrawable(b, r.left.toInt(), r.top.toInt(), (width - r.right).toInt(), (height - r.bottom).toInt())
    }

    private fun drawSheetLine(c: Canvas) {
        val q = sheetLine ?: return
        val r = pictureRect()
        val p = Path()
        for (i in 0 until q.size / 2) {
            val x = r.left + q[2 * i] * r.width(); val y = r.top + q[2 * i + 1] * r.height()
            if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
        }
        p.close()
        c.drawPath(p, inside); c.drawPath(p, edge)
    }

    private fun drawGrid(c: Canvas) {
        val r = pictureRect()
        for (i in 1..2) {
            val x = r.left + r.width() * i / 3; val y = r.top + r.height() * i / 3
            c.drawLine(x, r.top, x, r.bottom, thin)
            c.drawLine(r.left, y, r.right, y, thin)
        }
    }

    /** A small A4 sheet in the corner that shows where the card will be. */
    private fun drawSheet(c: Canvas) {
        val d = resources.displayMetrics.density
        val w = 58 * d; val h = w * 1.414f
        val g = guideRect()
        val top = (g?.top ?: (height * 0.4f)) - h - 14 * d
        val r = RectF(width - w - 18 * d, top, width - 18 * d, top + h)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        c.drawRoundRect(r, 4 * d, 4 * d, p)
        p.color = 0xFF9AA5B1.toInt()
        if (kind != Kind.CARD) {
            c.drawRect(r.left + 5 * d, r.top + 5 * d, r.right - 5 * d, r.bottom - 5 * d, p)
            return
        }
        val cw = w * if (sheet == 1) 0.8f else 0.62f; val ch = cw / cardRatio
        for (i in 0 until sheet) {
            val y = r.top + h * (if (i == 0) 0.10f else 0.52f)
            c.drawRoundRect(RectF(r.centerX() - cw / 2, y, r.centerX() + cw / 2, y + ch), 2 * d, 2 * d, p)
        }
    }

    override fun onDraw(c: Canvas) {
        if (grid) drawGrid(c)
        if (kind == Kind.BOOK) {
            val p = Path().apply { moveTo(width / 2f, height * 0.12f); lineTo(width / 2f, height * 0.78f) }
            c.drawPath(p, dash)
            return
        }
        val r = guideRect()
        if (r == null) { drawSheetLine(c); if (sheet > 0) drawSheet(c); return }
        val rr = 18 * resources.displayMetrics.density
        val p = Path().apply {
            addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
            addRoundRect(r, rr, rr, Path.Direction.CCW)
        }
        c.drawPath(p, dim)
        if (sheet > 0) drawSheet(c)
        if (kind == Kind.PHOTO) {
            c.drawRect(r, line)
            // where the head goes: face oval in the upper part, chin at about 3/4 of the height
            val fw = r.width() * 0.56f; val top = r.top + r.height() * 0.12f; val bottom = r.top + r.height() * 0.78f
            c.drawOval(RectF(r.centerX() - fw / 2, top, r.centerX() + fw / 2, bottom), dash)
            return
        }
        c.drawRoundRect(r, rr, rr, line)
        drawSheetLine(c)
    }
}
