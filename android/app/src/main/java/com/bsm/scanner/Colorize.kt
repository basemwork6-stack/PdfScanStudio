package com.bsm.scanner

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import kotlin.math.min

/**
 * Colours for black and white photographs, worked out on the phone. The model is "Real-Time User-Guided Image Colorization"
 * (Richard Zhang and others, BSD 2-clause licence, github.com/richzhang/colorization), its weights stored in 8 bits.
 * It is downloaded once, on first use.
 */
object Colorize {
    private const val SIDE = 256
    private const val BYTES = 34181739L
    private const val URL_MODEL = "https://raw.githubusercontent.com/basemwork6-stack/pdfscanstudio/3803b7212412c6ae9c782a369bd9eadefb853408/models/colorize-v1.onnx"

    private fun file(ctx: Context) = File(File(ctx.filesDir, "models").apply { mkdirs() }, "colorize-v1.onnx")
    fun ready(ctx: Context) = file(ctx).length() == BYTES

    /** Downloads the model; [progress] gets the bytes so far and in all. */
    fun download(ctx: Context, progress: (Long, Long) -> Unit, cancelled: () -> Boolean) {
        val dst = file(ctx); val part = File(dst.path + ".part")
        val conn = URL(URL_MODEL).openConnection() as HttpURLConnection
        conn.connectTimeout = 20000; conn.readTimeout = 30000
        try {
            if (conn.responseCode != 200) throw RuntimeException("HTTP ${conn.responseCode}")
            conn.inputStream.use { inp -> part.outputStream().use { out ->
                val buf = ByteArray(128 * 1024); var done = 0L
                while (true) {
                    if (cancelled()) throw InterruptedException()
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n; progress(done, BYTES)
                }
            } }
        } finally { conn.disconnect() }
        if (part.length() != BYTES || !part.renameTo(dst)) { part.delete(); throw RuntimeException("incomplete download") }
    }

    /** [b] with colours of the model; light and dark stay as they are. Call from a background thread. */
    fun run(ctx: Context, b: Bitmap): Bitmap {
        val small = Bitmap.createScaledBitmap(b, SIDE, SIDE, true)
        val sp = IntArray(SIDE * SIDE); small.getPixels(sp, 0, SIDE, 0, 0, SIDE, SIDE)
        val env = OrtEnvironment.getEnvironment()
        val ab = OrtSession.SessionOptions().use { o ->
            o.setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
            env.createSession(file(ctx).absolutePath, o).use { s ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(sp.size) { Restore.lightness(sp[it]) }), longArrayOf(1, 1, SIDE.toLong(), SIDE.toLong())).use { l ->
                    s.run(mapOf("l" to l)).use { r -> val f = (r.get(0) as OnnxTensor).floatBuffer; FloatArray(f.remaining()).also { f.get(it) } }
                }
            }
        }
        val w = b.width; val h = b.height; val n = SIDE * SIDE
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        for (y in 0 until h) {
            b.getPixels(row, 0, w, 0, y, w, 1)
            val fy = ((y + 0.5f) * SIDE / h - 0.5f).coerceIn(0f, SIDE - 1f); val iy = fy.toInt(); val ay = fy - iy; val jy = min(iy + 1, SIDE - 1)
            for (x in 0 until w) {
                val fx = ((x + 0.5f) * SIDE / w - 0.5f).coerceIn(0f, SIDE - 1f); val ix = fx.toInt(); val ax = fx - ix; val jx = min(ix + 1, SIDE - 1)
                fun at(o: Int) = (ab[o + iy * SIDE + ix] * (1 - ax) + ab[o + iy * SIDE + jx] * ax) * (1 - ay) + (ab[o + jy * SIDE + ix] * (1 - ax) + ab[o + jy * SIDE + jx] * ax) * ay
                row[x] = Restore.fromLab(Restore.lightness(row[x]), at(0), at(n))
            }
            out.setPixels(row, 0, w, 0, y, w, 1)
        }
        return out
    }
}
