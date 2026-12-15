package com.astrocam.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Saves files either to the folder the user picked (Storage Access Framework)
 * or, when no folder was picked, to Pictures/AstroCam or Movies/AstroCam.
 */
object Storage {
    private const val PREFS = "astrocam"
    private const val KEY_TREE = "tree_uri"

    fun saveTreeUri(ctx: Context, uri: Uri) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_TREE, uri.toString()).apply()
    }

    private fun treeUri(ctx: Context): Uri? {
        val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TREE, null) ?: return null
        return Uri.parse(s)
    }

    /** Name of the saved folder, or null if none is set / permission was lost. */
    fun folderName(ctx: Context): String? {
        val uri = treeUri(ctx) ?: return null
        val doc = DocumentFile.fromTreeUri(ctx, uri) ?: return null
        return if (doc.exists() && doc.canWrite()) (doc.name ?: "Selected folder") else null
    }

    interface Sink {
        fun write(out: OutputStream)
    }

    /** An open file being written in several pieces (used for big videos from the browser engine). */
    class OpenFile(val out: OutputStream, val displayName: String, val finish: () -> Unit)

    /** Opens an output stream for a new file. Caller must call finish() after closing. */
    fun open(ctx: Context, name: String, mime: String): OpenFile {
        val isVideo = mime.startsWith("video")
        val uri = treeUri(ctx)
        if (uri != null) {
            val tree = DocumentFile.fromTreeUri(ctx, uri)
            if (tree != null && tree.canWrite()) {
                val doc = tree.createFile(mime, name) ?: throw IOException("Could not create file in selected folder")
                val os = ctx.contentResolver.openOutputStream(doc.uri) ?: throw IOException("Could not open file")
                return OpenFile(os, doc.name ?: name) { }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    if (isVideo) Environment.DIRECTORY_MOVIES + "/AstroCam" else Environment.DIRECTORY_PICTURES + "/AstroCam"
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val item = ctx.contentResolver.insert(collection, values) ?: throw IOException("MediaStore insert failed")
            val os = ctx.contentResolver.openOutputStream(item) ?: throw IOException("Could not open file")
            return OpenFile(os, name) {
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                ctx.contentResolver.update(item, done, null, null)
            }
        }
        val dir = File(ctx.getExternalFilesDir(null), "AstroCam")
        dir.mkdirs()
        return OpenFile(FileOutputStream(File(dir, name)), name) { }
    }

    /** Convenience: write a whole file in one go. Returns the saved display name. */
    fun save(ctx: Context, name: String, mime: String, sink: Sink): String {
        val f = open(ctx, name, mime)
        try {
            f.out.use { sink.write(it) }
        } catch (e: Exception) {
            throw e
        }
        f.finish()
        return f.displayName
    }
}
