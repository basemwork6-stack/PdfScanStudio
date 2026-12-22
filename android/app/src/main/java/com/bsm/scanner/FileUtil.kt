package com.bsm.scanner

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object FileUtil {
    const val FOLDER = "BSM Scanner"

    fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    fun displayName(ctx: Context, uri: Uri): String {
        if (uri.scheme == "file") return File(uri.path ?: "file.pdf").name
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val s = c.getString(0)
                    if (!s.isNullOrBlank()) return s
                }
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "document.pdf"
    }

    fun mime(ctx: Context, uri: Uri): String {
        val t = try { ctx.contentResolver.getType(uri) } catch (_: Exception) { null }
        if (t != null) return t
        val n = displayName(ctx, uri).lowercase()
        return when {
            n.endsWith(".pdf") -> "application/pdf"
            n.endsWith(".png") -> "image/png"
            n.endsWith(".jpg") || n.endsWith(".jpeg") -> "image/jpeg"
            n.endsWith(".webp") -> "image/webp"
            else -> "application/octet-stream"
        }
    }

    fun copyToCache(ctx: Context, uri: Uri, name: String): File {
        val f = File(ctx.cacheDir, name)
        ctx.contentResolver.openInputStream(uri)!!.use { inp -> f.outputStream().use { inp.copyTo(it) } }
        return f
    }

    fun tempFile(ctx: Context, prefix: String, ext: String): File =
        File(ctx.cacheDir, "${prefix}_${System.nanoTime()}.$ext")

    /** The user's default save folder, if one is set and still accessible. */
    fun saveFolderUri(ctx: Context): Uri? {
        val s = Prefs.saveFolder ?: return null
        val u = Uri.parse(s)
        val ok = ctx.contentResolver.persistedUriPermissions.any { it.uri == u && it.isWritePermission }
        return if (ok) u else null
    }

    /** Document Uri of the save folder itself (for starting file pickers there). */
    fun saveFolderDocUri(ctx: Context): Uri? = saveFolderUri(ctx)?.let {
        try { android.provider.DocumentsContract.buildDocumentUriUsingTree(it, android.provider.DocumentsContract.getTreeDocumentId(it)) }
        catch (_: Exception) { null }
    }

    /** Where saveToPublic puts files, for messages. */
    fun savedWhere(ctx: Context, image: Boolean): String =
        if (saveFolderUri(ctx) != null) saveFolderLabel(ctx)
        else ctx.getString(if (image) R.string.folder_pictures else R.string.folder_downloads)

    /** Human readable name of the save folder. */
    fun saveFolderLabel(ctx: Context): String {
        val u = saveFolderUri(ctx) ?: return ctx.getString(R.string.save_folder_default)
        return try {
            val id = android.provider.DocumentsContract.getTreeDocumentId(u)
            val path = id.substringAfter(':', id)
            val vol = id.substringBefore(':', "")
            when {
                path.isEmpty() -> ctx.getString(R.string.save_folder_root)
                vol == "primary" || vol.isEmpty() -> path
                else -> "$vol/$path"
            }
        } catch (_: Exception) { u.toString() }
    }

    /** False when the permission that Android 9 and older need for saving is missing. */
    fun canSave(ctx: Context): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q || saveFolderDocUri(ctx) != null ||
        androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED

    /** Saves a file into the user's chosen folder, else Downloads/BSM Scanner (or Pictures/BSM Scanner for images). Returns its Uri. */
    fun saveToPublic(ctx: Context, src: File, displayName: String, mime: String): Uri {
        saveFolderDocUri(ctx)?.let { parent ->
            try {
                val doc = android.provider.DocumentsContract.createDocument(ctx.contentResolver, parent, mime, displayName)
                if (doc != null) {
                    ctx.contentResolver.openOutputStream(doc, "wt")!!.use { out -> src.inputStream().use { it.copyTo(out) } }
                    return doc
                }
            } catch (e: Exception) {
                android.util.Log.e("BSM", "save to chosen folder failed, using Downloads", e)
            }
        }
        val isImage = mime.startsWith("image/")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    (if (isImage) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS) + "/" + FOLDER
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = if (isImage) MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val uri = ctx.contentResolver.insert(collection, values)!!
            ctx.contentResolver.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            ctx.contentResolver.update(uri, values, null, null)
            return uri
        } else {
            if (!canSave(ctx)) throw java.io.IOException(ctx.getString(R.string.storage_needed))
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(
                    if (isImage) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS
                ), FOLDER
            )
            dir.mkdirs()
            // an older file of the same name stays, as on newer Android
            var dst = File(dir, displayName); var n = 1
            while (dst.exists()) dst = File(dir, displayName.substringBeforeLast('.') + " (${n++})." + displayName.substringAfterLast('.'))
            src.copyTo(dst)
            return FileProvider.getUriForFile(ctx, ctx.packageName + ".files", dst)
        }
    }

    fun shareUri(ctx: Context, uri: Uri, mime: String) {
        val i = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(i, ctx.getString(R.string.share)))
    }

    fun shareFile(ctx: Context, f: File, mime: String) =
        shareUri(ctx, FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f), mime)

    /** Decodes an image with EXIF rotation applied, limiting the longest side to [maxSide]. */
    fun decodeImage(ctx: Context, uri: Uri, maxSide: Int = 4000): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            var sample = 1
            while (maxOf(opts.outWidth, opts.outHeight) / sample > maxSide) sample *= 2
            val o2 = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bmp = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o2) }
                ?: return null
            val rot = ctx.contentResolver.openInputStream(uri)?.use { exifRotation(it) } ?: 0
            if (rot == 0) bmp else {
                val m = Matrix().apply { postRotate(rot.toFloat()) }
                Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true).also { if (it != bmp) bmp.recycle() }
            }
        } catch (e: Throwable) {
            null
        }
    }

    private fun exifRotation(inp: InputStream): Int = try {
        when (ExifInterface(inp).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    } catch (_: Exception) {
        0
    }

    fun saveBitmap(bmp: Bitmap, f: File, png: Boolean = false, quality: Int = 92): File {
        f.outputStream().use {
            bmp.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, quality, it)
        }
        return f
    }
}
