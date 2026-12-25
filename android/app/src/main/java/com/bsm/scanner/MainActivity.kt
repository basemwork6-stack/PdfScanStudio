package com.bsm.scanner

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.slider.Slider
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Home of version 2: bottom navigation with Home, Files, Tools and Me. */
class MainActivity : BaseActivity() {

    companion object {
        private const val TAB_HOME = 1; private const val TAB_FILES = 2; private const val TAB_TOOLS = 3; private const val TAB_ME = 4
        const val MIME_PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    }

    private lateinit var nav: BottomNavigationView
    private lateinit var fab: ExtendedFloatingActionButton
    private val pagesById = HashMap<Int, View>()
    private lateinit var homeRecent: LinearLayout
    private lateinit var homeEmpty: View
    private lateinit var filesList: LinearLayout
    private lateinit var filesEmpty: View
    private lateinit var search: EditText
    private lateinit var dropHint: TextView

    // ---------------------------------------------------------------- pickers (one pending callback each)
    private var onDoc: ((Uri) -> Unit)? = null
    private val pickDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val p = onDoc; onDoc = null
        if (uri != null && p != null) p(uri)
    }
    private var onImages: ((List<Uri>) -> Unit)? = null
    private val pickImages = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        val p = onImages; onImages = null
        if (uris.isNotEmpty() && p != null) p(uris)
    }

    private fun pick(mimes: Array<String>, then: (Uri) -> Unit) {
        onDoc = then
        try { pickDoc.launch(mimes) } catch (_: Exception) {}
    }

    /** Picks a PDF and hands over a working copy in the cache plus its name. */
    private fun pickPdf(then: (File, String) -> Unit) = pick(arrayOf("application/pdf")) { u ->
        lifecycleScope.launch {
            try {
                val (f, n) = withContext(Dispatchers.IO) {
                    Pair(FileUtil.copyToCache(this@MainActivity, u, "tool_${System.nanoTime()}.pdf"), FileUtil.displayName(this@MainActivity, u))
                }
                then(f, n)
            } catch (e: Throwable) {
                Dialogs.message(this@MainActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }

    // ---------------------------------------------------------------- lifecycle
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        if (!Prefs.languageChosen) askLanguage()
        if (savedInstanceState == null) handleIncoming(intent)
        else nav.selectedItemId = savedInstanceState.getInt("tab", TAB_HOME)
        intent.getStringExtra("bsm_selftest")?.takeIf { it.startsWith("/data/local/tmp/") }?.let { d ->
            Thread { SelfTest.run(applicationContext, java.io.File(d)) }.start()
        }
        // emulator test: a camera mode with a picture in place of the camera's (the camera screen is not open to other apps)
        intent.getStringExtra("bsm_camera")?.takeIf { savedInstanceState == null }?.let { mode ->
            startActivity(Intent(this, CameraActivity::class.java).putExtra(CameraActivity.EXTRA_MODE, mode)
                .putExtra(CameraActivity.EXTRA_OPTION, intent.getIntExtra("option", -1))
                .putExtra("bsm_test_outline", intent.getBooleanExtra("bsm_test_outline", false))
                .putExtra("bsm_test_image", intent.getStringExtra("bsm_test_image")))
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (nav.selectedItemId != TAB_HOME) nav.selectedItemId = TAB_HOME else finish()
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", nav.selectedItemId)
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

    // ---------------------------------------------------------------- building blocks
    private fun dp(v: Float) = Dialogs.dp(this, v)
    private fun color(id: Int) = ContextCompat.getColor(this, id)
    private fun attr(a: Int): Int {
        val ta = obtainStyledAttributes(intArrayOf(a))
        val c = ta.getColor(0, Color.GRAY); ta.recycle(); return c
    }

    private fun title(text: Int, more: Int? = null, onMore: (() -> Unit)? = null): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), dp(18f), dp(4f), dp(6f))
        }
        row.addView(TextView(this).apply {
            setText(text)
            androidx.core.widget.TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (more != null) row.addView(TextView(this).apply {
            setText(more); setTextColor(color(R.color.brand)); textSize = 13f
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            setOnClickListener { onMore?.invoke() }
        })
        return row
    }

    /** A grid tile: tinted round icon with a label under it. */
    private fun tile(icon: Int, label: Int, tint: Int, run: () -> Unit): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(2f), dp(8f), dp(2f), dp(8f))
            val tv = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
            setBackgroundResource(tv.resourceId)
            isClickable = true; isFocusable = true
            setOnClickListener { run() }
            contentDescription = getString(label)
        }
        val c = color(tint)
        box.addView(FrameLayout(this).apply {
            background = GradientDrawable().apply { cornerRadius = dp(16f).toFloat(); setColor((c and 0x00FFFFFF) or 0x22000000) }
            addView(ImageView(context).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(c)
            }, FrameLayout.LayoutParams(dp(26f), dp(26f), Gravity.CENTER))
        }, LinearLayout.LayoutParams(dp(50f), dp(50f)))
        box.addView(TextView(this).apply {
            setText(label)
            textSize = 12f
            gravity = Gravity.CENTER
            maxLines = 2
            setPadding(0, dp(6f), 0, 0)
        }, LinearLayout.LayoutParams(-1, -2))
        box.layoutParams = GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply { width = 0 }
        return box
    }

    private fun grid(cols: Int = 4) = GridLayout(this).apply { columnCount = cols; useDefaultMargins = false }

    private fun card(content: View): MaterialCardView = MaterialCardView(this).apply {
        radius = dp(20f).toFloat(); cardElevation = 0f; strokeWidth = 0
        setCardBackgroundColor(attr(com.google.android.material.R.attr.colorSurfaceContainerLow))
        addView(content)
    }

    private fun page(): Pair<NestedScrollView, LinearLayout> {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(110f))
        }
        val sv = NestedScrollView(this).apply { addView(col); isFillViewport = true }
        return sv to col
    }

    // ---------------------------------------------------------------- UI
    private fun buildUi() {
        val root = FrameLayout(this).apply { id = R.id.root }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val container = FrameLayout(this)
        column.addView(container, LinearLayout.LayoutParams(-1, 0, 1f))
        nav = BottomNavigationView(this).apply {
            menu.add(0, TAB_HOME, 0, R.string.nav_home).setIcon(R.drawable.ic_home)
            menu.add(0, TAB_FILES, 1, R.string.nav_files).setIcon(R.drawable.ic_folder)
            menu.add(0, TAB_TOOLS, 2, R.string.nav_tools).setIcon(R.drawable.ic_apps)
            menu.add(0, TAB_ME, 3, R.string.nav_me).setIcon(R.drawable.ic_person)
            labelVisibilityMode = com.google.android.material.navigation.NavigationBarView.LABEL_VISIBILITY_LABELED
        }
        column.addView(nav, LinearLayout.LayoutParams(-1, -2))
        root.addView(column, FrameLayout.LayoutParams(-1, -1))

        pagesById[TAB_HOME] = buildHome()
        pagesById[TAB_FILES] = buildFiles()
        pagesById[TAB_TOOLS] = buildTools()
        pagesById[TAB_ME] = buildMe()
        for (v in pagesById.values) container.addView(v, FrameLayout.LayoutParams(-1, -1))

        fab = ExtendedFloatingActionButton(this).apply {
            id = R.id.fabScan
            setText(R.string.scan)
            setIconResource(R.drawable.ic_photo_camera)
            setOnClickListener { CameraActivity.open(this@MainActivity, CameraActivity.DOC) }
        }
        root.addView(fab, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(96f) })

        nav.setOnItemSelectedListener { item -> show(item.itemId); true }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, ins ->
            val b = ins.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            container.setPadding(b.left, b.top, b.right, 0)
            nav.setPadding(0, 0, 0, b.bottom)
            (fab.layoutParams as FrameLayout.LayoutParams).bottomMargin = dp(80f) + b.bottom
            fab.requestLayout()
            ins
        }
        setContentView(root)
        setupDragAndDrop(root)
        show(TAB_HOME)
    }

    private fun show(tab: Int) {
        for ((k, v) in pagesById) v.visibility = if (k == tab) View.VISIBLE else View.GONE
        if (tab == TAB_HOME || tab == TAB_FILES) fab.show() else fab.hide()
        if (tab == TAB_FILES) refreshRecent()
    }

    // ---------------------------------------------------------------- home
    private fun buildHome(): View {
        val (sv, col) = page()
        // header with name, slogan and a search pill
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.header_bg)
            setPadding(dp(18f), dp(18f), dp(18f), dp(16f))
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(ImageView(this).apply { setImageResource(R.mipmap.ic_launcher) }, LinearLayout.LayoutParams(dp(46f), dp(46f)))
        val names = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12f), 0, dp(12f), 0) }
        names.addView(TextView(this).apply { text = nameAndVersion(context); setTextColor(Color.WHITE); textSize = 21f; setTypeface(typeface, android.graphics.Typeface.BOLD) })
        names.addView(TextView(this).apply { setText(R.string.tagline); setTextColor(0xFFFFE3E3.toInt()); textSize = 12.5f })
        top.addView(names, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(top)
        header.addView(TextView(this).apply {
            setText(R.string.search_files)
            setTextColor(0xFF6B6B6B.toInt())
            textSize = 14f
            gravity = Gravity.CENTER_VERTICAL
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
            compoundDrawablePadding = dp(8f)
            androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(0xFF8A8A8A.toInt()))
            setPadding(dp(14f), 0, dp(14f), 0)
            background = GradientDrawable().apply { cornerRadius = dp(22f).toFloat(); setColor(Color.WHITE) }
            setOnClickListener { nav.selectedItemId = TAB_FILES; search.requestFocus() }
        }, LinearLayout.LayoutParams(-1, dp(44f)).apply { topMargin = dp(14f) })
        col.addView(header)

        // quick tools
        val g = grid()
        g.addView(tile(R.drawable.ic_document_scanner, R.string.q_scan, R.color.t_red) { CameraActivity.open(this, CameraActivity.DOC) })
        g.addView(tile(R.drawable.ic_badge, R.string.cam_id, R.color.t_blue) { CameraActivity.open(this, CameraActivity.ID) })
        g.addView(tile(R.drawable.ic_text_snippet, R.string.cam_ocr, R.color.t_teal) { CameraActivity.open(this, CameraActivity.OCR) })
        g.addView(tile(R.drawable.ic_qr_code_scanner, R.string.cam_qr, R.color.t_purple) { CameraActivity.open(this, CameraActivity.QR) })
        g.addView(tile(R.drawable.ic_photo_library, R.string.import_images, R.color.t_orange) { importImages() })
        g.addView(tile(R.drawable.ic_upload_file, R.string.import_files, R.color.t_green) { openAnyFile() })
        g.addView(tile(R.drawable.ic_call_merge, R.string.t_merge, R.color.t_blue) { startActivity(Intent(this, MergeActivity::class.java)) })
        g.addView(tile(R.drawable.ic_apps, R.string.all_tools, R.color.t_red) { nav.selectedItemId = TAB_TOOLS })
        col.addView(card(g.apply { setPadding(dp(6f), dp(10f), dp(6f), dp(6f)) }), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12f) })

        // Word, Excel, PowerPoint
        col.addView(title(R.string.sec_office))
        val o = grid()
        for (t in officeTiles()) o.addView(t)
        col.addView(card(o.apply { setPadding(dp(6f), dp(10f), dp(6f), dp(6f)) }))

        col.addView(title(R.string.recent_files, R.string.view_all) { nav.selectedItemId = TAB_FILES })
        homeRecent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(homeRecent)
        homeEmpty = emptyState()
        col.addView(homeEmpty)
        dropHint = TextView(this).apply {
            setBackgroundResource(R.drawable.drop_bg)
            gravity = Gravity.CENTER
            setPadding(dp(14f), dp(14f), dp(14f), dp(14f))
            setText(R.string.drop_hint)
            setTextColor(attr(com.google.android.material.R.attr.colorOnSurfaceVariant))
        }
        col.addView(dropHint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) })
        col.addView(TextView(this).apply {
            setText(R.string.developed_by); gravity = Gravity.CENTER; textSize = 12f
            setTextColor(attr(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setPadding(0, dp(18f), 0, 0)
        })
        return sv
    }

    private fun officeTiles() = listOf(
        tile(R.drawable.ic_file_open, R.string.office_open, R.color.t_red) { pickOffice() },
        tile(R.drawable.ic_word, R.string.office_new_word, R.color.t_blue) { OfficeEditActivity.create(this, "docx") },
        tile(R.drawable.ic_excel, R.string.office_new_excel, R.color.t_green) { OfficeEditActivity.create(this, "xlsx") },
        tile(R.drawable.ic_ppt, R.string.office_new_ppt, R.color.t_orange) { OfficeEditActivity.create(this, "pptx") },
    )

    private fun pickOffice() = pick(arrayOf(Office.MIME_DOCX, Office.MIME_XLSX, Office.MIME_PPTX)) { OfficeEditActivity.open(this, it) }

    private fun emptyState(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        setPadding(dp(16f), dp(26f), dp(16f), dp(20f))
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_description)
            imageTintList = ColorStateList.valueOf(color(R.color.brand)); alpha = 0.35f
        }, LinearLayout.LayoutParams(dp(56f), dp(56f)))
        addView(TextView(context).apply {
            setText(R.string.no_recent); gravity = Gravity.CENTER
            setTextColor(attr(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setPadding(0, dp(8f), 0, 0)
        })
    }

    // ---------------------------------------------------------------- files
    private fun buildFiles(): View {
        val (sv, col) = page()
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(TextView(this).apply {
            setText(R.string.nav_files)
            androidx.core.widget.TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_HeadlineSmall)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(TextView(this).apply {
            setText(R.string.clear); setTextColor(color(R.color.brand)); setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            setOnClickListener {
                MaterialAlertDialogBuilder(this@MainActivity).setMessage(R.string.clear_recent_q)
                    .setPositiveButton(R.string.clear) { _, _ -> Prefs.clearRecent(); refreshRecent() }
                    .setNegativeButton(R.string.cancel, null).show()
            }
        })
        col.addView(head)
        search = EditText(this).apply {
            hint = getString(R.string.search_files)
            setSingleLine()
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
            compoundDrawablePadding = dp(8f)
            setPadding(dp(14f), 0, dp(14f), 0)
            background = GradientDrawable().apply { cornerRadius = dp(22f).toFloat(); setColor(attr(com.google.android.material.R.attr.colorSurfaceContainerHigh)) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = refreshRecent()
            })
        }
        col.addView(search, LinearLayout.LayoutParams(-1, dp(46f)).apply { topMargin = dp(10f); bottomMargin = dp(6f) })
        filesList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(filesList)
        filesEmpty = emptyState()
        col.addView(filesEmpty)
        col.addView(com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(R.string.act_open); setIconResource(R.drawable.ic_file_open); isAllCaps = false
            setOnClickListener { openAnyFile() }
        }, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(12f) })
        return sv
    }

    private fun refreshRecent() {
        if (!::homeRecent.isInitialized) return
        val items = Prefs.recent()
        homeRecent.removeAllViews()
        for (s in items.take(5)) homeRecent.addView(fileRow(s))
        homeEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        val q = search.text.toString().trim()
        filesList.removeAllViews()
        var n = 0
        for (s in items) {
            val name = FileUtil.displayName(this, Uri.parse(s))
            if (q.isNotEmpty() && !name.contains(q, ignoreCase = true)) continue
            filesList.addView(fileRow(s, name)); n++
        }
        filesEmpty.visibility = if (n == 0) View.VISIBLE else View.GONE
    }

    private fun fileRow(s: String, knownName: String? = null): View {
        val uri = Uri.parse(s)
        val name = knownName ?: FileUtil.displayName(this, uri)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(10f), dp(4f), dp(10f))
            val tv = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            setBackgroundResource(tv.resourceId)
        }
        val lower = name.lowercase()
        val (icon, tint) = when {
            lower.endsWith(".docx") -> R.drawable.ic_word to 0xFF2B579A.toInt()
            lower.endsWith(".xlsx") -> R.drawable.ic_excel to 0xFF217346.toInt()
            lower.endsWith(".pptx") -> R.drawable.ic_ppt to 0xFFC43E1C.toInt()
            else -> R.drawable.ic_picture_as_pdf to color(R.color.brand)
        }
        row.addView(FrameLayout(this).apply {
            background = GradientDrawable().apply { cornerRadius = dp(12f).toFloat(); setColor((tint and 0x00FFFFFF) or 0x1F000000) }
            addView(ImageView(context).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(tint) },
                FrameLayout.LayoutParams(dp(24f), dp(24f), Gravity.CENTER))
        }, LinearLayout.LayoutParams(dp(44f), dp(44f)))
        row.addView(TextView(this).apply {
            text = name
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setPadding(dp(12f), 0, dp(8f), 0)
            textSize = 15f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_more_vert)
            imageTintList = ColorStateList.valueOf(attr(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            contentDescription = getString(R.string.more)
            setOnClickListener { fileMenu(s, uri, name) }
        }, LinearLayout.LayoutParams(dp(40f), dp(40f)))
        row.setOnClickListener { openEditor(uri) }
        row.setOnLongClickListener { fileMenu(s, uri, name); true }
        return row
    }

    private fun fileMenu(s: String, uri: Uri, name: String) {
        MaterialAlertDialogBuilder(this).setTitle(name)
            .setItems(arrayOf(getString(R.string.open), getString(R.string.share), getString(R.string.print), getString(R.string.remove_from_recent))) { _, w ->
                when (w) {
                    0 -> openEditor(uri)
                    1 -> try { FileUtil.shareUri(this, uri, FileUtil.mime(this, uri)) } catch (_: Exception) {}
                    2 -> printUri(uri)
                    else -> { Prefs.removeRecent(s); refreshRecent() }
                }
            }.show()
    }

    // ---------------------------------------------------------------- tools
    private fun buildTools(): View {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wrap.addView(TextView(this).apply {
            setText(R.string.nav_tools)
            androidx.core.widget.TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_HeadlineSmall)
            setPadding(dp(18f), dp(14f), dp(18f), 0)
        })
        val tabs = TabLayout(this).apply {
            tabMode = TabLayout.MODE_SCROLLABLE
            setSelectedTabIndicatorColor(color(R.color.brand))
            setTabTextColors(attr(com.google.android.material.R.attr.colorOnSurfaceVariant), color(R.color.brand))
        }
        wrap.addView(tabs, LinearLayout.LayoutParams(-1, -2))
        val (sv, col) = page()
        wrap.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))

        data class T(val icon: Int, val label: Int, val tint: Int, val run: () -> Unit)
        val sections = listOf(
            R.string.sec_scan to listOf(
                T(R.drawable.ic_document_scanner, R.string.cam_doc, R.color.t_red) { CameraActivity.open(this, CameraActivity.DOC) },
                T(R.drawable.ic_burst_mode, R.string.cam_batch, R.color.t_orange) { CameraActivity.open(this, CameraActivity.BATCH) },
                T(R.drawable.ic_auto_fix_high, R.string.t_smart_erase, R.color.t_teal) { CameraActivity.open(this, CameraActivity.ERASE) },
                T(R.drawable.ic_draw, R.string.tool_signature, R.color.t_blue) { CameraActivity.open(this, CameraActivity.SIGN) },
                T(R.drawable.ic_history, R.string.t_restore, R.color.t_green) { CameraActivity.open(this, CameraActivity.RESTORE) },
                T(R.drawable.ic_grid, R.string.cam_count, R.color.t_orange) { CameraActivity.open(this, CameraActivity.COUNT) },
                T(R.drawable.ic_exam, R.string.cam_exam, R.color.t_purple) { CameraActivity.open(this, CameraActivity.EXAM) },
                T(R.drawable.ic_badge, R.string.cam_id, R.color.t_blue) { CameraActivity.open(this, CameraActivity.ID) },
                T(R.drawable.ic_passport, R.string.id_passport, R.color.t_teal) { CameraActivity.open(this, CameraActivity.ID, CameraActivity.ID_PASSPORT) },
                T(R.drawable.ic_certificate, R.string.id_certificate, R.color.t_green) { CameraActivity.open(this, CameraActivity.ID, CameraActivity.ID_CERTIFICATE) },
                T(R.drawable.ic_person, R.string.cam_photo, R.color.t_red) { CameraActivity.open(this, CameraActivity.PHOTO) },
                T(R.drawable.ic_slideshow, R.string.cam_board, R.color.t_teal) { CameraActivity.open(this, CameraActivity.BOARD) },
                T(R.drawable.ic_ppt, R.string.cam_ppt, R.color.t_orange) { CameraActivity.open(this, CameraActivity.PPT) },
                T(R.drawable.ic_description, R.string.cam_word, R.color.t_blue) { CameraActivity.open(this, CameraActivity.WORD) },
                T(R.drawable.ic_table_view, R.string.cam_excel, R.color.t_green) { CameraActivity.open(this, CameraActivity.EXCEL) },
                T(R.drawable.ic_collections, R.string.cam_notes, R.color.t_orange) { CameraActivity.open(this, CameraActivity.NOTES) },
                T(R.drawable.ic_menu_book, R.string.cam_book, R.color.t_green) { CameraActivity.open(this, CameraActivity.BOOK) },
                T(R.drawable.ic_schedule, R.string.cam_time, R.color.t_purple) { CameraActivity.open(this, CameraActivity.TIME) },
                T(R.drawable.ic_text_snippet, R.string.cam_ocr, R.color.t_teal) { CameraActivity.open(this, CameraActivity.OCR) },
                T(R.drawable.ic_translate, R.string.cam_translate, R.color.t_blue) { CameraActivity.open(this, CameraActivity.TRANSLATE) },
                T(R.drawable.ic_qr_code_scanner, R.string.cam_qr, R.color.t_red) { CameraActivity.open(this, CameraActivity.QR) },
                T(R.drawable.ic_auto_awesome, R.string.cam_smart, R.color.t_orange) { launchScanner(true) },
            ),
            R.string.sec_import to listOf(
                T(R.drawable.ic_photo_library, R.string.import_images, R.color.t_orange) { importImages() },
                T(R.drawable.ic_upload_file, R.string.import_files, R.color.t_green) { openAnyFile() },
            ),
            R.string.sec_convert to listOf(
                T(R.drawable.ic_description, R.string.t_to_word, R.color.t_blue) { pickPdf { f, n -> DocTools.convertPdf(this, f, n, "docx") } },
                T(R.drawable.ic_table_view, R.string.t_to_excel, R.color.t_green) { pickPdf { f, n -> DocTools.convertPdf(this, f, n, "xlsx") } },
                T(R.drawable.ic_slideshow, R.string.t_to_ppt, R.color.t_orange) { pickPdf { f, n -> toPpt(f, n) } },
                T(R.drawable.ic_image, R.string.t_to_images, R.color.t_purple) { pickPdf { f, n -> toImages(f, n) } },
                T(R.drawable.ic_view_day, R.string.t_long_image, R.color.t_teal) { pickPdf { f, n -> longImage(f, n) } },
                T(R.drawable.ic_picture_as_pdf, R.string.t_office_to_pdf, R.color.t_red) {
                    pick(arrayOf(Office.MIME_DOCX, Office.MIME_XLSX, Office.MIME_PPTX, "application/msword", "application/vnd.ms-excel")) { openEditor(it, asPdf = true) }
                },
                T(R.drawable.ic_collections, R.string.t_images_to_pdf, R.color.t_blue) { startActivity(Intent(this, MergeActivity::class.java)) },
            ),
            R.string.sec_office to listOf(
                T(R.drawable.ic_file_open, R.string.office_open, R.color.t_red) { pickOffice() },
                T(R.drawable.ic_word, R.string.office_new_word, R.color.t_blue) { OfficeEditActivity.create(this, "docx") },
                T(R.drawable.ic_excel, R.string.office_new_excel, R.color.t_green) { OfficeEditActivity.create(this, "xlsx") },
                T(R.drawable.ic_ppt, R.string.office_new_ppt, R.color.t_orange) { OfficeEditActivity.create(this, "pptx") },
            ),
            R.string.sec_edit to listOf(
                T(R.drawable.ic_edit_document, R.string.t_edit_pdf, R.color.t_red) { pick(arrayOf("application/pdf")) { openEditor(it) } },
                T(R.drawable.ic_edit_text, R.string.tool_edit_text, R.color.t_orange) { editorAction(EditorActivity.ACTION_EDIT_TEXT) },
                T(R.drawable.ic_no_ink, R.string.tool_ink, R.color.t_purple) { editorAction(EditorActivity.ACTION_INK) },
                T(R.drawable.ic_mosaic, R.string.tool_mosaic, R.color.t_teal) { editorAction(EditorActivity.ACTION_MOSAIC) },
                T(R.drawable.ic_stamp, R.string.tool_stamp, R.color.t_red) { editorAction(EditorActivity.ACTION_STAMP) },
                T(R.drawable.ic_draw, R.string.tool_signature, R.color.t_blue) { editorAction(EditorActivity.ACTION_SIGN) },
                T(R.drawable.ic_branding_watermark, R.string.t_watermark, R.color.t_purple) { pickPdf { f, n -> watermark(f, n) } },
                T(R.drawable.ic_auto_fix_high, R.string.t_smart_erase, R.color.t_teal) {
                    pick(arrayOf("application/pdf", "image/*")) { openEditor(it, EditorActivity.ACTION_AI) }
                },
                T(R.drawable.ic_call_merge, R.string.t_merge, R.color.t_green) { startActivity(Intent(this, MergeActivity::class.java)) },
                T(R.drawable.ic_call_split, R.string.t_extract, R.color.t_orange) { pickPdf { f, n -> extract(f, n) } },
                T(R.drawable.ic_swap_vert, R.string.t_reorder, R.color.t_blue) { editorAction(EditorActivity.ACTION_REORDER) },
                T(R.drawable.ic_delete_sweep, R.string.tool_delete_pages, R.color.t_red) { editorAction(EditorActivity.ACTION_DELETE_PAGES) },
                T(R.drawable.ic_compress, R.string.t_compress, R.color.t_teal) { pickPdf { f, n -> compress(f, n) } },
                T(R.drawable.ic_lock, R.string.t_lock, R.color.t_purple) { pickPdf { f, n -> lock(f, n) } },
                T(R.drawable.ic_lock_open, R.string.t_unlock, R.color.t_green) { pick(arrayOf("application/pdf")) { openEditor(it) } },
                T(R.drawable.ic_history, R.string.t_restore, R.color.t_green) { pick(arrayOf("image/*")) { PictureActivity.open(this, PictureActivity.RESTORE, it) } },
                T(R.drawable.ic_tune, R.string.t_enhance, R.color.t_orange) { startActivity(Intent(this, EnhanceActivity::class.java)) },
            ),
            R.string.sec_helpers to listOf(
                T(R.drawable.ic_summarize, R.string.tool_summary, R.color.t_blue) { pickPdf { f, n -> DocTools.summary(this, f, n) } },
                T(R.drawable.ic_print, R.string.act_print, R.color.t_green) { pick(arrayOf("application/pdf", "image/*")) { printUri(it) } },
                T(R.drawable.ic_settings, R.string.settings, R.color.t_purple) { startActivity(Intent(this, SettingsActivity::class.java)) },
            ),
        )
        val anchors = ArrayList<View>()
        for ((name, items) in sections) {
            val t = title(name)
            anchors += t
            col.addView(t)
            val g = grid()
            for (it in items) g.addView(tile(it.icon, it.label, it.tint, it.run))
            col.addView(card(g.apply { setPadding(dp(6f), dp(8f), dp(6f), dp(6f)) }))
            tabs.addTab(tabs.newTab().setText(name))
        }
        var fromTab = false
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                if (fromTab) return
                sv.smoothScrollTo(0, anchors[tab.position].top)
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) = onTabSelected(tab)
        })
        sv.setOnScrollChangeListener(NestedScrollView.OnScrollChangeListener { _, _, y, _, _ ->
            var idx = 0
            for (i in anchors.indices) if (anchors[i].top <= y + dp(40f)) idx = i
            if (!sv.canScrollVertically(1)) idx = anchors.size - 1
            if (tabs.selectedTabPosition != idx) { fromTab = true; tabs.getTabAt(idx)?.select(); fromTab = false }
        })
        return wrap
    }

    private fun editorAction(action: String) = pick(arrayOf("application/pdf")) { openEditor(it, action) }

    // ---------------------------------------------------------------- me
    private fun buildMe(): View {
        val (sv, col) = page()
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundResource(R.drawable.header_bg)
            setPadding(dp(18f), dp(24f), dp(18f), dp(22f))
        }
        head.addView(ImageView(this).apply { setImageResource(R.mipmap.ic_launcher) }, LinearLayout.LayoutParams(dp(72f), dp(72f)))
        head.addView(TextView(this).apply { text = nameAndVersion(context); setTextColor(Color.WHITE); textSize = 22f; setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(0, dp(8f), 0, 0) })
        head.addView(TextView(this).apply { setText(R.string.developed_by); setTextColor(Color.WHITE); textSize = 13f; setPadding(0, dp(6f), 0, 0) })
        col.addView(head)

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6f), 0, dp(6f)) }
        fun row(icon: Int, label: Int, run: () -> Unit) {
            list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18f), dp(14f), dp(18f), dp(14f))
                val tv = android.util.TypedValue()
                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                setBackgroundResource(tv.resourceId)
                setOnClickListener { run() }
                addView(ImageView(context).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(color(R.color.brand)) },
                    LinearLayout.LayoutParams(dp(24f), dp(24f)))
                addView(TextView(context).apply { setText(label); textSize = 15f; setPadding(dp(16f), 0, 0, 0) },
                    LinearLayout.LayoutParams(0, -2, 1f))
            })
        }
        row(R.drawable.ic_settings, R.string.settings) { startActivity(Intent(this, SettingsActivity::class.java)) }
        row(R.drawable.ic_folder_open, R.string.save_folder) { startActivity(Intent(this, SettingsActivity::class.java)) }
        row(R.drawable.ic_language, R.string.language) {
            MaterialAlertDialogBuilder(this).setTitle(R.string.language)
                .setItems(arrayOf("العربية", "English")) { _, w -> setLanguage(if (w == 0) "ar" else "en") }.show()
        }
        row(R.drawable.ic_share, R.string.share_app) { shareApp() }
        row(R.drawable.ic_info, R.string.about) { showAbout(this) }
        col.addView(card(list), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14f) })

        // suggestions and more programs: contact the developer
        val c = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(10f), 0, dp(6f)) }
        c.addView(TextView(this).apply {
            setText(R.string.contact_title); textSize = 16f; setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(18f), dp(4f), dp(18f), 0)
        })
        c.addView(TextView(this).apply { setText(R.string.contact_hint); textSize = 13f; alpha = 0.7f; setPadding(dp(18f), dp(2f), dp(18f), dp(4f)) })
        fun contactRow(icon: Int, label: Int, value: String, run: () -> Unit) {
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18f), dp(12f), dp(18f), dp(12f))
                val tv = android.util.TypedValue()
                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                setBackgroundResource(tv.resourceId)
                setOnClickListener { run() }
                addView(ImageView(context).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(color(R.color.brand)) },
                    LinearLayout.LayoutParams(dp(24f), dp(24f)))
                addView(TextView(context).apply { setText(label); textSize = 15f; setPadding(dp(16f), 0, 0, 0) },
                    LinearLayout.LayoutParams(0, -2, 1f))
                addView(TextView(context).apply { text = value; textSize = 14f; textDirection = View.TEXT_DIRECTION_LTR; setTextColor(color(R.color.brand)) })
            })
        }
        contactRow(R.drawable.ic_chat, R.string.contact_whatsapp, CONTACT_PHONE) { openWhatsApp() }
        contactRow(R.drawable.ic_mail, R.string.contact_email, CONTACT_EMAIL) { openEmail() }
        c.addView(TextView(this).apply {
            setText(R.string.contact_dua); textSize = 15f; gravity = Gravity.CENTER
            setTextColor(color(R.color.brand)); setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(18f), dp(12f), dp(18f), dp(10f))
        }, LinearLayout.LayoutParams(-1, -2))
        col.addView(card(c), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14f) })
        return sv
    }

    private fun openWhatsApp() {
        val uri = Uri.parse("https://wa.me/$CONTACT_WA")
        val i = Intent(Intent.ACTION_VIEW, uri)
        for (pkg in arrayOf("com.whatsapp", "com.whatsapp.w4b")) {
            try { startActivity(Intent(i).setPackage(pkg)); return } catch (_: Exception) {}
        }
        try { startActivity(i) } catch (_: Exception) { Toast.makeText(this, CONTACT_PHONE, Toast.LENGTH_LONG).show() }
    }

    private fun openEmail() {
        val i = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$CONTACT_EMAIL"))
            .putExtra(Intent.EXTRA_EMAIL, arrayOf(CONTACT_EMAIL))
            .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.contact_subject))
        try { startActivity(i) } catch (_: Exception) { Toast.makeText(this, CONTACT_EMAIL, Toast.LENGTH_LONG).show() }
    }

    private fun shareApp() {
        try {
            val apk = File(applicationInfo.sourceDir)
            val f = File(cacheDir, "share/BSM-scanner.apk").apply { parentFile?.mkdirs() }
            apk.copyTo(f, overwrite = true)
            FileUtil.shareFile(this, f, "application/vnd.android.package-archive")
        } catch (e: Exception) {
            Dialogs.message(this, R.string.error, e.message ?: e.toString())
        }
    }

    // ---------------------------------------------------------------- actions
    private fun openEditor(uri: Uri, action: String? = null, asPdf: Boolean = false) {
        if (action == null && !asPdf && OfficeEditActivity.canEdit(Office.kindOf(this, uri))) return OfficeEditActivity.open(this, uri)
        startActivity(Intent(this, EditorActivity::class.java).apply {
            putExtra(EditorActivity.EXTRA_URI, uri)
            if (action != null) putExtra(EditorActivity.EXTRA_ACTION, action)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        })
    }

    private fun openAnyFile() = pick(Office.OPEN_MIMES) { uri ->
        val kind = Office.kindOf(this, uri)
        if (kind == Office.Kind.PDF || OfficeEditActivity.canEdit(kind)) {
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            catch (_: Exception) {
                try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            }
        }
        openEditor(uri)
    }

    /** Pictures from the gallery go to the scan screen (crop, enhance, reorder, save as PDF or images). */
    private fun importImages() {
        onImages = { uris ->
            lifecycleScope.launch {
                val paths = withContext(Dispatchers.IO) {
                    val dir = File(cacheDir, "import").apply { mkdirs() }
                    uris.mapNotNull { u ->
                        try {
                            val f = File(dir, "img_${System.nanoTime()}.jpg")
                            contentResolver.openInputStream(u)?.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                            f.path.takeIf { f.length() > 0 }
                        } catch (_: Exception) { null }
                    }
                }
                if (paths.isNotEmpty()) startActivity(Intent(this@MainActivity, ScanReviewActivity::class.java)
                    .putStringArrayListExtra(ScanReviewActivity.EXTRA_IMAGES, ArrayList(paths)))
            }
        }
        try { pickImages.launch("image/*") } catch (_: Exception) {}
    }

    /**
     * Runs [work] (writes the result into the given file, reports progress) in the background,
     * then saves the result to the save folder as [fileName].
     */
    private fun runTool(msg: Int, fileName: String, mime: String, ext: String, work: (File, (Int, Int) -> Unit) -> Unit, after: ((File, Uri) -> Unit)? = null) {
        val dlg = DocTools.progress(this, msg)
        val label = dlg.findViewById<TextView>(android.R.id.message)
        lifecycleScope.launch {
            try {
                val out = File(cacheDir, "out_${System.nanoTime()}.$ext")
                val uri = withContext(Dispatchers.IO) {
                    work(out) { i, n -> runOnUiThread { label?.text = getString(msg) + "  " + (i + 1) + " / " + n } }
                    FileUtil.saveToPublic(this@MainActivity, out, fileName, mime)
                }
                dlg.dismiss()
                if (after != null) after(out, uri) else DocTools.savedDialog(this@MainActivity, uri, fileName, mime)
                if (after == null) out.delete()
            } catch (e: Throwable) {
                dlg.dismiss()
                android.util.Log.e("BSM", "tool failed", e)
                Dialogs.message(this@MainActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }

    private fun toPpt(f: File, n: String) = DocTools.convertPdf(this, f, n, "pptx")

    private fun longImage(f: File, n: String) =
        runTool(R.string.working, DocTools.baseName(n) + "_long.jpg", "image/jpeg", "jpg", { out, p -> PdfTools.longImage(this, f, out, p) })

    private fun toImages(f: File, n: String) {
        val dlg = DocTools.progress(this, R.string.working)
        val label = dlg.findViewById<TextView>(android.R.id.message)
        lifecycleScope.launch {
            try {
                val uris = withContext(Dispatchers.IO) {
                    PdfTools.toImages(this@MainActivity, f, DocTools.baseName(n)) { i, c -> runOnUiThread { label?.text = getString(R.string.working) + "  " + (i + 1) + " / " + c } }
                }
                dlg.dismiss()
                MaterialAlertDialogBuilder(this@MainActivity).setTitle(R.string.saved)
                    .setMessage(getString(R.string.images_saved, uris.size, FileUtil.savedWhere(this@MainActivity, true)))
                    .setPositiveButton(R.string.share) { _, _ ->
                        try {
                            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/jpeg")
                                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
                        } catch (_: Exception) {}
                    }
                    .setNegativeButton(R.string.close, null).show()
            } catch (e: Throwable) {
                dlg.dismiss()
                Dialogs.message(this@MainActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }

    private fun pageCount(f: File): Int = try { PdfSource(f).let { val n = it.pageCount; it.close(); n } } catch (_: Throwable) { 0 }

    private fun extract(f: File, n: String) {
        val count = pageCount(f)
        Dialogs.input(this, R.string.t_extract_q, if (count > 1) "1-${(count / 2).coerceAtLeast(1)}" else "1") { text ->
            val idx = parsePages(text, count)
            if (idx.isEmpty()) { Toast.makeText(this, R.string.bad_pages, Toast.LENGTH_LONG).show(); return@input }
            runTool(R.string.working, DocTools.baseName(n) + "_" + getString(R.string.pages_word) + ".pdf", "application/pdf", "pdf",
                { out, _ -> PdfTools.extractPages(f, idx, out) }) { out, uri -> afterPdf(out, uri, DocTools.baseName(n) + ".pdf") }
        }
        Toast.makeText(this, getString(R.string.t_extract_help, count), Toast.LENGTH_LONG).show()
    }

    /** "1-3, 5" -> [0, 1, 2, 4] (page numbers may be Arabic digits). */
    private fun parsePages(s: String, count: Int): List<Int> {
        val t = s.map { c -> if (c in '٠'..'٩') ('0' + (c - '٠')) else if (c in '۰'..'۹') ('0' + (c - '۰')) else c }.joinToString("")
            .replace('،', ',').replace('–', '-')
        val out = LinkedHashSet<Int>()
        for (part in t.split(',')) {
            val p = part.trim()
            if (p.isEmpty()) continue
            val ab = p.split('-').map { it.trim().toIntOrNull() }
            if (ab.size == 1 && ab[0] != null) out += ab[0]!! - 1
            else if (ab.size == 2 && ab[0] != null && ab[1] != null) {
                val a = ab[0]!!; val b = ab[1]!!
                for (i in (if (a <= b) a..b else b..a)) out += i - 1
            }
        }
        return out.filter { it in 0 until count }
    }

    private fun afterPdf(out: File, uri: Uri, name: String) {
        DocTools.savedDialog(this, uri, FileUtil.displayName(this, uri).ifBlank { name }, "application/pdf")
        out.delete()
    }

    private fun compress(f: File, n: String) {
        val levels = arrayOf(getString(R.string.c_low), getString(R.string.c_mid), getString(R.string.c_high))
        MaterialAlertDialogBuilder(this).setTitle(R.string.t_compress).setItems(levels) { _, level ->
            val before = f.length()
            runTool(R.string.compressing, DocTools.baseName(n) + "_" + getString(R.string.compressed_word) + ".pdf", "application/pdf", "pdf",
                { out, p -> PdfTools.compress(f, out, level, p) }) { out, uri ->
                val after = out.length()
                out.delete()
                val name = FileUtil.displayName(this, uri)
                MaterialAlertDialogBuilder(this).setTitle(R.string.saved)
                    .setMessage(getString(R.string.compressed_msg, size(before), size(after), name, FileUtil.savedWhere(this, false)))
                    .setPositiveButton(R.string.open) { _, _ -> openEditor(uri) }
                    .setNeutralButton(R.string.share) { _, _ -> FileUtil.shareUri(this, uri, "application/pdf") }
                    .setNegativeButton(R.string.close, null).show()
            }
        }.show()
    }

    private fun size(b: Long): String = if (b >= 1024 * 1024) String.format(java.util.Locale.US, "%.1f MB", b / 1048576f)
        else String.format(java.util.Locale.US, "%d KB", (b / 1024).coerceAtLeast(1))

    private fun lock(f: File, n: String) {
        val p1 = EditText(this).apply {
            hint = getString(R.string.password)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val p2 = EditText(this).apply {
            hint = getString(R.string.password_again)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24f), dp(8f), dp(24f), 0)
            addView(p1); addView(p2)
        }
        val d = MaterialAlertDialogBuilder(this).setTitle(R.string.t_lock).setMessage(R.string.lock_msg).setView(box)
            .setPositiveButton(R.string.t_lock, null).setNegativeButton(R.string.cancel, null).show()
        d.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val a = p1.text.toString()
            if (a.length < 4) { p1.error = getString(R.string.password_short); return@setOnClickListener }
            if (a != p2.text.toString()) { p2.error = getString(R.string.password_mismatch); return@setOnClickListener }
            d.dismiss()
            runTool(R.string.working, DocTools.baseName(n) + "_" + getString(R.string.locked_word) + ".pdf", "application/pdf", "pdf",
                { out, _ -> PdfTools.lock(f, out, a) })
        }
    }

    private fun watermark(f: File, n: String) {
        val et = EditText(this).apply { setText(Prefs.sp.getString("wm_text", getString(R.string.wm_default))); setSingleLine() }
        var col = Prefs.sp.getInt("wm_color", 0xFFB3121B.toInt())
        val swatch = Dialogs.swatch(this, col, 32f)
        val opacity = Slider(this).apply { valueFrom = 10f; valueTo = 80f; stepSize = 5f; value = 25f }
        val sizeS = Slider(this).apply { valueFrom = 50f; valueTo = 200f; stepSize = 10f; value = 100f }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24f), dp(8f), dp(24f), 0)
            addView(et)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10f), 0, 0)
                addView(TextView(context).apply { setText(R.string.color) }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(swatch, LinearLayout.LayoutParams(dp(32f), dp(32f)))
            })
            addView(TextView(context).apply { setText(R.string.opacity); setPadding(0, dp(10f), 0, 0) })
            addView(opacity)
            addView(TextView(context).apply { setText(R.string.size) })
            addView(sizeS)
        }
        swatch.setOnClickListener {
            Dialogs.pickColor(this, col, null) { c -> col = c; swatch.background?.let { (it as? GradientDrawable)?.setColor(c) }; swatch.invalidate() }
        }
        MaterialAlertDialogBuilder(this).setTitle(R.string.t_watermark).setView(box)
            .setPositiveButton(R.string.apply) { _, _ ->
                val text = et.text.toString().trim()
                if (text.isEmpty()) return@setPositiveButton
                Prefs.sp.edit().putString("wm_text", text).putInt("wm_color", col).apply()
                runTool(R.string.working, DocTools.baseName(n) + "_" + getString(R.string.wm_word) + ".pdf", "application/pdf", "pdf",
                    { out, p -> PdfTools.watermark(f, out, text, col, opacity.value / 100f, sizeS.value / 100f, p) })
            }
            .setNegativeButton(R.string.cancel, null).show()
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
        val pdfs = uris.filter { FileUtil.mime(this, it) == "application/pdf" || OfficeEditActivity.canEdit(Office.kindOf(this, it)) }
        if (uris.size == 1 && pdfs.size == 1) {
            openEditor(pdfs[0]); return
        }
        // several files or images: open the merge screen with them
        startActivity(Intent(this, MergeActivity::class.java).apply {
            putParcelableArrayListExtra(MergeActivity.EXTRA_URIS, ArrayList(uris))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }

    private fun setupDragAndDrop(root: View) {
        root.setOnDragListener { _, e ->
            when (e.action) {
                DragEvent.ACTION_DRAG_STARTED -> {
                    val d = e.clipDescription
                    d != null && (d.hasMimeType("application/pdf") || d.hasMimeType("application/vnd.openxmlformats-officedocument.*") || d.hasMimeType("image/*") || d.hasMimeType("*/*"))
                }
                DragEvent.ACTION_DRAG_ENTERED -> { dropHint.setBackgroundResource(R.drawable.drop_bg_active); true }
                DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> { dropHint.setBackgroundResource(R.drawable.drop_bg); true }
                DragEvent.ACTION_DROP -> {
                    dropHint.setBackgroundResource(R.drawable.drop_bg)
                    if (Build.VERSION.SDK_INT >= 24) requestDragAndDropPermissions(e)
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
    fun launchScanner(asDocument: Boolean) {
        startActivity(Intent(this, ScanReviewActivity::class.java)
            .putExtra(ScanReviewActivity.EXTRA_START_SCAN, true)
            .putExtra(ScanReviewActivity.EXTRA_AS_DOCUMENT, asDocument))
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
                    val f = withContext(Dispatchers.IO) {
                        if (OfficeEditActivity.canEdit(Office.kindOf(this@MainActivity, uri))) Office.toPdf(this@MainActivity, uri)
                        else FileUtil.copyToCache(this@MainActivity, uri, "print.pdf")
                    }
                    PdfOps.print(this@MainActivity, f, FileUtil.displayName(this@MainActivity, uri))
                }
            } catch (e: Throwable) {
                Dialogs.message(this@MainActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }
}

fun setLanguage(tag: String) {
    AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
}

fun versionName(c: android.content.Context): String =
    try { c.packageManager.getPackageInfo(c.packageName, 0).versionName.orEmpty() } catch (_: Exception) { "" }

/** The app's name with its version after it, e.g. "BSM scanner 2.2.90". */
fun nameAndVersion(c: android.content.Context): String = "${c.getString(R.string.app_name)} ${versionName(c)}".trim()

fun showAbout(act: Activity) {
    MaterialAlertDialogBuilder(act)
        .setIcon(R.mipmap.ic_launcher)
        .setTitle(R.string.app_name)
        .setMessage(act.getString(R.string.about_text, versionName(act)))
        .setPositiveButton(R.string.ok, null)
        .show()
}

/** Developer contact shown in the «أنا» tab. WhatsApp needs the country code (Yemen 967). */
const val CONTACT_PHONE = "774728689"
const val CONTACT_WA = "967774728689"
const val CONTACT_EMAIL = "bsmsoft8@gmail.com"
