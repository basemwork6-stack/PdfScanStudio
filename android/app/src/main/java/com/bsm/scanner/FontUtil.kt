package com.bsm.scanner

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.SystemFonts
import android.os.Build
import java.io.File

/** Lists the fonts available on the device (system fonts + fonts the user imported). */
object FontUtil {
    const val DEFAULT = "default"
    /** Built-in naskh font similar to the one Claude shows (BSM Naskh, from Noto Naskh Arabic, OFL). */
    const val CLAUDE = "claude"
    private var app: Context? = null
    fun init(ctx: Context) { app = ctx.applicationContext }
    private val cache = HashMap<String, Typeface>()

    data class FontEntry(val id: String, val name: String)

    fun list(ctx: Context): List<FontEntry> {
        val out = ArrayList<FontEntry>()
        out += FontEntry(CLAUDE, ctx.getString(R.string.font_claude))
        out += FontEntry(DEFAULT, ctx.getString(R.string.font_default))
        out += FontEntry("sans-serif", "Sans Serif")
        out += FontEntry("serif", "Serif")
        out += FontEntry("monospace", "Monospace")
        out += FontEntry("sans-serif-condensed", "Sans Condensed")
        // user imported fonts
        userDir(ctx).listFiles()?.sortedBy { it.name }?.forEach {
            out += FontEntry(it.absolutePath, "★ " + it.nameWithoutExtension)
        }
        val files = LinkedHashSet<String>()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                for (f in SystemFonts.getAvailableFonts()) {
                    val p = f.file?.absolutePath ?: continue
                    if (f.ttcIndex == 0) files += p
                }
            }
        } catch (_: Throwable) {
        }
        if (files.isEmpty()) {
            File("/system/fonts").listFiles()?.forEach {
                if (it.name.endsWith(".ttf", true) || it.name.endsWith(".otf", true)) files += it.absolutePath
            }
        }
        files.filter { !it.contains("Emoji", true) }
            .map { FontEntry(it, File(it).nameWithoutExtension) }
            .sortedBy { it.name.lowercase() }
            .forEach { out += it }
        return out
    }

    fun userDir(ctx: Context): File = File(ctx.filesDir, "fonts").apply { mkdirs() }

    fun displayName(ctx: Context, id: String): String = when {
        id == DEFAULT -> ctx.getString(R.string.font_default)
        id == CLAUDE -> ctx.getString(R.string.font_claude)
        id.startsWith("/") -> File(id).nameWithoutExtension
        else -> id
    }

    fun typeface(id: String, bold: Boolean = false): Typeface {
        if (id == CLAUDE) {
            val c = app
            val t = if (c != null) try {
                androidx.core.content.res.ResourcesCompat.getFont(c, if (bold) R.font.bsm_naskh_bold else R.font.bsm_naskh_regular)
            } catch (_: Throwable) { null } else null
            return t ?: Typeface.SERIF
        }
        val base = cache.getOrPut(id) {
            try {
                when {
                    id == DEFAULT -> Typeface.DEFAULT
                    id.startsWith("/") && File(id).exists() -> Typeface.createFromFile(id)
                    id.startsWith("/") -> Typeface.DEFAULT
                    else -> Typeface.create(id, Typeface.NORMAL)
                }
            } catch (_: Throwable) {
                Typeface.DEFAULT
            }
        }
        return if (bold) Typeface.create(base, Typeface.BOLD) else base
    }
}
