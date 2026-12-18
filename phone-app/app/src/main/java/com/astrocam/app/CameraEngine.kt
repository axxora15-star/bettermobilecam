package com.astrocam.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.os.Build
import android.util.Rational
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Base64
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.IOException
import java.util.concurrent.Executors
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Camera2 night-sky engine.
 *
 *  - live preview (small YUV stream, sent to the web UI as JPEG)
 *  - long exposure: the sensor shutter is driven manually (as long as the hardware allows,
 *    capped per sub-frame), sub-frames are stacked (mean / lighten) in memory
 *  - every exposure has a watchdog + cancel, so the UI can never hang waiting for a frame
 */
class CameraEngine(private val ctx: Context, private val cb: Callbacks) {

    interface Callbacks {
        fun onReady(info: JSONObject)
        fun onError(msg: String)
        /** capture = true when this frame was taken DURING a RAW exposure (shows the real exposure). */
        fun onPreview(b64: String, capture: Boolean)
        fun onExposureStart(totalSec: Double, subSec: Double, n: Int)
        fun onSubFrameInfo(realExpSec: Double, iso: Int, idx: Int, total: Int)
        fun onProgress(b64: String, pct: Int, idx: Int, total: Int)
        fun onExposureDone(frameCount: Int, w: Int, h: Int)
        fun onCancelled()
    }

    companion object {
        /** The idle live preview is locked to this exposure (seconds) so it is bright, steady and the same every time. */
        const val PREVIEW_EXP_SEC = 0.4
    }

    private val thread = HandlerThread("astro-cam").also { it.start() }
    private val handler = Handler(thread.looper)

    // ---- user parameters (written from the JS thread, read on the camera thread) ----
    @Volatile private var pExpSec = 5.0
    @Volatile private var pIso = 1600
    @Volatile private var pFocus = 0.0
    @Volatile private var pMode = "astro_linear"
    @Volatile private var pBlack = 4.0
    @Volatile private var pStretch = 1.4
    /** Crop rectangle as drawn on the displayed image, 0..1: [left, top, right, bottom]. */
    @Volatile private var pCrop = floatArrayOf(0f, 0f, 1f, 1f)
    /** Pixel crop on the sensor frame [x, y, w, h] used by the exposure that is running (null = whole frame). */
    @Volatile private var activeCrop: IntArray? = null
    private var cX = 0
    private var cY = 0
    private var cW = 0
    private var cH = 0
    private var cropWarned = false

    // ---- camera objects (camera thread only) ----
    private var gen = 0
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewReader: ImageReader? = null
    private var stillReader: ImageReader? = null
    private var chars: CameraCharacteristics? = null
    private var rotation = 90
    private var sw = 0
    private var sh = 0
    private var manual = false
    private var expMinNs = 1_000_000L
    private var expMaxNs = 1_000_000_000L
    private var isoMin = 100
    private var isoMax = 3200
    private var minFocusDiopter = 0f
    private var maxFrameDurNs = Long.MAX_VALUE
    private var nrHighQuality = false
    private var lastPreviewMs = 0L
    private var prevBuf = IntArray(0)

    // ---- exposure state (camera thread only) ----
    private var capturing = false
    private var cancelled = false
    private var expToken = 0
    private var frameIdx = 0
    private var submitted = 0
    private var planN = 1
    private var planSub = 1.0
    private var planTotal = 1.0
    private var planTrails = false
    private var planBlack = 4f
    private var planGain = 1f
    private var finishedCb: ((Boolean) -> Unit)? = null
    private var frameBuf: IntArray? = null
    private var acc: Acc? = null
    private val pool = ArrayList<Acc>()
    /** Heavy work (final stack, JPEG/DNG writing) runs here so the camera thread can keep the sensor busy. */
    private val worker = Executors.newSingleThreadExecutor()

    private class Acc(val n: Int, val trails: Boolean) {
        val sr = if (trails) null else IntArray(n)
        val sg = if (trails) null else IntArray(n)
        val sb = if (trails) null else IntArray(n)
        val mr = if (trails) ByteArray(n) else null
        val mg = if (trails) ByteArray(n) else null
        val mb = if (trails) ByteArray(n) else null
        var blk = 0f
        var gain = 1f
        var count = 0
        var cw = 0
        var ch = 0
        var ox = 0
        var oy = 0
        fun clear() {
            sr?.fill(0); sg?.fill(0); sb?.fill(0)
            mr?.fill(0); mg?.fill(0); mb?.fill(0)
        }
    }

    // ---- RAW ----
    @Volatile private var pRaw = "off"            // off | dng | acraw
    private var rawSupported = false
    private var rawReader: ImageReader? = null
    private var rawSize: Size? = null
    private var lastFront = false
    private var rawInFlight = 0
    private val rawImgs = HashMap<Long, Image>()
    private val rawRes = HashMap<Long, TotalCaptureResult>()
    @Volatile private var rawSink: RawSink? = null
    @Volatile var rawVideo = false
        private set
    @Volatile var latestRawName: String? = null

    @Volatile private var latest: Bitmap? = null

    // ---- live feed for PC stacking: frames are only copied while the PC keeps asking ----
    private val liveLock = Object()
    private var liveData: ByteArray? = null
    private var liveSeq = 0
    @Volatile private var liveUntil = 0L
    @Volatile private var liveExpSec = 0.0
    @Volatile private var liveRawOn = false
    @Volatile private var liveRawFailed = false

    // The sensor usually cannot expose as long as the slider asks for. A long live exposure is therefore built
    // from liveSubN equal, shorter camera frames that are averaged into the one frame sent to the PC.
    @Volatile private var liveSubSec = 0.0
    @Volatile private var liveSubN = 1
    private var liveOldSubNs = 0L
    private var liveDrop = 0
    private var liveAcc: IntArray? = null
    private var liveAccCount = 0
    private var liveAccNs = 0L
    private val liveExpByTs = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    /** What exposure each live frame really got (from the camera's own result), keyed by frame timestamp. */
    private val liveCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            val ex = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
            liveExpByTs[ts] = ex
            if (liveExpByTs.size > 32) liveExpByTs.keys.sorted().take(16).forEach { liveExpByTs.remove(it) }
        }
    }

    /** Works out the sub-exposure length and count for the requested live exposure. Runs on the camera thread. */
    private fun planLive() {
        val e = liveExpSec
        var n = 1
        var sub = 0.0
        if (manual && e > 0.0) {
            val lo = expMinNs / 1e9
            val hi = max(lo, expMaxNs / 1e9)
            val cap = min(hi, 10.0)
            n = ceil(e / cap - 1e-6).toInt().coerceIn(1, 64)
            sub = (e / n).coerceIn(lo, hi)
        }
        if (n != liveSubN || abs(sub - liveSubSec) > 1e-9) {
            liveOldSubNs = (liveSubSec * 1e9).toLong()
            liveDrop = 4                     // the camera pipeline still holds a few frames of the old setting
            liveSubN = n
            liveSubSec = sub
            liveAcc = null
            liveAccCount = 0
            liveAccNs = 0L
        }
    }

    /** Exposure of this frame in ns (0 = unknown / automatic), or -1 for a leftover frame of the previous setting. */
    private fun liveFrameNs(ts: Long): Long {
        if (!manual || liveSubSec <= 0.0) return 0L
        val sub = (liveSubSec * 1e9).toLong()
        val ex = liveExpByTs[ts] ?: return sub
        if (liveDrop > 0 && liveOldSubNs > 0 && abs(ex - liveOldSubNs) < liveOldSubNs / 10 && abs(ex - sub) > sub / 10) {
            liveDrop--
            return -1L
        }
        return ex
    }

    /** Called from a link server thread. Waits for a frame newer than `after`; null if none arrives. */
    fun liveFrame(after: Int, expSec: Double): ByteArray? {
        val e = expSec.coerceIn(0.0005, 120.0)   // 1/2000 s up to 2 minutes (long ones are built from shorter camera frames)
        liveUntil = SystemClock.elapsedRealtime() + 6000 + (e * 2000).toLong()   // long exposures must not end the session
        if (!liveRawOn && !liveRawFailed) handler.post {
            if (!liveRawOn && rawSupported && device != null && !capturing && !videoRec) {
                liveRawOn = true
                synchronized(liveLock) { liveData = null }
                if (pRaw == "off") openInternal(lastFront) else startPreview()
            }
        }
        if (e != liveExpSec) {
            liveExpSec = e
            handler.post { if (!capturing) startPreview() }
        }
        synchronized(liveLock) {
            val end = SystemClock.elapsedRealtime() + 8000 + (e * 1500).toLong()
            while (liveSeq == after || liveData == null) {
                val left = end - SystemClock.elapsedRealtime()
                if (left <= 0) return null
                liveLock.wait(left)
            }
            return liveData
        }
    }

    /** Header "ACL2", seq, width, height, rotation, format (0 = I420, 1 = 16-bit RGB), exposure in ms. */
    private fun liveBuffer(w: Int, h: Int, format: Int, bytes: Int, ms: Int): ByteBuffer {
        val out = ByteBuffer.allocate(28 + bytes)
        out.putInt(0x41434C32).putInt(liveSeq + 1).putInt(w).putInt(h).putInt(rotation).putInt(format).putInt(ms)
        return out
    }

    private fun publishLive(img: Image) {
        val exNs = liveFrameNs(img.timestamp)
        if (exNs < 0) return
        val w = img.width
        val h = img.height
        val size = w * h + 2 * (w / 2) * (h / 2)
        val target = (liveExpSec * 1e9).toLong()
        val single = exNs == 0L || (liveAccCount == 0 && exNs >= target * 97 / 100)
        val acc = if (single) null else (liveAcc?.takeIf { it.size == size } ?: IntArray(size).also { liveAcc = it; liveAccCount = 0; liveAccNs = 0L })
        val out = if (single) liveBuffer(w, h, 0, size, (exNs / 1_000_000L).toInt()) else null
        var k = 0
        for (i in 0 until 3) {
            val p = img.planes[i]
            val b = p.buffer
            val pw = if (i == 0) w else w / 2
            val ph = if (i == 0) h else h / 2
            for (y in 0 until ph) for (x in 0 until pw) {
                val v = b.get(y * p.rowStride + x * p.pixelStride)
                if (acc != null) acc[k++] += v.toInt() and 0xFF else out!!.put(v)
            }
        }
        val data: ByteArray
        if (acc != null) {
            liveAccCount++
            liveAccNs += exNs
            if (liveAccNs < target * 97 / 100 && liveAccCount < 64) return
            val o = liveBuffer(w, h, 0, size, (liveAccNs / 1_000_000L).toInt())
            for (i in 0 until size) o.put((acc[i] / liveAccCount).toByte())
            acc.fill(0)
            liveAccCount = 0
            liveAccNs = 0L
            data = o.array()
        } else data = out!!.array()
        synchronized(liveLock) {
            liveData = data
            liveSeq++
            liveLock.notifyAll()
        }
    }

    /** Linear sensor data: each 2x2 Bayer cell becomes one RGB pixel (binned further on very large sensors). */
    private fun publishRaw(reader: ImageReader) {
        val img = try { reader.acquireLatestImage() } catch (e: Exception) { null } ?: return
        try {
            val exNs = liveFrameNs(img.timestamp)
            if (exNs < 0) return
            val c = chars ?: return
            val plane = img.planes[0]
            val src = plane.buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
            val stride = plane.rowStride / 2
            val n = max(1, (img.width / 2 + 2099) / 2100)
            val ow = img.width / 2 / n
            val oh = img.height / 2 / n
            val map = when (c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
                1 -> intArrayOf(1, 0, 2, 1)
                2 -> intArrayOf(1, 2, 0, 1)
                3 -> intArrayOf(2, 1, 1, 0)
                else -> intArrayOf(0, 1, 1, 2)
            }
            val bl = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
            val black = if (bl == null) 0f else (bl.getOffsetForIndex(0, 0) + bl.getOffsetForIndex(1, 0) + bl.getOffsetForIndex(0, 1) + bl.getOffsetForIndex(1, 1)) / 4f
            val white = (c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
            val target = (liveExpSec * 1e9).toLong()
            val single = exNs == 0L || (liveAccCount == 0 && exNs >= target * 97 / 100)
            val total = ow * oh * 3
            val acc = if (single) null else (liveAcc?.takeIf { it.size == total } ?: IntArray(total).also { liveAcc = it; liveAccCount = 0; liveAccNs = 0L })
            val out = if (single) liveBuffer(ow, oh, 1, ow * oh * 6, (exNs / 1_000_000L).toInt()) else null
            out?.order(ByteOrder.LITTLE_ENDIAN)
            val row = Array(2) { ShortArray(img.width) }
            val sum = IntArray(ow * 3)
            for (y in 0 until oh) {
                sum.fill(0)
                for (k in 0 until n) {
                    for (j in 0 until 2) {
                        src.position(((y * n + k) * 2 + j) * stride)
                        src.get(row[j], 0, img.width)
                    }
                    for (x in 0 until ow) for (m in 0 until n) for (q in 0 until 4) {
                        sum[x * 3 + map[q]] += row[q / 2][(x * n + m) * 2 + q % 2].toInt() and 0xFFFF
                    }
                }
                for (i in 0 until ow * 3) {
                    val count = if (i % 3 == 1) 2 * n * n else n * n
                    val v = ((sum[i].toFloat() / count - black) / (white - black) * 64000f + 1000f).toInt().coerceIn(0, 65535)   // pedestal keeps noise unclipped
                    if (acc != null) acc[y * ow * 3 + i] += v else out!!.putShort(v.toShort())
                }
            }
            val data: ByteArray
            if (acc != null) {
                liveAccCount++
                liveAccNs += exNs
                if (liveAccNs < target * 97 / 100 && liveAccCount < 64) return
                val o = liveBuffer(ow, oh, 1, ow * oh * 6, (liveAccNs / 1_000_000L).toInt())
                o.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until total) o.putShort((acc[i] / liveAccCount).toShort())
                acc.fill(0)
                liveAccCount = 0
                liveAccNs = 0L
                data = o.array()
            } else data = out!!.array()
            synchronized(liveLock) {
                liveData = data
                liveSeq++
                liveLock.notifyAll()
            }
        } catch (e: Throwable) {
            // skip a bad or too large frame
        } finally {
            img.close()
        }
    }

    // ---- video (time-lapse of exposures) ----
    private val frameDir = File(ctx.cacheDir, "frames")
    @Volatile var videoRec = false
        private set
    private var videoCount = 0

    private val timeoutRunnable = Runnable {
        failExposure("Exposure timed out - the camera returned no frame. Try a shorter exposure, or switch to Single Raw Shutter.")
    }

    // =====================================================================================
    // public API (safe to call from any thread)
    // =====================================================================================

    fun updateParams(expSec: Double, iso: Int, focus: Double, mode: String, black: Double, stretch: Double) {
        pExpSec = expSec
        val isoChanged = pIso != iso
        pIso = iso
        val focusChanged = abs(pFocus - focus) > 0.0001
        pFocus = focus
        pMode = mode
        pBlack = black
        pStretch = stretch
        // the exposure no longer changes the idle preview (it is locked to 0.4 s); focus and ISO still do
        if (focusChanged || isoChanged) handler.post { if (!capturing) startPreview() }
    }

    /** Region to record, drawn on the displayed (rotated) image in 0..1 units. 0,0,1,1 = whole frame. */
    fun setCrop(u0: Float, v0: Float, u1: Float, v1: Float) {
        pCrop = floatArrayOf(u0, v0, u1, v1)
    }

    fun start(front: Boolean) {
        handler.post { openInternal(front) }
    }

    fun stop() {
        handler.post { closeInternal() }
    }

    fun shutdown() {
        handler.post {
            closeInternal()
            thread.quitSafely()
        }
    }

    fun capturePhoto() {
        handler.post { startExposureInternal(null) }
    }

    fun cancelExposure() {
        handler.post { cancelInternal() }
    }

    fun writeLatestJpeg(out: OutputStream): Boolean {
        val b = latest ?: return false
        return b.compress(Bitmap.CompressFormat.JPEG, 95, out)
    }

    fun setRawFormat(f: String) {
        val m = if (f == "dng" || f == "acraw") f else "off"
        handler.post {
            if (m == pRaw) return@post
            pRaw = m
            if (device != null) openInternal(lastFront)
        }
    }

    fun startVideo() {
        handler.post {
            cropWarned = false
            if (liveRawOn) {
                cb.onError("Stop live stacking on the PC before recording.")
                return@post
            }
            if (useRaw()) {
                try {
                    rawSink = RawSink(pRaw, System.currentTimeMillis().toString())
                } catch (e: Exception) {
                    cb.onError("Could not create the raw file: " + e.message)
                    return@post
                }
                rawVideo = true
                videoRec = true
                startExposureInternal(null)
            } else {
                rawVideo = false
                frameDir.deleteRecursively()
                frameDir.mkdirs()
                videoCount = 0
                videoRec = true
                runVideoExposure()
            }
        }
    }

    private fun drainWorker(seconds: Long) {
        val l = CountDownLatch(1)
        worker.execute { l.countDown() }
        l.await(seconds, TimeUnit.SECONDS)
    }

    /** Stops recording (cancelling a running exposure) and returns the captured JPEG frames in order. */
    fun stopVideo(): List<File> {
        videoRec = false
        val latch = CountDownLatch(1)
        handler.post {
            cancelInternal()
            latch.countDown()
        }
        latch.await(6, TimeUnit.SECONDS)
        drainWorker(30)
        val files = frameDir.listFiles()?.filter { it.name.endsWith(".jpg") }?.sortedBy { it.name }
        return files ?: emptyList()
    }

    /** Stops a RAW video, finishes the .acraw / DNG files, returns "SAVED:..." or "ERROR: ...". */
    fun stopRawVideo(): String {
        videoRec = false
        val latch = CountDownLatch(1)
        handler.post {
            cancelInternal()
            latch.countDown()
        }
        latch.await(6, TimeUnit.SECONDS)
        drainWorker(120)
        val sink = rawSink
        rawSink = null
        rawVideo = false
        if (sink == null || sink.n == 0) return "ERROR: No raw frames captured. Let at least one exposure finish before stopping."
        return try { "SAVED:" + sink.close() } catch (e: Throwable) { "ERROR: " + e.message }
    }

    fun clearVideoFrames() {
        frameDir.deleteRecursively()
    }

    // =====================================================================================
    // opening / closing
    // =====================================================================================

    private fun openInternal(front: Boolean) {
        lastFront = front
        closeInternal()
        val myGen = ++gen
        try {
            val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            var id: String? = null
            for (cid in mgr.cameraIdList) {
                val c = mgr.getCameraCharacteristics(cid)
                if (c.get(CameraCharacteristics.LENS_FACING) == want) {
                    id = cid
                    break
                }
            }
            if (id == null) {
                cb.onError("No " + (if (front) "front" else "back") + " camera found on this phone.")
                return
            }
            val c = mgr.getCameraCharacteristics(id)
            chars = c
            readCapabilities(c)
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (myGen != gen) {
                        camera.close()
                        return
                    }
                    device = camera
                    createSession(camera, c, myGen, 0)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (myGen == gen) {
                        device = null
                        cb.onError("Camera disconnected (another app may be using it).")
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (myGen == gen) {
                        device = null
                        cb.onError("Camera error $error")
                    }
                }
            }, handler)
        } catch (e: SecurityException) {
            cb.onError("Camera permission is missing. Allow it in Android Settings > Apps > AstroCam > Permissions.")
        } catch (e: Exception) {
            cb.onError("Could not open camera: " + e.message)
        }
    }

    private fun readCapabilities(c: CameraCharacteristics) {
        rotation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        manual = caps?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
        val er = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        if (er != null) {
            expMinNs = er.lower
            expMaxNs = min(er.upper, 30_000_000_000L)
        }
        val ir = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        if (ir != null) {
            isoMin = ir.lower
            isoMax = ir.upper
        }
        minFocusDiopter = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        maxFrameDurNs = c.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: Long.MAX_VALUE
        val nr = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        nrHighQuality = nr?.contains(CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY) == true
        val rs = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW_SENSOR)
        rawSupported = caps?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true && rs != null && rs.isNotEmpty()
        rawSize = if (rawSupported) rs!!.maxByOrNull { it.width.toLong() * it.height } else null
    }

    private val stillCaps = intArrayOf(4_000_000, 2_200_000, 1_000_000)

    private fun createSession(dev: CameraDevice, c: CameraCharacteristics, myGen: Int, capIdx: Int) {
        try {
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
            if (sizes == null || sizes.isEmpty()) {
                cb.onError("This camera does not offer a YUV stream.")
                return
            }
            if (pRaw != "off" && !rawSupported) {
                pRaw = "off"
                cb.onError("This phone's camera does not offer RAW capture, so RAW is switched off.")
            }
            val raw = pRaw != "off" || (liveRawOn && rawSupported)
            val still = if (raw) rawSize!! else pickStill(sizes, stillCaps[capIdx])
            val prev = pickPreview(sizes, still)

            previewReader?.close()
            stillReader?.close()
            rawReader?.close()
            stillReader = null
            rawReader = null
            val pr = ImageReader.newInstance(prev.width, prev.height, ImageFormat.YUV_420_888, 3)
            previewReader = pr
            sw = still.width
            sh = still.height
            prevBuf = IntArray(prev.width * prev.height)

            pr.setOnImageAvailableListener(object : ImageReader.OnImageAvailableListener {
                override fun onImageAvailable(reader: ImageReader) {
                    val img = try { reader.acquireLatestImage() } catch (e: Exception) { null }
                    if (img == null) return
                    try {
                        val now = SystemClock.elapsedRealtime()
                        // idle: live preview.  RAW exposure running: the preview comes from the very same
                        // exposure as the RAW frame, so it shows the real exposure and never freezes.
                        val rawLive = capturing && useRaw()
                        if (!capturing && now < liveUntil) {
                            if (liveRawFailed || !rawSupported) publishLive(img)
                        } else if (!capturing && (liveExpSec != 0.0 || liveRawOn) && now >= liveUntil) {
                            liveExpSec = 0.0      // PC stopped asking: back to the normal preview
                            if (liveRawOn) {
                                liveRawOn = false
                                if (pRaw == "off") handler.post { openInternal(lastFront) } else startPreview()
                            } else startPreview()
                        }
                        if ((!capturing || rawLive) && now - lastPreviewMs >= 110) {
                            lastPreviewMs = now
                            sendPreview(img, rawLive)
                        }
                    } catch (e: Throwable) {
                        // ignore a bad preview frame
                    } finally {
                        img.close()
                    }
                }
            }, handler)

            val extra: ImageReader
            if (raw) {
                extra = ImageReader.newInstance(still.width, still.height, ImageFormat.RAW_SENSOR, 4)
                rawReader = extra
                extra.setOnImageAvailableListener({ r -> if (liveRawOn && !capturing) publishRaw(r) else onRawImage(r) }, handler)
            } else {
                extra = ImageReader.newInstance(still.width, still.height, ImageFormat.YUV_420_888, 3)
                stillReader = extra
                extra.setOnImageAvailableListener({ r -> onStillImage(r) }, handler)
            }
            val surfaces = listOf(pr.surface, extra.surface)
            dev.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (myGen != gen) {
                        s.close()
                        return
                    }
                    session = s
                    startPreview()
                    if (videoRec) handler.post { if (rawVideo) startExposureInternal(null) else runVideoExposure() }
                    val info = JSONObject()
                    val swap = rotation == 90 || rotation == 270
                    info.put("width", if (swap) sh else sw)
                    info.put("height", if (swap) sw else sh)
                    info.put("manualSensor", manual)
                    info.put("maxExpSec", if (manual) expMaxNs / 1e9 else 0.0)
                    info.put("maxIso", isoMax)
                    info.put("rawSupported", rawSupported)
                    info.put("raw", pRaw != "off")
                    cb.onReady(info)
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (myGen != gen) return
                    if (raw && pRaw == "off") {          // live RAW not possible: fall back to preview frames
                        liveRawOn = false
                        liveRawFailed = true
                        createSession(dev, c, myGen, 0)
                        return
                    }
                    if (raw) {
                        pRaw = "off"
                        cb.onError("This phone can't run the RAW stream together with the preview, so RAW is switched off.")
                        createSession(dev, c, myGen, 0)
                        return
                    }
                    if (capIdx + 1 < stillCaps.size) {
                        createSession(dev, c, myGen, capIdx + 1)
                    } else {
                        cb.onError("Could not configure the camera. Close other camera apps and try again.")
                    }
                }
            }, handler)
        } catch (e: Exception) {
            cb.onError("Camera setup failed: " + e.message)
        }
    }

    private fun pickStill(sizes: Array<Size>, cap: Int): Size {
        var best: Size? = null
        for (s in sizes) {
            val a = s.width * s.height
            if (a <= cap && (best == null || a > best.width * best.height)) best = s
        }
        if (best != null) return best
        var small = sizes[0]
        for (s in sizes) if (s.width * s.height < small.width * small.height) small = s
        return small
    }

    private fun pickPreview(sizes: Array<Size>, still: Size): Size {
        val ar = still.width.toDouble() / still.height
        var best: Size? = null
        var bestDiff = 9.0
        for (s in sizes) {
            val a = s.width * s.height
            if (a > 1_000_000) continue
            val d = abs(s.width.toDouble() / s.height - ar)
            if (best == null || d < bestDiff - 0.02 || (abs(d - bestDiff) <= 0.02 && a > best.width * best.height)) {
                best = s
                bestDiff = d
            }
        }
        return best ?: still
    }

    private fun closeInternal() {
        handler.removeCallbacks(timeoutRunnable)
        val wasCapturing = capturing
        capturing = false
        finishedCb = null
        if (wasCapturing) cb.onCancelled()
        expToken++
        gen++
        try { session?.close() } catch (_: Exception) { }
        session = null
        try { device?.close() } catch (_: Exception) { }
        device = null
        try { previewReader?.close() } catch (_: Exception) { }
        previewReader = null
        try { stillReader?.close() } catch (_: Exception) { }
        stillReader = null
        dropRaw()
        try { rawReader?.close() } catch (_: Exception) { }
        rawReader = null
        freeAccumulators()
    }

    // =====================================================================================
    // preview
    // =====================================================================================

    private fun applyFocus(b: CaptureRequest.Builder) {
        if (pFocus < 0.0) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        } else if (minFocusDiopter > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, (pFocus * minFocusDiopter).toFloat())
        }
    }

    private fun startPreview() {
        val dev = device ?: return
        val s = session ?: return
        val pr = previewReader ?: return
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(pr.surface)
            if (liveRawOn) rawReader?.let { b.addTarget(it.surface) }
            if (manual) {
                // locked 0.4 s preview (clamped to what the sensor supports)
                planLive()
                val ns = ((if (liveSubSec > 0) liveSubSec else PREVIEW_EXP_SEC) * 1e9).toLong().coerceIn(expMinNs, expMaxNs)
                val iso = (if (pIso <= 0) 800 else pIso).coerceIn(isoMin, isoMax)
                b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(ns, 33_333_333L).coerceAtMost(maxFrameDurNs))
            } else {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            applyFocus(b)
            s.setRepeatingRequest(b.build(), liveCb, handler)
        } catch (e: Exception) {
            // session may be closing; ignore
        }
    }

    private fun sendPreview(img: Image, capture: Boolean) {
        var ox = 0
        var oy = 0
        var cwp = img.width
        var chp = img.height
        val cr = activeCrop
        if (capture && cr != null && sw > 0 && sh > 0) {
            // show only the cropped area while a cropped RAW exposure runs
            ox = (cr[0].toLong() * img.width / sw).toInt() and 1.inv()
            oy = (cr[1].toLong() * img.height / sh).toInt() and 1.inv()
            cwp = ((cr[2].toLong() * img.width / sw).toInt() and 1.inv()).coerceIn(2, img.width - ox)
            chp = ((cr[3].toLong() * img.height / sh).toInt() and 1.inv()).coerceIn(2, img.height - oy)
        }
        val step = if (cwp > 960) 2 else 1
        val w = cwp / step
        val h = chp / step
        if (prevBuf.size < w * h) prevBuf = IntArray(w * h)
        yuvToArgb(img, step, prevBuf, ox, oy, cwp, chp)
        val bmp = toBitmap(prevBuf, w, h)
        val b64 = jpegBase64(bmp, 60)
        bmp.recycle()
        cb.onPreview(b64, capture)
    }

    // =====================================================================================
    // long exposure
    // =====================================================================================

    private fun useRaw() = pRaw != "off" && rawReader != null

    private fun obtainAcc(trails: Boolean): Acc {
        val n = cW * cH
        var a: Acc? = null
        synchronized(pool) {
            val i = pool.indexOfFirst { it.n == n && it.trails == trails }
            if (i >= 0) {
                a = pool.removeAt(i)
            } else {
                pool.clear()
            }
            Unit
        }
        val r = a ?: Acc(n, trails)
        r.cw = cW
        r.ch = cH
        r.ox = cX
        r.oy = cY
        return r
    }

    private fun recycle(a: Acc) {
        a.clear()
        synchronized(pool) { if (pool.size < 2) pool.add(a) }
    }

    private fun startExposureInternal(done: ((Boolean) -> Unit)?, preSubmitted: Boolean = false) {
        val dev = device
        val s = session
        if (liveRawOn) {
            cb.onError("Live stacking is running on the PC. Stop it there before capturing on the phone.")
            done?.invoke(false)
            return
        }
        if (dev == null || s == null || (stillReader == null && rawReader == null)) {
            cb.onError("Camera is not ready yet. Wait for the live preview, then try again.")
            done?.invoke(false)
            return
        }
        if (capturing) {
            done?.invoke(false)
            return
        }

        val total = pExpSec
        val mode = pMode
        planTotal = total
        planTrails = mode == "star_trails"
        planBlack = pBlack.toFloat()

        val pc = pCrop
        val cr = CropMath.rect(pc[0], pc[1], pc[2], pc[3], rotation, sw, sh)
        activeCrop = cr
        cX = cr?.get(0) ?: 0
        cY = cr?.get(1) ?: 0
        cW = cr?.get(2) ?: sw
        cH = cr?.get(3) ?: sh

        if (useRaw()) {
            startRawExposure()
            return
        }

        if (manual) {
            val hwMax = expMaxNs / 1e9
            var sub = min(total, hwMax)
            if (mode != "single_hw") sub = min(sub, 10.0)
            sub = max(sub, expMinNs / 1e9)
            planSub = sub
            planN = if (mode == "single_hw") 1 else ceil(total / sub - 1e-6).toInt().coerceIn(1, 200)
        } else {
            planSub = 0.0
            planN = if (mode == "single_hw") 1 else ceil(total * 2.0).toInt().coerceIn(1, 120)
        }
        val boost = if (!planTrails && manual && planN > 1) min(4.0, sqrt(planN.toDouble())) else 1.0
        planGain = (pStretch * boost).toFloat()

        try {
            val px = cW * cH
            if (frameBuf == null || frameBuf!!.size != px) frameBuf = IntArray(px)
            val a = obtainAcc(planTrails)
            a.blk = planBlack
            a.gain = planGain
            a.count = 0
            acc = a
        } catch (e: OutOfMemoryError) {
            freeAccumulators()
            cb.onError("Not enough memory for stacking. Use Single shutter or a shorter exposure.")
            done?.invoke(false)
            return
        }

        finishedCb = done
        capturing = true
        cancelled = false
        frameIdx = 0
        submitted = 0
        expToken++
        cb.onExposureStart(total, planSub, planN)
        try { s.stopRepeating() } catch (_: Exception) { }
        if (preSubmitted) submitted = 1 else submitNext()
    }

    private fun submitNext() {
        val dev = device
        val s = session
        val sr = stillReader
        if (dev == null || s == null || sr == null) {
            failExposure("Camera closed during exposure.")
            return
        }
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(sr.surface)
            b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            applyFocus(b)
            if (manual) {
                val ns = (planSub * 1e9).toLong().coerceIn(expMinNs, expMaxNs)
                val isoWanted = if (pIso <= 0) 800 else pIso
                val iso = isoWanted.coerceIn(isoMin, isoMax)
                b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(ns, 33_333_333L).coerceAtMost(maxFrameDurNs))
                if (nrHighQuality) b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            } else {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            submitted++
            val token = expToken
            handler.removeCallbacks(timeoutRunnable)
            val wait = (if (manual) planSub * 2000.0 else 3000.0).toLong() + 12_000L
            handler.postDelayed(timeoutRunnable, wait)
            s.capture(b.build(), makeCaptureCb(token), handler)
        } catch (e: CameraAccessException) {
            failExposure("Camera access error: " + e.message)
        } catch (e: Exception) {
            failExposure("Could not start exposure: " + e.message)
        }
    }

    private fun makeCaptureCb(token: Int): CameraCaptureSession.CaptureCallback {
        return object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                if (token != expToken || !capturing) return
                val e = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                val real = Math.round(e / 1e7) / 100.0
                cb.onSubFrameInfo(real, iso, min(frameIdx + 1, planN), planN)
            }

            override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                if (token != expToken || !capturing || cancelled) return
                if (failure.reason == CaptureFailure.REASON_FLUSHED) return
                failExposure("Sensor capture failed (code " + failure.reason + ").")
            }
        }
    }

    private fun onStillImage(reader: ImageReader) {
        val img = try { reader.acquireNextImage() } catch (e: Exception) { null }
        if (img == null) return
        val a = acc
        if (!capturing || cancelled || a == null) {
            img.close()
            return
        }
        // Queue the next request BEFORE crunching this frame, so the sensor never sits idle.
        val last = frameIdx + 1 >= planN
        var pre = false
        if (!last) {
            if (submitted < planN) submitNext()
        } else if (videoRec) {
            submitNext()        // first sub-frame of the next video frame
            pre = true
        }
        if (!capturing) {
            img.close()
            return
        }
        try {
            accumulate(img, a)
        } catch (e: Throwable) {
            img.close()
            failExposure("Stacking failed: " + e.message)
            return
        }
        img.close()
        frameIdx++
        a.count = frameIdx

        run {
            val pct = ((frameIdx * 100.0) / planN).toInt().coerceIn(0, 100)
            try {
                val step = max(1, a.cw / 720)
                val ow = a.cw / step
                val oh = a.ch / step
                val tmp = IntArray(ow * oh)
                compose(a, step, frameIdx, tmp)
                val bmp = toBitmap(tmp, ow, oh)
                val b64 = jpegBase64(bmp, 70)
                bmp.recycle()
                cb.onProgress(b64, pct, frameIdx, planN)
            } catch (e: Throwable) {
                // thumbnail is optional
            }
        }

        if (frameIdx >= planN) {
            if (videoRec) finishAndChain(a, pre) else finishExposure(a)
        }
    }

    private fun accumulate(img: Image, a: Acc) {
        val buf = frameBuf ?: return
        val n = a.cw * a.ch
        yuvToArgb(img, 1, buf, a.ox, a.oy, a.cw, a.ch)
        if (a.trails) {
            val mr = a.mr ?: return
            val mg = a.mg ?: return
            val mb = a.mb ?: return
            for (p in 0 until n) {
                val c = buf[p]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (r > (mr[p].toInt() and 0xFF)) mr[p] = r.toByte()
                if (g > (mg[p].toInt() and 0xFF)) mg[p] = g.toByte()
                if (b > (mb[p].toInt() and 0xFF)) mb[p] = b.toByte()
            }
        } else {
            val sr = a.sr ?: return
            val sg = a.sg ?: return
            val sb = a.sb ?: return
            for (p in 0 until n) {
                val c = buf[p]
                sr[p] += (c shr 16) and 0xFF
                sg[p] += (c shr 8) and 0xFF
                sb[p] += c and 0xFF
            }
        }
    }

    /** Builds an ARGB image (sampled every `step` pixels) from an accumulator. */
    private fun compose(a: Acc, step: Int, count: Int, out: IntArray) {
        val fw = a.cw
        val ow = a.cw / step
        val oh = a.ch / step
        val blk = a.blk
        val gain = a.gain
        var o = 0
        if (a.trails) {
            val mr = a.mr ?: return
            val mg = a.mg ?: return
            val mb = a.mb ?: return
            for (j in 0 until oh) {
                val row = j * step * fw
                for (i in 0 until ow) {
                    val p = row + i * step
                    val r = clamp(((mr[p].toInt() and 0xFF) - blk) * gain)
                    val g = clamp(((mg[p].toInt() and 0xFF) - blk) * gain)
                    val b = clamp(((mb[p].toInt() and 0xFF) - blk) * gain)
                    out[o++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        } else {
            val sr = a.sr ?: return
            val sg = a.sg ?: return
            val sb = a.sb ?: return
            val inv = 1f / max(1, count)
            for (j in 0 until oh) {
                val row = j * step * fw
                for (i in 0 until ow) {
                    val p = row + i * step
                    val r = clamp((sr[p] * inv - blk) * gain)
                    val g = clamp((sg[p] * inv - blk) * gain)
                    val b = clamp((sb[p] * inv - blk) * gain)
                    out[o++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
    }

    private fun clamp(v: Float): Int = if (v < 0f) 0 else if (v > 255f) 255 else v.toInt()

    /** Photo: hand the stack to the worker and go straight back to live preview. */
    private fun finishExposure(a: Acc) {
        handler.removeCallbacks(timeoutRunnable)
        capturing = false
        expToken++
        acc = null
        startPreview()
        worker.execute { finalizeStack(a, -1) }
    }

    /** Video: the next exposure starts right now; the finished stack is built + saved in the background. */
    private fun finishAndChain(a: Acc, pre: Boolean) {
        val idx = videoCount++
        capturing = false
        expToken++
        acc = null
        worker.execute { finalizeStack(a, idx) }
        startExposureInternal(null, pre)
    }

    private fun finalizeStack(a: Acc, idx: Int) {
        try {
            val out = IntArray(a.cw * a.ch)
            compose(a, 1, a.count, out)
            val bmp = toBitmap(out, a.cw, a.ch)
            if (idx >= 0) {
                try {
                    FileOutputStream(File(frameDir, String.format("f_%05d.jpg", idx))).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                } catch (e: Exception) {
                    cb.onError("Could not store video frame: " + e.message)
                }
            }
            latestRawName = null
            latest = bmp
            cb.onExposureDone(if (idx >= 0) idx + 1 else 1, bmp.width, bmp.height)
        } catch (e: Throwable) {
            cb.onError("Could not build the final image: " + e.message)
        } finally {
            recycle(a)
        }
    }

    private fun failExposure(msg: String) {
        handler.removeCallbacks(timeoutRunnable)
        val wasCapturing = capturing
        capturing = false
        expToken++
        freeAccumulators()
        dropRaw()
        try { session?.abortCaptures() } catch (_: Exception) { }
        startPreview()
        if (wasCapturing) cb.onError(msg)
        val f = finishedCb
        finishedCb = null
        f?.invoke(false)
    }

    private fun cancelInternal() {
        if (!capturing) return
        handler.removeCallbacks(timeoutRunnable)
        cancelled = true
        capturing = false
        expToken++
        freeAccumulators()
        dropRaw()
        try { session?.abortCaptures() } catch (_: Exception) { }
        startPreview()
        cb.onCancelled()
        val f = finishedCb
        finishedCb = null
        f?.invoke(false)
    }

    private fun freeAccumulators() {
        acc = null
        frameBuf = null
    }

    private fun runVideoExposure() {
        if (!videoRec) return
        startExposureInternal(null)
    }

    // =====================================================================================
    // RAW (DNG) capture
    // =====================================================================================

    private fun startRawExposure() {
        val total = pExpSec
        val lo = expMinNs / 1e9
        val hi = max(lo, expMaxNs / 1e9)
        planSub = if (manual) total.coerceIn(lo, hi) else 0.0
        planN = 1
        capturing = true
        cancelled = false
        expToken++
        dropRaw()
        try { session?.stopRepeating() } catch (_: Exception) { }
        cb.onExposureStart(if (manual) planSub else 1.0, planSub, 1)
        submitRaw()
        if (videoRec) submitRaw()       // two requests queued: the sensor never idles between frames
    }

    private fun submitRaw() {
        val dev = device
        val s = session
        val rr = rawReader
        if (dev == null || s == null || rr == null) {
            failExposure("Camera closed during exposure.")
            return
        }
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(rr.surface)
            previewReader?.let { b.addTarget(it.surface) }     // live preview of the real exposure while recording RAW
            b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            applyFocus(b)
            if (manual) {
                val ns = (planSub * 1e9).toLong().coerceIn(expMinNs, expMaxNs)
                val iso = (if (pIso <= 0) 800 else pIso).coerceIn(isoMin, isoMax)
                b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(ns, 33_333_333L).coerceAtMost(maxFrameDurNs))
            } else {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            rawInFlight++
            handler.removeCallbacks(timeoutRunnable)
            handler.postDelayed(timeoutRunnable, (planSub * 2000.0).toLong() + 15_000L)
            s.capture(b.build(), rawCaptureCb(expToken), handler)
        } catch (e: Exception) {
            failExposure("Could not start RAW exposure: " + e.message)
        }
    }

    private fun rawCaptureCb(token: Int): CameraCaptureSession.CaptureCallback {
        return object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                if (token != expToken || !capturing) return
                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                val e = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                cb.onSubFrameInfo(Math.round(e / 1e7) / 100.0, iso, 1, 1)
                rawRes[ts] = result
                rawMatch(ts)
            }

            override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                if (token != expToken || !capturing || cancelled) return
                if (failure.reason == CaptureFailure.REASON_FLUSHED) return
                failExposure("RAW capture failed (code " + failure.reason + ").")
            }
        }
    }

    private fun onRawImage(reader: ImageReader) {
        val img: Image = (try { reader.acquireNextImage() } catch (e: Exception) {
            // all RAW buffers are still being written: this frame is lost, tell the person instead of failing silently
            cb.onError("The phone could not keep up with RAW writing and skipped a frame. Use a longer exposure or a smaller crop.")
            null
        }) ?: return
        if (!capturing || cancelled) {
            img.close()
            return
        }
        rawImgs[img.timestamp] = img
        rawMatch(img.timestamp)
    }

    /** Image and metadata of one RAW frame have both arrived: queue the next frame, write this one in the background. */
    private fun rawMatch(ts: Long) {
        if (!capturing) return
        val img = rawImgs[ts] ?: return
        val res = rawRes[ts] ?: return
        rawImgs.remove(ts)
        rawRes.remove(ts)
        rawInFlight--
        val video = videoRec
        if (video) {
            submitRaw()
            cb.onExposureStart(if (manual) planSub else 1.0, planSub, 1)
        } else {
            capturing = false
            expToken++
            handler.removeCallbacks(timeoutRunnable)
            startPreview()
        }
        val c = chars
        val crop = activeCrop
        worker.execute { writeRaw(img, res, c, video, crop) }
    }

    private fun writeRaw(img: Image, res: TotalCaptureResult, c: CameraCharacteristics?, video: Boolean, crop: IntArray?) {
        var dng: DngCreator? = null
        try {
            if (c == null) throw IOException("no camera info")
            val orient = when (rotation) { 90 -> 6; 180 -> 3; 270 -> 8; else -> 1 }
            // A cropped RAW frame is written by our own small DNG writer (DngCreator refuses images smaller than the sensor).
            val meta = if (crop != null) buildDngMeta(c, res, orient) else null
            if (crop != null && meta == null && !cropWarned) {
                cropWarned = true
                cb.onError("This phone does not report the colour data a cropped RAW needs, so the full frame was saved.")
            }
            val useCrop = crop != null && meta != null
            val writer: (OutputStream) -> Unit
            if (useCrop) {
                val p = img.planes[0]
                writer = { o -> CropDng.write(o, meta!!, p.buffer, p.rowStride, p.pixelStride, crop!![0], crop[1], crop[2], crop[3]) }
            } else {
                val d = DngCreator(c, res)
                dng = d
                d.setOrientation(orient)
                writer = { o -> d.writeImage(o, img) }
            }
            val ow = if (useCrop) crop!![2] else sw
            val oh = if (useCrop) crop!![3] else sh
            if (video) {
                val sink = rawSink
                if (sink != null) sink.add(writer, ow, oh)
            } else {
                val name = "AstroCam_RAW_" + pExpSec + "s_" + System.currentTimeMillis() + ".dng"
                val saved = Storage.save(ctx, name, "image/x-adobe-dng", object : Storage.Sink {
                    override fun write(out: OutputStream) {
                        writer(out)
                    }
                })
                latest = null
                latestRawName = saved
                cb.onExposureDone(1, ow, oh)
            }
        } catch (e: Throwable) {
            cb.onError("RAW save failed: " + e.message)
        } finally {
            try { dng?.close() } catch (_: Throwable) { }
            img.close()
        }
    }

    private fun ratsOf(t: ColorSpaceTransform?): IntArray? {
        if (t == null) return null
        val arr = Array(9) { Rational.ZERO }
        t.copyElements(arr, 0)
        return IntArray(18) { if (it % 2 == 0) arr[it / 2].numerator else arr[it / 2].denominator }
    }

    /** Collects the colour / black level data a DNG needs. Returns null if the phone does not provide it. */
    private fun buildDngMeta(c: CameraCharacteristics, r: TotalCaptureResult, orient: Int): DngMeta? {
        val arrangement = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: return null
        val cfa = when (arrangement) {
            0 -> intArrayOf(0, 1, 1, 2)     // RGGB
            1 -> intArrayOf(1, 0, 2, 1)     // GRBG
            2 -> intArrayOf(1, 2, 0, 1)     // GBRG
            3 -> intArrayOf(2, 1, 1, 0)     // BGGR
            else -> return null
        }
        val black = IntArray(4)
        val dyn = r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        if (dyn != null && dyn.size >= 4) {
            for (i in 0..3) black[i] = Math.round(dyn[i])
        } else {
            c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.copyTo(black, 0)
        }
        val white = r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
        val cm1 = ratsOf(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)) ?: return null
        val nb = r.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        val neutral = IntArray(6)
        for (i in 0..2) {
            val q = if (nb != null && nb.size > i && nb[i].denominator != 0) nb[i] else Rational(1, 1)
            neutral[2 * i] = q.numerator
            neutral[2 * i + 1] = q.denominator
        }
        val ill1 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 21
        val ill2 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: 0
        val cm2 = ratsOf(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2))
        return DngMeta(
            Build.MODEL ?: "Android", cfa, black, white, neutral, orient,
            cm1, ill1, cm2, if (cm2 != null) ill2 else 0,
            ratsOf(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)),
            if (cm2 != null) ratsOf(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)) else null,
            ratsOf(c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)),
            if (cm2 != null) ratsOf(c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)) else null
        )
    }

    private fun dropRaw() {
        for (i in rawImgs.values) try { i.close() } catch (_: Exception) { }
        rawImgs.clear()
        rawRes.clear()
        rawInFlight = 0
    }

    /** Writes raw video frames either as separate DNGs (in a sub-folder) or into one .acraw container. */
    private inner class RawSink(val fmt: String, val stamp: String) {
        @Volatile var n = 0
        private var cont: Storage.OpenFile? = null
        private var cout: CountingOut? = null
        private val idx = JSONArray()

        init {
            if (fmt == "acraw") {
                val f = Storage.open(ctx, "AstroCam_$stamp.acraw", "application/octet-stream", null)
                cont = f
                cout = CountingOut(f.out)
            }
        }

        fun add(write: (OutputStream) -> Unit, w: Int, h: Int) {
            val name = String.format("AstroCam_%s_%05d.dng", stamp, n)
            val co = cout
            if (co != null) {
                val start = co.count
                write(co)
                idx.put(JSONObject().put("name", name).put("off", start).put("len", co.count - start))
            } else {
                val f = Storage.open(ctx, name, "image/x-adobe-dng", "AstroCam_$stamp")
                f.out.use { write(it) }
                f.finish()
            }
            n++
            cb.onExposureDone(n, w, h)
        }

        fun close(): String {
            val co = cout
            val f = cont
            if (co != null && f != null) {
                co.write(Acraw.footer(idx))
                co.end()
                f.finish()
                return f.displayName + " (" + n + " frames)"
            }
            return n.toString() + " DNG files in AstroCam_" + stamp
        }
    }

    // =====================================================================================
    // helpers
    // =====================================================================================

    private fun toBitmap(argb: IntArray, w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
        if (rotation == 0) return bmp
        val m = Matrix()
        m.postRotate(rotation.toFloat())
        val rotated = Bitmap.createBitmap(bmp, 0, 0, w, h, m, true)
        if (rotated != bmp) bmp.recycle()
        return rotated
    }

    private fun jpegBase64(bmp: Bitmap, quality: Int): String {
        val bos = ByteArrayOutputStream(64 * 1024)
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    /** Converts (a rectangle of) a YUV image to ARGB, sampling every `step` pixels. Output is (cw/step) x (ch/step). */
    private fun yuvToArgb(img: Image, step: Int, dst: IntArray, cx: Int = 0, cy: Int = 0, cw: Int = img.width, ch: Int = img.height) {
        val ow = cw / step
        val oh = ch / step
        val yp = img.planes[0]
        val up = img.planes[1]
        val vp = img.planes[2]
        val yb = yp.buffer
        val ub = up.buffer
        val vb = vp.buffer
        val yrs = yp.rowStride
        val yps = yp.pixelStride
        val urs = up.rowStride
        val ups = up.pixelStride
        val vrs = vp.rowStride
        val vps = vp.pixelStride
        var o = 0
        for (j in 0 until oh) {
            val sy = cy + j * step
            val yRow = sy * yrs
            val uRow = (sy shr 1) * urs
            val vRow = (sy shr 1) * vrs
            for (i in 0 until ow) {
                val sx = cx + i * step
                val y = yb.get(yRow + sx * yps).toInt() and 0xFF
                val u = (ub.get(uRow + (sx shr 1) * ups).toInt() and 0xFF) - 128
                val v = (vb.get(vRow + (sx shr 1) * vps).toInt() and 0xFF) - 128
                var r = y + ((1436 * v) shr 10)
                var g = y - ((352 * u + 731 * v) shr 10)
                var b = y + ((1815 * u) shr 10)
                if (r < 0) r = 0 else if (r > 255) r = 255
                if (g < 0) g = 0 else if (g > 255) g = 255
                if (b < 0) b = 0 else if (b > 255) b = 255
                dst[o++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }
}

/** Counts bytes written; close() is a no-op so DngCreator can't close the container early. */
private class CountingOut(private val o: OutputStream) : OutputStream() {
    var count = 0L
    override fun write(b: Int) { o.write(b); count++ }
    override fun write(b: ByteArray, off: Int, len: Int) { o.write(b, off, len); count += len }
    override fun close() { }
    fun end() { o.close() }
}
