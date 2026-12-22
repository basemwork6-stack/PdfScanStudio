package com.bsm.scanner

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import androidx.preference.PreferenceManager

/** App settings (backed by the default SharedPreferences used by the settings screen). */
object Prefs {
    lateinit var sp: SharedPreferences
        private set

    fun init(ctx: Context) {
        sp = PreferenceManager.getDefaultSharedPreferences(ctx)
    }

    val theme: String get() = sp.getString("theme", "system") ?: "system"
    /** UI zoom in percent (85..130). */
    val uiScale: Int get() = sp.getString("ui_scale", "100")?.toIntOrNull() ?: 100
    var languageChosen: Boolean
        get() = sp.getBoolean("language_chosen", false)
        set(v) = sp.edit().putBoolean("language_chosen", v).apply()

    // scanning
    /** "document", "image" or "ask" */
    val scanDefault: String get() = sp.getString("scan_default", "document") ?: "document"
    val scanPageLimit: Int get() = sp.getString("scan_page_limit", "0")?.toIntOrNull() ?: 0
    val scanGallery: Boolean get() = sp.getBoolean("scan_gallery", true)
    /** "full", "filter", "base" */
    val scanMode: String get() = sp.getString("scan_mode", "full") ?: "full"
    /** Look of scanned pages: colour, grey, black and white, or the photo itself (see ScanPage). */
    var scanLook: Int
        get() = sp.getInt("scan_look", PaperScan.COLOR).coerceIn(ScanPage.ORIGINAL, PaperScan.BW)
        set(v) = sp.edit().putInt("scan_look", v).apply()
    val scanOpenAfter: Boolean get() = sp.getBoolean("scan_open_after", true)

    // text tool
    var defaultFont: String
        get() = sp.getString("default_font", FontUtil.CLAUDE) ?: FontUtil.CLAUDE
        set(v) = sp.edit().putString("default_font", v).apply()
    var defaultTextSize: Int
        get() = sp.getInt("default_text_size", 18)
        set(v) = sp.edit().putInt("default_text_size", v).apply()
    var defaultTextColor: Int
        get() = sp.getInt("default_text_color", Color.BLACK)
        set(v) = sp.edit().putInt("default_text_color", v).apply()

    /** Folder chosen by the user for saved files (SAF tree Uri), or null for Downloads/BSM Scanner. */
    var saveFolder: String?
        get() = sp.getString("save_folder", null)
        set(v) = sp.edit().putString("save_folder", v).apply()

    /** Use the Claude-style naskh font for the whole interface. */
    val uiClaudeFont: Boolean get() = sp.getBoolean("ui_claude_font", true)

    // AI
    val aiEnabled: Boolean get() = sp.getBoolean("ai_enabled", true)

    /** Quality of exported pages from the enhancer / image->pdf (JPEG quality). */
    val jpegQuality: Int get() = sp.getString("jpeg_quality", "92")?.toIntOrNull() ?: 92

    // recent files
    fun recent(): List<String> =
        (sp.getString("recent", "") ?: "").split('\n').filter { it.isNotBlank() }

    fun addRecent(uri: String) {
        val l = recent().toMutableList()
        l.remove(uri)
        l.add(0, uri)
        sp.edit().putString("recent", l.take(30).joinToString("\n")).apply()
    }

    fun removeRecent(uri: String) {
        sp.edit().putString("recent", recent().filter { it != uri }.joinToString("\n")).apply()
    }

    fun clearRecent() = sp.edit().remove("recent").apply()
}
