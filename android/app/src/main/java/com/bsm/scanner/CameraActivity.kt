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
        const val EXTRA_MODE = "mode"
        const val EXTRA_RETURN = "return"
        const val RESULT_PATHS = "paths"
        const val DOC = "doc"; const val BATCH = "batch"; const val ID = "id"; const val BOOK = "book"
        const val TIME = "time"; const val OCR = "ocr"; const val TRANSLATE = "translate"; const val QR = "qr"

        fun open(ctx: Context, mode: String) =
            ctx.startActivity(Intent(ctx, CameraActivity::class.java).putExtra(EXTRA_MODE, mode))
    }

    private data class Mode(val key: String, val label: Int, val hint: Int)

    private val allModes = listOf(
        Mode(DOC, R.string.cam_doc, R.string.cam_hint_doc),
        Mode(BATCH, R.string.cam_batch, R.string.cam_hint_batch),
        Mode(ID, R.string.cam_id, R.string.cam_hint_id_front),
        Mode(BOOK, R.string.cam_book, R.string.cam_hint_book),
        Mode(TIME, R.string.cam_time, R.string.cam_hint_time),
        Mode(OCR, R.string.cam_ocr, R.string.cam_hint_ocr),
        Mode(TRANSLATE, R.string.cam_translate, R.string.cam_hint_translate),
        Mode(QR, R.string.cam_qr, R.string.cam_hint_qr),
    )
    private lateinit var modes: List<Mode>
    private var mode = DOC
    private var returnMode = false

    private lateinit var preview: PreviewView
    private lateinit var guide: GuideView
    private lateinit var hint: TextView
    private lateinit var shutter: View
    private lateinit var doneBtn: TextView
    private lateinit var flashBtn: ImageButton
    private lateinit var modeRow: LinearLayout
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
    private var idFront: Bitmap? = null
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        returnMode = intent.getBooleanExtra(EXTRA_RETURN, false)
        modes = if (returnMode) allModes.filter { it.key == DOC || it.key == BATCH } else allModes
        mode = intent.getStringExtra(EXTRA_MODE)?.takeIf { m -> modes.any { it.key == m } } ?: if (returnMode) BATCH else DOC
        buildUi()
        selectMode(mode)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else askCamera.launch(Manifest.permission.CAMERA)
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
        tooltipText = contentDescription
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(dp(44f), dp(44f))
    }

    private fun buildUi() {
        window.decorView.setBackgroundColor(Color.BLACK)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        root.addView(preview, FrameLayout.LayoutParams(-1, -1))
        guide = GuideView(this)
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
        flashBtn = roundBtn(R.drawable.ic_flash_off, R.string.cam_flash) { toggleFlash() }
        top.addView(flashBtn)
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        hint = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
            background = GradientDrawable().apply { cornerRadius = dp(16f).toFloat(); setColor(0x88000000.toInt()) }
        }
        root.addView(hint, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(72f) })

        // bottom panel: modes + shutter row
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xCC000000.toInt())
            setPadding(0, dp(8f), 0, dp(18f))
        }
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
            setPadding(dp(28f), dp(12f), dp(28f), 0)
        }
        row.addView(roundBtn(R.drawable.ic_photo_library, R.string.cam_gallery) { openGallery() }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(52f), dp(52f))
        })
        row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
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
        row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        doneBtn = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { cornerRadius = dp(26f).toFloat(); setColor(ContextCompat.getColor(context, R.color.brand)) }
            setOnClickListener { finishShots() }
        }
        row.addView(doneBtn, LinearLayout.LayoutParams(dp(52f), dp(52f)))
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

    private fun selectMode(key: String) {
        if (busy) return
        val leavingQr = mode == QR && key != QR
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
        guide.kind = when (key) { ID -> GuideView.Kind.CARD; QR -> GuideView.Kind.SQUARE; BOOK -> GuideView.Kind.BOOK; else -> GuideView.Kind.NONE }
        shutter.visibility = if (key == QR) View.INVISIBLE else View.VISIBLE
        updateDone()
        if (provider != null && (key == QR || leavingQr)) bindUseCases()
    }

    private fun updateDone() {
        val n = shots.size
        val show = n > 0 || (mode == ID && idFront != null)
        doneBtn.visibility = if (show && mode != QR) View.VISIBLE else View.INVISIBLE
        doneBtn.text = if (mode == ID && idFront != null && n == 0) getString(R.string.cam_skip) else "✓ $n"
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

    private fun bindUseCases() {
        val p = provider ?: return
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
            camera = if (mode == QR) {
                val an = ImageAnalysis.Builder().setResolutionSelector(sel)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                an.setAnalyzer(analysisExec) { img -> analyze(img) }
                p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, an)
            } else p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, cap)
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

    private suspend fun handlePhoto(f: File) {
        when (mode) {
            DOC -> { shots += f; if (!returnMode) finishShots() else updateDone() }
            BATCH -> { shots += f; Toast.makeText(this, getString(R.string.cam_taken, shots.size), Toast.LENGTH_SHORT).show() }
            TIME -> {
                withContext(Dispatchers.IO) {
                    val b = decode(f) ?: return@withContext
                    val text = SimpleDateFormat("yyyy-MM-dd  HH:mm", Locale.US).format(Date(f.lastModified()))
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
            ID -> {
                val card = withContext(Dispatchers.IO) { decode(f)?.let { cropToGuide(it) } } ?: return
                f.delete()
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
                val b = withContext(Dispatchers.IO) { decode(f, 3000) } ?: return
                f.delete()
                runOcr(b)
            }
        }
    }

    private suspend fun saveIdCard(front: Bitmap, back: Bitmap?) {
        val page = withContext(Dispatchers.IO) {
            File(dir, "id_${System.nanoTime()}.jpg").also { FileUtil.saveBitmap(PdfTools.idCardPage(front, back), it, quality = 92) }
        }
        idFront = null
        shots += page
        finishShots()
    }

    /** Cuts the part of the photo that was inside the card guide on screen. */
    private fun cropToGuide(b: Bitmap): Bitmap {
        val g = guide.guideRect() ?: return b
        // the preview shows the whole photo fitted (FIT_CENTER) in the view
        val vw = guide.width.toFloat(); val vh = guide.height.toFloat()
        val k = min(vw / b.width, vh / b.height)
        val ox = (vw - b.width * k) / 2; val oy = (vh - b.height * k) / 2
        val l = ((g.left - ox) / k).toInt().coerceIn(0, b.width - 1)
        val t = ((g.top - oy) / k).toInt().coerceIn(0, b.height - 1)
        val r = ((g.right - ox) / k).toInt().coerceIn(l + 1, b.width)
        val bt = ((g.bottom - oy) / k).toInt().coerceIn(t + 1, b.height)
        return Bitmap.createBitmap(b, l, t, r - l, bt - t)
    }

    private fun finishShots() {
        if (mode == ID && idFront != null && shots.isEmpty()) {
            val front = idFront!!
            lifecycleScope.launch { saveIdCard(front, null) }
            return
        }
        if (shots.isEmpty()) return
        val paths = ArrayList(shots.map { it.path })
        shots.clear()
        if (returnMode) {
            setResult(RESULT_OK, Intent().putStringArrayListExtra(RESULT_PATHS, paths))
        } else {
            startActivity(Intent(this, ScanReviewActivity::class.java).putStringArrayListExtra(ScanReviewActivity.EXTRA_IMAGES, paths))
        }
        finish()
    }

    private fun launchSmart() {
        try {
            val o = com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.Builder()
                .setGalleryImportAllowed(true)
                .setResultFormats(com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                .setScannerMode(com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_FULL).build()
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
                        runOcr(b)
                    }
                    else -> {
                        for (u in uris) {
                            val f = File(dir, "pick_${System.nanoTime()}.jpg")
                            withContext(Dispatchers.IO) {
                                contentResolver.openInputStream(u)?.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                            }
                            if (f.length() == 0L) continue
                            if (mode == ID) {
                                // a picked picture is used whole as one side of the card
                                val b = withContext(Dispatchers.IO) { decode(f) } ?: continue
                                f.delete()
                                val front = idFront
                                if (front == null) { idFront = b; hint.setText(R.string.cam_hint_id_back) } else { saveIdCard(front, b); return@launch }
                            } else if (mode == DOC || mode == BATCH) {
                                shots += f
                            } else {
                                busy = true
                                try { handlePhoto(f) } finally { busy = false }
                            }
                        }
                        if (mode == DOC && !returnMode) finishShots() else updateDone()
                    }
                }
            } catch (e: Throwable) {
                Dialogs.message(this@CameraActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }

    // ---------------------------------------------------------------- text
    private fun runOcr(b: Bitmap) {
        val translate = mode == TRANSLATE
        Ocr.ensure(this) {
            val dlg = DocTools.progress(this, R.string.reading_text)
            lifecycleScope.launch {
                try {
                    val text = withContext(Dispatchers.Default) { Ocr.recognize(this@CameraActivity, b) }
                    dlg.dismiss()
                    if (text.isBlank()) { Toast.makeText(this@CameraActivity, R.string.no_text_found, Toast.LENGTH_LONG).show(); return@launch }
                    if (translate) DocTools.translate(this@CameraActivity, text)
                    else DocTools.textResult(this@CameraActivity, text)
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
                else @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
            v?.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Throwable) {}
    }
}

/** Draws the framing guide over the camera preview. */
class GuideView(ctx: Context) : View(ctx) {
    enum class Kind { NONE, CARD, SQUARE, BOOK }
    var kind = Kind.NONE
        set(v) { field = v; invalidate() }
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
            Kind.CARD -> { val cw = w * 0.86f; val ch = cw / 1.586f; RectF((w - cw) / 2, (h - ch) / 2, (w + cw) / 2, (h + ch) / 2) }
            Kind.SQUARE -> { val s = min(w, h) * 0.66f; RectF((w - s) / 2, (h - s) / 2.2f, (w + s) / 2, (h - s) / 2.2f + s) }
            else -> null
        }
    }

    override fun onDraw(c: Canvas) {
        if (kind == Kind.BOOK) {
            val p = Path().apply { moveTo(width / 2f, height * 0.12f); lineTo(width / 2f, height * 0.78f) }
            c.drawPath(p, dash)
            return
        }
        val r = guideRect() ?: return
        val rr = 18 * resources.displayMetrics.density
        val p = Path().apply {
            addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
            addRoundRect(r, rr, rr, Path.Direction.CCW)
        }
        c.drawPath(p, dim)
        c.drawRoundRect(r, rr, rr, line)
    }
}
