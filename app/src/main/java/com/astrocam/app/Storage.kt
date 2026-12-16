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
 * or, when no folder was picked, to Pictures/AstroCam, Movies/AstroCam or Download/AstroCam.
 * Every finished file is also remembered in a small in-memory list so the PC link can offer it.
 */
object Storage {
    private const val PREFS = "astrocam"
    private const val KEY_TREE = "tree_uri"

    class Item(val id: Int, val name: String, val mime: String, val uri: Uri, val group: String, val time: Long)

    private val items = ArrayList<Item>()
    private var nextId = 1

    @Synchronized
    fun register(name: String, mime: String, uri: Uri, group: String) {
        items.add(Item(nextId++, name, mime, uri, group, System.currentTimeMillis()))
        if (items.size > 3000) items.removeAt(0)
    }

    @Synchronized fun items(): List<Item> = ArrayList(items)
    @Synchronized fun find(id: Int): Item? = items.firstOrNull { it.id == id }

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

    /** An open file being written in several pieces. Close `out`, then call finish(). */
    class OpenFile(val out: OutputStream, val displayName: String, val finish: () -> Unit)

    private var subKey: String? = null
    private var subDir: DocumentFile? = null

    @Synchronized
    private fun subFolder(tree: DocumentFile, treeKey: String, sub: String): DocumentFile {
        val key = "$treeKey|$sub"
        if (key == subKey && subDir != null) return subDir!!
        val d = tree.findFile(sub) ?: tree.createDirectory(sub) ?: throw IOException("Could not create folder $sub")
        subKey = key
        subDir = d
        return d
    }

    /** Opens an output stream for a new file (optionally inside a sub-folder). Caller must call finish() after closing. */
    fun open(ctx: Context, name: String, mime: String, sub: String? = null): OpenFile {
        val group = sub ?: ""
        val uri = treeUri(ctx)
        if (uri != null) {
            val tree = DocumentFile.fromTreeUri(ctx, uri)
            if (tree != null && tree.canWrite()) {
                val dir = if (sub == null) tree else subFolder(tree, uri.toString(), sub)
                val doc = dir.createFile(mime, name) ?: throw IOException("Could not create file in selected folder")
                val os = ctx.contentResolver.openOutputStream(doc.uri) ?: throw IOException("Could not open file")
                val shown = doc.name ?: name
                return OpenFile(os, shown) { register(shown, mime, doc.uri, group) }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val video = mime.startsWith("video")
            val image = mime.startsWith("image")
            val base = if (video) Environment.DIRECTORY_MOVIES else if (image) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, base + "/AstroCam" + (if (sub != null) "/$sub" else ""))
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else if (image) MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val item = ctx.contentResolver.insert(collection, values) ?: throw IOException("MediaStore insert failed")
            val os = ctx.contentResolver.openOutputStream(item) ?: throw IOException("Could not open file")
            return OpenFile(os, name) {
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                ctx.contentResolver.update(item, done, null, null)
                register(name, mime, item, group)
            }
        }
        val dir = File(ctx.getExternalFilesDir(null), "AstroCam" + (if (sub != null) "/$sub" else ""))
        dir.mkdirs()
        val f = File(dir, name)
        return OpenFile(FileOutputStream(f), name) { register(name, mime, Uri.fromFile(f), group) }
    }

    /** Convenience: write a whole file in one go. Returns the saved display name. */
    fun save(ctx: Context, name: String, mime: String, sink: Sink): String {
        val f = open(ctx, name, mime)
        f.out.use { sink.write(it) }
        f.finish()
        return f.displayName
    }
}
