package com.astrocam.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File

/** Encodes a list of JPEG frames into an H.264 MP4 (exact frame timing, YUV buffer input). */
object VideoEncoder {

    fun encode(frames: List<File>, fps: Int, bitrate: Int, out: File) {
        require(frames.isNotEmpty()) { "No frames" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(frames[0].absolutePath, bounds)
        val w = bounds.outWidth and 1.inv()   // H.264 wants even dimensions
        val h = bounds.outHeight and 1.inv()
        require(w > 0 && h > 0) { "Could not read first frame" }
        val rate = if (fps < 1) 24 else fps
        val frameUs = 1_000_000L / rate

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, if (bitrate > 0) bitrate else 5_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, rate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        if (out.exists()) out.delete()
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val info = MediaCodec.BufferInfo()
        var track = -1
        var muxing = false
        var eosSeen = false

        fun drain(wait: Long) {
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, wait)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxing = true
                    }
                    idx >= 0 -> {
                        val buf = codec.getOutputBuffer(idx)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && muxing && buf != null) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            muxer.writeSampleData(track, buf, info)
                        }
                        codec.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { eosSeen = true; return }
                    }
                }
            }
        }

        val argb = IntArray(w * h)
        try {
            var pts = 0L
            for (f in frames) {
                val src = BitmapFactory.decodeFile(f.absolutePath) ?: continue
                val bmp = if (src.width != w || src.height != h) Bitmap.createScaledBitmap(src, w, h, true) else src
                bmp.getPixels(argb, 0, w, 0, 0, w, h)
                if (bmp !== src) bmp.recycle()
                src.recycle()

                var inIdx = codec.dequeueInputBuffer(10_000)
                while (inIdx < 0) { drain(0); inIdx = codec.dequeueInputBuffer(10_000) }
                val image = codec.getInputImage(inIdx) ?: throw IllegalStateException("Encoder has no input image")
                fillYuv(image, argb, w, h)
                codec.queueInputBuffer(inIdx, 0, w * h * 3 / 2, pts, 0)
                pts += frameUs
                drain(0)
            }
            var inIdx = codec.dequeueInputBuffer(10_000)
            while (inIdx < 0) { drain(0); inIdx = codec.dequeueInputBuffer(10_000) }
            codec.queueInputBuffer(inIdx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            var guard = 0
            while (!eosSeen && guard++ < 2000) drain(10_000)
        } finally {
            try { codec.stop() } catch (_: Throwable) { }
            codec.release()
            if (muxing) try { muxer.stop() } catch (_: Throwable) { }
            muxer.release()
        }
    }

    private fun fillYuv(image: android.media.Image, argb: IntArray, w: Int, h: Int) {
        val yP = image.planes[0]; val uP = image.planes[1]; val vP = image.planes[2]
        val yBuf = yP.buffer; val uBuf = uP.buffer; val vBuf = vP.buffer
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val p = argb[row + x]
                val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                val yy = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yBuf.put(y * yP.rowStride + x * yP.pixelStride, yy.coerceIn(0, 255).toByte())
                if ((y and 1) == 0 && (x and 1) == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    val cx = x / 2; val cy = y / 2
                    uBuf.put(cy * uP.rowStride + cx * uP.pixelStride, u.coerceIn(0, 255).toByte())
                    vBuf.put(cy * vP.rowStride + cx * vP.pixelStride, v.coerceIn(0, 255).toByte())
                }
            }
        }
    }
}
