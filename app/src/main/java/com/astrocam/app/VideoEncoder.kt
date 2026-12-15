package com.astrocam.app

import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException

/** Turns a list of JPEG frames into an H.264 MP4 (each frame = one video frame at the chosen fps). */
object VideoEncoder {

    fun encode(frames: List<File>, fps: Int, bitrate: Int, out: File) {
        if (frames.isEmpty()) throw IOException("No frames to encode")

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(frames[0].path, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) throw IOException("Unreadable frame")

        val scale = minOf(1f, 1920f / maxOf(srcW, srcH).toFloat())
        val outW = maxOf(2, ((srcW * scale).toInt() / 2) * 2)
        val outH = maxOf(2, ((srcH * scale).toInt() / 2) * 2)

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1
        var outCount = 0L
        val info = MediaCodec.BufferInfo()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val dst = Rect(0, 0, outW, outH)

        fun drain(endOfStream: Boolean) {
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, 10_000)
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!endOfStream) return
                } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    trackIndex = muxer!!.addTrack(codec.outputFormat)
                    muxer!!.start()
                    muxerStarted = true
                } else if (idx >= 0) {
                    val buf = codec.getOutputBuffer(idx)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                    if (info.size > 0 && buf != null && muxerStarted) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        info.presentationTimeUs = outCount * 1_000_000L / fps
                        outCount++
                        muxer!!.writeSampleData(trackIndex, buf, info)
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
            }
        }

        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()
            muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            for (f in frames) {
                val bmp = BitmapFactory.decodeFile(f.path) ?: continue
                val canvas = surface.lockCanvas(null)
                canvas.drawBitmap(bmp, null, dst, paint)
                surface.unlockCanvasAndPost(canvas)
                bmp.recycle()
                drain(false)
            }
            codec.signalEndOfInputStream()
            drain(true)
            surface.release()
        } finally {
            try { codec.stop() } catch (_: Exception) { }
            codec.release()
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) { }
            try { muxer?.release() } catch (_: Exception) { }
        }
        if (outCount == 0L) throw IOException("Encoder produced no frames")
    }
}
