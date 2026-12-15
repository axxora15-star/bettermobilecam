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
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Base64
import android.util.Size
import org.json.JSONObject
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
        fun onPreview(b64: String)
        fun onExposureStart(totalSec: Double, subSec: Double, n: Int)
        fun onSubFrameInfo(realExpSec: Double, iso: Int, idx: Int, total: Int)
        fun onProgress(b64: String, pct: Int, idx: Int, total: Int)
        fun onExposureDone(frameCount: Int, w: Int, h: Int)
        fun onCancelled()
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
    private var planN = 1
    private var planSub = 1.0
    private var planTotal = 1.0
    private var planTrails = false
    private var planBlack = 4f
    private var planGain = 1f
    private var finishedCb: ((Boolean) -> Unit)? = null
    private var frameBuf: IntArray? = null
    private var sumR: IntArray? = null
    private var sumG: IntArray? = null
    private var sumB: IntArray? = null
    private var maxR: ByteArray? = null
    private var maxG: ByteArray? = null
    private var maxB: ByteArray? = null

    @Volatile private var latest: Bitmap? = null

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
        pIso = iso
        val focusChanged = abs(pFocus - focus) > 0.0001
        pFocus = focus
        pMode = mode
        pBlack = black
        pStretch = stretch
        if (focusChanged) handler.post { if (!capturing) startPreview() }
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

    fun startVideo() {
        handler.post {
            frameDir.deleteRecursively()
            frameDir.mkdirs()
            videoCount = 0
            videoRec = true
            runVideoExposure()
        }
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
        val files = frameDir.listFiles()?.filter { it.name.endsWith(".jpg") }?.sortedBy { it.name }
        return files ?: emptyList()
    }

    fun clearVideoFrames() {
        frameDir.deleteRecursively()
    }

    // =====================================================================================
    // opening / closing
    // =====================================================================================

    private fun openInternal(front: Boolean) {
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
            val still = pickStill(sizes, stillCaps[capIdx])
            val prev = pickPreview(sizes, still)

            previewReader?.close()
            stillReader?.close()
            val pr = ImageReader.newInstance(prev.width, prev.height, ImageFormat.YUV_420_888, 3)
            val sr = ImageReader.newInstance(still.width, still.height, ImageFormat.YUV_420_888, 2)
            previewReader = pr
            stillReader = sr
            sw = still.width
            sh = still.height
            prevBuf = IntArray(prev.width * prev.height)

            pr.setOnImageAvailableListener(object : ImageReader.OnImageAvailableListener {
                override fun onImageAvailable(reader: ImageReader) {
                    val img = try { reader.acquireLatestImage() } catch (e: Exception) { null }
                    if (img == null) return
                    try {
                        val now = SystemClock.elapsedRealtime()
                        if (!capturing && now - lastPreviewMs >= 110) {
                            lastPreviewMs = now
                            sendPreview(img)
                        }
                    } catch (e: Throwable) {
                        // ignore a bad preview frame
                    } finally {
                        img.close()
                    }
                }
            }, handler)

            sr.setOnImageAvailableListener(object : ImageReader.OnImageAvailableListener {
                override fun onImageAvailable(reader: ImageReader) {
                    onStillImage(reader)
                }
            }, handler)

            val surfaces = listOf(pr.surface, sr.surface)
            dev.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (myGen != gen) {
                        s.close()
                        return
                    }
                    session = s
                    startPreview()
                    if (videoRec) handler.post { runVideoExposure() }
                    val info = JSONObject()
                    val swap = rotation == 90 || rotation == 270
                    info.put("width", if (swap) sh else sw)
                    info.put("height", if (swap) sw else sh)
                    info.put("manualSensor", manual)
                    info.put("maxExpSec", if (manual) expMaxNs / 1e9 else 0.0)
                    info.put("maxIso", isoMax)
                    cb.onReady(info)
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (myGen != gen) return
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
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            applyFocus(b)
            s.setRepeatingRequest(b.build(), null, handler)
        } catch (e: Exception) {
            // session may be closing; ignore
        }
    }

    private fun sendPreview(img: Image) {
        val step = if (img.width > 960) 2 else 1
        val w = img.width / step
        val h = img.height / step
        if (prevBuf.size < w * h) prevBuf = IntArray(w * h)
        yuvToArgb(img, step, prevBuf)
        val bmp = toBitmap(prevBuf, w, h)
        val b64 = jpegBase64(bmp, 60)
        bmp.recycle()
        cb.onPreview(b64)
    }

    // =====================================================================================
    // long exposure
    // =====================================================================================

    private fun startExposureInternal(done: ((Boolean) -> Unit)?) {
        val dev = device
        val s = session
        if (dev == null || s == null || stillReader == null) {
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
            val px = sw * sh
            if (frameBuf == null || frameBuf!!.size != px) frameBuf = IntArray(px)
            if (planTrails) {
                maxR = ByteArray(px)
                maxG = ByteArray(px)
                maxB = ByteArray(px)
                sumR = null
                sumG = null
                sumB = null
            } else {
                sumR = IntArray(px)
                sumG = IntArray(px)
                sumB = IntArray(px)
                maxR = null
                maxG = null
                maxB = null
            }
        } catch (e: OutOfMemoryError) {
            freeAccumulators()
            cb.onError("Not enough memory for stacking. Use Single Raw Shutter or a shorter exposure.")
            done?.invoke(false)
            return
        }

        finishedCb = done
        capturing = true
        cancelled = false
        frameIdx = 0
        expToken++
        cb.onExposureStart(total, planSub, planN)
        try { s.stopRepeating() } catch (_: Exception) { }
        submitNext()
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
            val token = expToken
            handler.removeCallbacks(timeoutRunnable)
            val wait = (if (manual) planSub * 1000.0 else 1500.0).toLong() + 12_000L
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
        if (!capturing || cancelled) {
            img.close()
            return
        }
        try {
            accumulate(img)
        } catch (e: Throwable) {
            img.close()
            failExposure("Stacking failed: " + e.message)
            return
        }
        img.close()
        frameIdx++

        val pct = ((frameIdx * 100.0) / planN).toInt().coerceIn(0, 100)
        try {
            val step = max(1, sw / 720)
            val ow = sw / step
            val oh = sh / step
            val tmp = IntArray(ow * oh)
            compose(step, frameIdx, tmp)
            val bmp = toBitmap(tmp, ow, oh)
            val b64 = jpegBase64(bmp, 70)
            bmp.recycle()
            cb.onProgress(b64, pct, frameIdx, planN)
        } catch (e: Throwable) {
            // thumbnail is optional
        }

        if (frameIdx >= planN) finishExposure() else submitNext()
    }

    private fun accumulate(img: Image) {
        val buf = frameBuf ?: return
        val n = img.width * img.height
        yuvToArgb(img, 1, buf)
        if (planTrails) {
            val mr = maxR ?: return
            val mg = maxG ?: return
            val mb = maxB ?: return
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
            val sr = sumR ?: return
            val sg = sumG ?: return
            val sb = sumB ?: return
            for (p in 0 until n) {
                val c = buf[p]
                sr[p] += (c shr 16) and 0xFF
                sg[p] += (c shr 8) and 0xFF
                sb[p] += c and 0xFF
            }
        }
    }

    /** Builds an ARGB image (sampled every `step` pixels) from the accumulators. */
    private fun compose(step: Int, count: Int, out: IntArray) {
        val ow = sw / step
        val oh = sh / step
        val blk = planBlack
        val gain = planGain
        var o = 0
        if (planTrails) {
            val mr = maxR ?: return
            val mg = maxG ?: return
            val mb = maxB ?: return
            for (j in 0 until oh) {
                val row = j * step * sw
                for (i in 0 until ow) {
                    val p = row + i * step
                    val r = clamp(((mr[p].toInt() and 0xFF) - blk) * gain)
                    val g = clamp(((mg[p].toInt() and 0xFF) - blk) * gain)
                    val b = clamp(((mb[p].toInt() and 0xFF) - blk) * gain)
                    out[o++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        } else {
            val sr = sumR ?: return
            val sg = sumG ?: return
            val sb = sumB ?: return
            val inv = 1f / max(1, count)
            for (j in 0 until oh) {
                val row = j * step * sw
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

    private fun finishExposure() {
        handler.removeCallbacks(timeoutRunnable)
        val bmp: Bitmap = try {
            val out = IntArray(sw * sh)
            compose(1, frameIdx, out)
            toBitmap(out, sw, sh)
        } catch (e: Throwable) {
            capturing = false
            freeAccumulators()
            startPreview()
            cb.onError("Could not build the final image: " + e.message)
            val f0 = finishedCb
            finishedCb = null
            f0?.invoke(false)
            return
        }
        capturing = false
        expToken++
        freeAccumulators()
        latest = bmp

        if (videoRec) {
            try {
                val f = File(frameDir, String.format("f_%05d.jpg", videoCount))
                FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                videoCount++
            } catch (e: Exception) {
                cb.onError("Could not store video frame: " + e.message)
            }
        }
        cb.onExposureDone(videoCount, bmp.width, bmp.height)
        startPreview()
        val f = finishedCb
        finishedCb = null
        f?.invoke(true)
    }

    private fun failExposure(msg: String) {
        handler.removeCallbacks(timeoutRunnable)
        val wasCapturing = capturing
        capturing = false
        expToken++
        freeAccumulators()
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
        try { session?.abortCaptures() } catch (_: Exception) { }
        startPreview()
        cb.onCancelled()
        val f = finishedCb
        finishedCb = null
        f?.invoke(false)
    }

    private fun freeAccumulators() {
        sumR = null
        sumG = null
        sumB = null
        maxR = null
        maxG = null
        maxB = null
        frameBuf = null
    }

    private fun runVideoExposure() {
        if (!videoRec) return
        startExposureInternal { ok ->
            if (videoRec && ok) {
                handler.post { runVideoExposure() }
            }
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

    private fun yuvToArgb(img: Image, step: Int, dst: IntArray) {
        val w = img.width
        val h = img.height
        val ow = w / step
        val oh = h / step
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
            val sy = j * step
            val yRow = sy * yrs
            val uRow = (sy shr 1) * urs
            val vRow = (sy shr 1) * vrs
            for (i in 0 until ow) {
                val sx = i * step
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
