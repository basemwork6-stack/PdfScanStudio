package com.bsm.scanner

import android.content.Context
import java.io.File

/**
 * Test hook for the emulator: converts every PDF in a folder under /data/local/tmp with each mode
 * and writes the results (and a log) to the app's external files folder, where adb can pull them.
 */
object SelfTest {
    fun run(ctx: Context, dir: File) {
        val out = File(ctx.getExternalFilesDir(null), "selftest").apply { deleteRecursively(); mkdirs() }
        val log = StringBuilder()
        try { if (!Ocr.ready(ctx)) Ocr.download(ctx) {} ; log.append("ocr ready=${Ocr.ready(ctx)}\n") } catch (e: Throwable) { log.append("ocr download failed: $e\n") }
        val pdfs = dir.listFiles { f -> f.name.endsWith(".pdf") }?.sortedBy { it.name } ?: emptyList()
        for (pdf in pdfs) {
            val local = File(ctx.cacheDir, pdf.name).also { pdf.copyTo(it, true) }
            val base = pdf.nameWithoutExtension
            val modes = if (pdf.name.startsWith("scan")) listOf(Triple(PdfConvert.Kind.DOCX, false, "_flow.docx"), Triple(PdfConvert.Kind.XLSX, false, ".xlsx"))
            else listOf(
                Triple(PdfConvert.Kind.DOCX, true, "_exact.docx"), Triple(PdfConvert.Kind.DOCX, false, "_flow.docx"),
                Triple(PdfConvert.Kind.XLSX, false, ".xlsx"), Triple(PdfConvert.Kind.PPTX, true, ".pptx"))
            for ((kind, exact, suffix) in modes) {
                val t0 = System.currentTimeMillis()
                try {
                    val ok = PdfConvert.run(ctx, local, File(out, base + suffix), kind, exact)
                    log.append("$base$suffix ok=$ok ${System.currentTimeMillis() - t0} ms\n")
                    File(out, "log.txt").writeText(log.toString())
                } catch (e: Throwable) {
                    log.append("$base$suffix FAILED: ${android.util.Log.getStackTraceString(e)}\n")
                }
            }
            // what the extractor saw, for comparing with the desktop run
            try {
                com.tom_roush.pdfbox.pdmodel.PDDocument.load(local).use { doc ->
                    for (i in 0 until doc.numberOfPages) {
                        val p = PdfExtract.page(doc, i)
                        log.append("== $base page $i ${p.w}x${p.h} words=${p.words.size} rules=${p.rules.size} fills=${p.fills.size} pics=${p.pics.size}\n")
                        for (l in DocLayout.lines(p.words).take(60)) log.append("  [%.0f,%.0f-%.0f s%.1f %s] %s\n".format(l.y0, l.x0, l.x1, l.size, if (l.rtl) "R" else "L",
                            l.logical.joinToString(" ") { w -> w.text + (if (w.bold) "*" else "") + (if (w.color != 0) "#" + Integer.toHexString(w.color and 0xFFFFFF) else "") + "{" + w.font + "}" }))
                    }
                }
            } catch (e: Throwable) { log.append("dump failed: $e\n") }
        }
        File(out, "log.txt").writeText(log.toString())
        File(out, "DONE").writeText("1")
    }
}
