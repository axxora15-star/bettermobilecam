package com.astrocam.app

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Crop helpers. No Android classes in this file on purpose, so the maths can be unit-tested on a plain JVM.
 */
object CropMath {
    /**
     * Converts a crop rectangle drawn on the DISPLAYED (rotated) image, in 0..1 units,
     * into a pixel rectangle [x, y, w, h] on the un-rotated sensor frame (sw x sh).
     *
     *  - x and y are even (keeps the Bayer pattern intact for RAW)
     *  - w and h are multiples of 16 (video encoders like that)
     *  - returns null when the crop is (almost) the whole frame, meaning "no crop"
     */
    fun rect(u0: Float, v0: Float, u1: Float, v1: Float, rotation: Int, sw: Int, sh: Int): IntArray? {
        val a0 = minOf(u0, u1).coerceIn(0f, 1f)
        val a1 = maxOf(u0, u1).coerceIn(0f, 1f)
        val b0 = minOf(v0, v1).coerceIn(0f, 1f)
        val b1 = maxOf(v0, v1).coerceIn(0f, 1f)
        if (a1 - a0 > 0.985f && b1 - b0 > 0.985f) return null

        // displayed (u,v) -> sensor (x,y); the image was rotated clockwise by `rotation` degrees
        val xs = FloatArray(2)
        val ys = FloatArray(2)
        val us = floatArrayOf(a0, a1)
        val vs = floatArrayOf(b0, b1)
        for (i in 0..1) {
            val u = us[i]
            val v = vs[i]
            when (rotation) {
                90 -> { xs[i] = v; ys[i] = 1f - u }
                180 -> { xs[i] = 1f - u; ys[i] = 1f - v }
                270 -> { xs[i] = 1f - v; ys[i] = u }
                else -> { xs[i] = u; ys[i] = v }
            }
        }
        val x0 = minOf(xs[0], xs[1])
        val x1 = maxOf(xs[0], xs[1])
        val y0 = minOf(ys[0], ys[1])
        val y1 = maxOf(ys[0], ys[1])

        val maxW = sw / 16 * 16
        val maxH = sh / 16 * 16
        if (maxW < 64 || maxH < 64) return null
        var w = (((x1 - x0) * sw).toInt() / 16 * 16).coerceIn(64, maxW)
        var h = (((y1 - y0) * sh).toInt() / 16 * 16).coerceIn(64, maxH)
        var x = Math.round(x0 * sw).coerceIn(0, sw - w)
        var y = Math.round(y0 * sh).coerceIn(0, sh - h)
        x = x and 1.inv()
        y = y and 1.inv()
        if (w >= maxW && h >= maxH) return null
        return intArrayOf(x, y, w, h)
    }
}

/** Everything the DNG needs to know about the camera / the shot. Rational lists are [num, den, num, den, ...]. */
class DngMeta(
    val model: String,
    /** CFA colours of the 2x2 block in raster order: 0 = red, 1 = green, 2 = blue */
    val cfa: IntArray,
    val black: IntArray,
    val white: Int,
    val neutral: IntArray,
    val orientation: Int,
    val colorMatrix1: IntArray,
    val illuminant1: Int,
    val colorMatrix2: IntArray? = null,
    val illuminant2: Int = 0,
    val forwardMatrix1: IntArray? = null,
    val forwardMatrix2: IntArray? = null,
    val calibration1: IntArray? = null,
    val calibration2: IntArray? = null
)

/**
 * Writes a cropped, uncompressed 16-bit Bayer DNG. Android's DngCreator refuses images smaller than the sensor,
 * so a cropped RAW frame needs its own (small) TIFF/DNG writer.
 */
object CropDng {
    private const val BYTE = 1
    private const val ASCII = 2
    private const val SHORT = 3
    private const val LONG = 4
    private const val RATIONAL = 5
    private const val SRATIONAL = 10

    private class Entry(val tag: Int, val type: Int, val count: Int, val data: ByteArray)

    private fun le(n: Int, f: (ByteBuffer) -> Unit): ByteArray {
        val b = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
        f(b)
        return b.array()
    }

    private fun shorts(tag: Int, vararg v: Int) = Entry(tag, SHORT, v.size, le(v.size * 2) { b -> for (x in v) b.putShort(x.toShort()) })
    private fun longs(tag: Int, vararg v: Int) = Entry(tag, LONG, v.size, le(v.size * 4) { b -> for (x in v) b.putInt(x) })
    private fun bytes(tag: Int, vararg v: Int) = Entry(tag, BYTE, v.size, ByteArray(v.size) { v[it].toByte() })
    private fun ascii(tag: Int, s: String): Entry {
        val d = (s + "\u0000").toByteArray(Charsets.US_ASCII)
        return Entry(tag, ASCII, d.size, d)
    }
    private fun rats(tag: Int, type: Int, v: IntArray) = Entry(tag, type, v.size / 2, le(v.size * 4) { b -> for (x in v) b.putInt(x) })

    fun write(
        out: OutputStream, m: DngMeta,
        buf: ByteBuffer, rowStride: Int, pixelStride: Int,
        cx: Int, cy: Int, cw: Int, ch: Int
    ) {
        require(cw > 0 && ch > 0) { "empty crop" }
        val pixBytes = cw.toLong() * ch * 2
        val list = ArrayList<Entry>()
        list.add(longs(254, 0))
        list.add(longs(256, cw))
        list.add(longs(257, ch))
        list.add(shorts(258, 16))
        list.add(shorts(259, 1))
        list.add(shorts(262, 32803))
        list.add(ascii(272, m.model))
        list.add(longs(273, 0))                       // StripOffsets, patched below
        list.add(shorts(274, m.orientation))
        list.add(shorts(277, 1))
        list.add(longs(278, ch))
        list.add(longs(279, pixBytes.toInt()))
        list.add(shorts(284, 1))
        list.add(shorts(33421, 2, 2))
        list.add(bytes(33422, m.cfa[0], m.cfa[1], m.cfa[2], m.cfa[3]))
        list.add(bytes(50706, 1, 4, 0, 0))
        list.add(bytes(50707, 1, 1, 0, 0))
        list.add(ascii(50708, m.model))
        list.add(shorts(50713, 2, 2))
        list.add(shorts(50714, m.black[0], m.black[1], m.black[2], m.black[3]))
        list.add(longs(50717, m.white))
        list.add(rats(50721, SRATIONAL, m.colorMatrix1))
        m.colorMatrix2?.let { list.add(rats(50722, SRATIONAL, it)) }
        m.calibration1?.let { list.add(rats(50723, SRATIONAL, it)) }
        m.calibration2?.let { list.add(rats(50724, SRATIONAL, it)) }
        list.add(rats(50728, RATIONAL, m.neutral))
        list.add(shorts(50778, m.illuminant1))
        if (m.colorMatrix2 != null) list.add(shorts(50779, if (m.illuminant2 == 0) 17 else m.illuminant2))
        m.forwardMatrix1?.let { list.add(rats(50964, SRATIONAL, it)) }
        m.forwardMatrix2?.let { list.add(rats(50965, SRATIONAL, it)) }
        list.sortBy { it.tag }

        val n = list.size
        val ifdSize = 2 + 12 * n + 4
        var extra = 8 + ifdSize
        val offs = IntArray(n)
        for (i in 0 until n) {
            val e = list[i]
            val sz = e.data.size
            if (sz > 4) {
                if (extra % 2 != 0) extra++
                offs[i] = extra
                extra += sz
            }
        }
        val pixelOff = (extra + 3) / 4 * 4

        val head = ByteBuffer.allocate(pixelOff).order(ByteOrder.LITTLE_ENDIAN)
        head.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
        head.putShort(n.toShort())
        for (i in 0 until n) {
            val e = list[i]
            head.putShort(e.tag.toShort()).putShort(e.type.toShort()).putInt(e.count)
            if (e.tag == 273) {
                head.putInt(pixelOff)
            } else if (e.data.size > 4) {
                head.putInt(offs[i])
            } else {
                val v = ByteArray(4)
                System.arraycopy(e.data, 0, v, 0, e.data.size)
                head.put(v)
            }
        }
        head.putInt(0)
        for (i in 0 until n) {
            val e = list[i]
            if (e.data.size > 4) {
                head.position(offs[i])
                head.put(e.data)
            }
        }
        out.write(head.array(), 0, pixelOff)

        val src = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val row = ByteArray(cw * 2)
        for (r in 0 until ch) {
            val pos = (cy + r) * rowStride + cx * pixelStride
            if (pixelStride == 2) {
                src.limit(src.capacity())
                src.position(pos)
                src.get(row, 0, cw * 2)
            } else {
                for (i in 0 until cw) {
                    val s = src.getShort(pos + i * pixelStride).toInt()
                    row[2 * i] = s.toByte()
                    row[2 * i + 1] = (s shr 8).toByte()
                }
            }
            out.write(row, 0, row.size)
        }
    }
}
