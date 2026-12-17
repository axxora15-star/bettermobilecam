package com.astrocam.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * .acraw = AstroCam raw video: DNG frames written one after another, then a JSON index,
 * then 8 bytes (index length) and the magic "ACRAW001". Splitting it back into DNGs is just slicing.
 */
object Acraw {
    class Frame(val name: String, val off: Long, val len: Long)

    private const val MAGIC = "ACRAW001"

    fun footer(idx: JSONArray): ByteArray {
        val js = JSONObject().put("v", 1).put("frames", idx).toString().toByteArray(Charsets.UTF_8)
        val bb = ByteBuffer.allocate(js.size + 16)
        bb.put(js)
        bb.putLong(js.size.toLong())
        bb.put(MAGIC.toByteArray(Charsets.US_ASCII))
        return bb.array()
    }

    private fun readAt(ch: FileChannel, pos: Long, n: Int): ByteArray {
        val bb = ByteBuffer.allocate(n)
        var p = pos
        while (bb.hasRemaining()) {
            val r = ch.read(bb, p)
            if (r < 0) throw IOException("Unexpected end of file")
            p += r
        }
        return bb.array()
    }

    fun read(ch: FileChannel): List<Frame> {
        val size = ch.size()
        if (size < 16) throw IOException("Not an .acraw file")
        val tail = readAt(ch, size - 16, 16)
        if (String(tail, 8, 8, Charsets.US_ASCII) != MAGIC) throw IOException("Not an .acraw file (or recording was not finished)")
        val len = ByteBuffer.wrap(tail, 0, 8).long
        if (len <= 0 || len > size - 16) throw IOException("Corrupt index")
        val js = JSONObject(String(readAt(ch, size - 16 - len, len.toInt()), Charsets.UTF_8))
        val arr = js.getJSONArray("frames")
        val out = ArrayList<Frame>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(Frame(o.getString("name"), o.getLong("off"), o.getLong("len")))
        }
        return out
    }

    fun copy(ch: FileChannel, f: Frame, out: OutputStream) {
        val buf = ByteBuffer.allocate(64 * 1024)
        var p = f.off
        var left = f.len
        while (left > 0) {
            buf.clear()
            buf.limit(minOf(buf.capacity().toLong(), left).toInt())
            val r = ch.read(buf, p)
            if (r <= 0) throw IOException("Unexpected end of file")
            out.write(buf.array(), 0, r)
            p += r
            left -= r
        }
    }

    private fun displayName(ctx: Context, uri: Uri): String {
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getString(0)
                    if (!n.isNullOrBlank()) return n
                }
            }
        } catch (_: Exception) { }
        return "acraw"
    }

    /**
     * Splits an .acraw into DNG files inside a folder the person chose just now
     * (a sub-folder named after the .acraw is created). progress(done, total) is called after every frame.
     */
    fun extractTo(ctx: Context, src: Uri, destTree: Uri, progress: (Int, Int) -> Unit): String {
        val root = DocumentFile.fromTreeUri(ctx, destTree) ?: throw IOException("Cannot open the chosen folder")
        if (!root.canWrite()) throw IOException("The chosen folder is not writable")
        val base = displayName(ctx, src).removeSuffix(".acraw").removeSuffix(".ACRAW").ifBlank { "acraw" }
        val sub = root.findFile(base)?.takeIf { it.isDirectory } ?: root.createDirectory(base)
            ?: throw IOException("Could not create the folder $base")
        val pfd = ctx.contentResolver.openFileDescriptor(src, "r") ?: throw IOException("Cannot open the file")
        var count = 0
        try {
            FileInputStream(pfd.fileDescriptor).use { fis ->
                val ch = fis.channel
                val frames = read(ch)
                progress(0, frames.size)
                for (f in frames) {
                    sub.findFile(f.name)?.delete()
                    val doc = sub.createFile("image/x-adobe-dng", f.name) ?: throw IOException("Could not create " + f.name)
                    val os = ctx.contentResolver.openOutputStream(doc.uri) ?: throw IOException("Could not write " + f.name)
                    os.use { copy(ch, f, it) }
                    count++
                    progress(count, frames.size)
                }
            }
        } finally {
            pfd.close()
        }
        return "Extracted " + count + " DNG files into " + (root.name ?: "the folder") + "/" + base
    }
}

/**
 * Tiny HTTP server so the PC app can list and pull files. It listens on the phone's loopback address ONLY,
 * so it is reachable through the USB cable (adb forward) and NOT over Wi-Fi. Also protected by a PIN.
 */
class LinkServer(private val ctx: Context) {
    val port = 8765
    @Volatile var liveSource: ((Int, Double) -> ByteArray?)? = null
    @Volatile var pin = ""
        private set
    @Volatile private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val frameCache = HashMap<Int, List<Acraw.Frame>>()
    val running: Boolean get() = server != null

    fun start(): Boolean {
        if (server != null) return true
        return try {
            pin = (1000 + SecureRandom().nextInt(9000)).toString()
            val ss = ServerSocket(port, 20, InetAddress.getByName("127.0.0.1"))
            server = ss
            Thread {
                while (true) {
                    val c = try { ss.accept() } catch (e: Exception) { break }
                    pool.execute { handle(c) }
                }
            }.start()
            true
        } catch (e: Exception) {
            server = null
            false
        }
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) { }
        server = null
    }

    private fun head(out: OutputStream, code: Int, mime: String, len: Long, name: String? = null) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(if (code == 200) " OK" else " ERR").append("\r\n")
        sb.append("Content-Type: ").append(mime).append("\r\n")
        if (len >= 0) sb.append("Content-Length: ").append(len).append("\r\n")
        if (name != null) sb.append("Content-Disposition: attachment; filename=\"").append(name).append("\"\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\nAccess-Control-Allow-Private-Network: true\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun json(out: OutputStream, code: Int, body: String) {
        val b = body.toByteArray(Charsets.UTF_8)
        head(out, code, "application/json", b.size.toLong())
        out.write(b)
    }

    private fun query(q: String): Map<String, String> {
        val m = HashMap<String, String>()
        for (kv in q.split("&")) {
            if (kv.isEmpty()) continue
            val i = kv.indexOf('=')
            if (i > 0) m[Uri.decode(kv.substring(0, i))] = Uri.decode(kv.substring(i + 1))
        }
        return m
    }

    private fun framesOf(it: Storage.Item): List<Acraw.Frame>? {
        if (!it.name.endsWith(".acraw")) return null
        synchronized(frameCache) { frameCache[it.id]?.let { c -> return c } }
        return try {
            val pfd = ctx.contentResolver.openFileDescriptor(it.uri, "r") ?: return null
            pfd.use { p ->
                FileInputStream(p.fileDescriptor).use { fis ->
                    val f = Acraw.read(fis.channel)
                    synchronized(frameCache) { frameCache[it.id] = f }
                    f
                }
            }
        } catch (e: Exception) { null }
    }

    private fun handle(c: Socket) {
        try {
            c.use {
                c.soTimeout = 15000
                val rd = c.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val line = rd.readLine() ?: return
                while (true) {
                    val h = rd.readLine()
                    if (h == null || h.isEmpty()) break
                }
                c.soTimeout = 0
                val out = BufferedOutputStream(c.getOutputStream(), 64 * 1024)
                val parts = line.split(" ")
                if (parts.size < 2) return
                val target = parts[1]
                val path = target.substringBefore("?")
                val q = query(target.substringAfter("?", ""))
                if (parts[0] == "OPTIONS") {
                    head(out, 200, "text/plain", 0)
                    out.flush()
                    return
                }
                if (q["pin"] != pin) {
                    json(out, 401, "{\"error\":\"bad pin\"}")
                    out.flush()
                    return
                }
                when (path) {
                    "/ping" -> json(out, 200, "{\"app\":\"AstroCam\"}")
                    "/live" -> {
                        val data = liveSource?.invoke(q["after"]?.toIntOrNull() ?: 0, q["exp"]?.toDoubleOrNull() ?: 0.5)
                        if (data == null) {
                            head(out, 204, "application/octet-stream", 0)
                        } else {
                            head(out, 200, "application/octet-stream", data.size.toLong())
                            out.write(data)
                        }
                    }
                    "/list" -> {
                        val arr = JSONArray()
                        for (it in Storage.items()) {
                            val o = JSONObject().put("id", it.id).put("name", it.name).put("mime", it.mime)
                                .put("group", it.group).put("time", it.time)
                            try {
                                ctx.contentResolver.openFileDescriptor(it.uri, "r")?.use { p -> o.put("size", p.statSize) }
                            } catch (_: Exception) { }
                            val fr = framesOf(it)
                            if (fr != null) {
                                val names = JSONArray()
                                for (f in fr) names.put(f.name)
                                o.put("frames", names)
                            }
                            arr.put(o)
                        }
                        json(out, 200, arr.toString())
                    }
                    "/file" -> {
                        val item = Storage.find(q["id"]?.toIntOrNull() ?: -1)
                        if (item == null) {
                            json(out, 404, "{\"error\":\"not found\"}")
                        } else {
                            val pfd = ctx.contentResolver.openFileDescriptor(item.uri, "r")
                            if (pfd == null) {
                                json(out, 404, "{\"error\":\"cannot open\"}")
                            } else {
                                pfd.use { p ->
                                    head(out, 200, "application/octet-stream", p.statSize, item.name)
                                    FileInputStream(p.fileDescriptor).use { it.copyTo(out, 64 * 1024) }
                                }
                            }
                        }
                    }
                    "/dng" -> {
                        val item = Storage.find(q["id"]?.toIntOrNull() ?: -1)
                        val fr = if (item != null) framesOf(item) else null
                        val n = q["n"]?.toIntOrNull() ?: -1
                        if (item == null || fr == null || n < 0 || n >= fr.size) {
                            json(out, 404, "{\"error\":\"no such frame\"}")
                        } else {
                            val pfd = ctx.contentResolver.openFileDescriptor(item.uri, "r")!!
                            pfd.use { p ->
                                FileInputStream(p.fileDescriptor).use { fis ->
                                    head(out, 200, "image/x-adobe-dng", fr[n].len, fr[n].name)
                                    Acraw.copy(fis.channel, fr[n], out)
                                }
                            }
                        }
                    }
                    else -> json(out, 404, "{\"error\":\"unknown\"}")
                }
                out.flush()
            }
        } catch (e: Exception) {
            // client went away; nothing to do
        }
    }
}
