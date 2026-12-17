// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Zero to Ship

package com.zerotoship.foldex.ui.viewer

import java.util.zip.Inflater

/**
 * TIFF の 1 ページ目を ARGB 画素にする最小限のデコーダ。Android は TIFF を読めないため自前で持つ。
 *
 * 対応: 圧縮なし / LZW / Deflate (ZIP) / PackBits / JPEG (新方式)、ストリップとタイル、
 * 白黒・グレー・パレット・RGB・CMYK、1/2/4/8/16 ビット、透明度、差分予測 (Predictor 2)。
 * 非対応 (null を返す): FAX 圧縮 (CCITT)、旧方式 JPEG、浮動小数点、BigTIFF など。
 */
internal object TiffImage {

    class Decoded(val width: Int, val height: Int, val pixels: IntArray, val sampled: Boolean)

    /** 新方式 JPEG のストリップ / タイルを画素にする手段 (端末では BitmapFactory)。w,h は画像の大きさ。 */
    fun interface JpegDecoder {
        fun decode(jpeg: ByteArray): Triple<Int, Int, IntArray>?
    }

    /** 先頭 4 バイトが TIFF の印か。 */
    fun isTiff(head: ByteArray): Boolean =
        head.size >= 4 && (
            (head[0] == 'I'.code.toByte() && head[1] == 'I'.code.toByte() && head[2] == 42.toByte() && head[3] == 0.toByte()) ||
                (head[0] == 'M'.code.toByte() && head[1] == 'M'.code.toByte() && head[2] == 0.toByte() && head[3] == 42.toByte())
            )

    /**
     * [b] を読んで、長い辺が [maxDim] 以下になるよう間引いた画素を返す。読めなければ null。
     */
    fun decode(b: ByteArray, maxDim: Int, jpeg: JpegDecoder?): Decoded? =
        runCatching { Reader(b, jpeg).decode(maxDim.coerceAtLeast(1)) }.getOrNull()

    private class Reader(private val b: ByteArray, private val jpeg: JpegDecoder?) {
        private val little = b[0] == 'I'.code.toByte()

        private fun u8(p: Int) = b[p].toInt() and 0xFF
        private fun u16(p: Int) = if (little) u8(p) or (u8(p + 1) shl 8) else (u8(p) shl 8) or u8(p + 1)
        private fun u32(p: Int): Long =
            if (little) (u16(p).toLong() or (u16(p + 2).toLong() shl 16))
            else ((u16(p).toLong() shl 16) or u16(p + 2).toLong())

        /** タグ番号 → 値の並び。 */
        private val tags = HashMap<Int, LongArray>()

        private fun tag(id: Int): LongArray? = tags[id]
        private fun tag1(id: Int, def: Long): Long = tags[id]?.firstOrNull() ?: def

        private fun readIfd() {
            if (!isTiff(b)) error("not tiff")
            val ifd = u32(4).toInt()
            val n = u16(ifd)
            for (i in 0 until n) {
                val e = ifd + 2 + i * 12
                if (e + 12 > b.size) break
                val id = u16(e)
                val type = u16(e + 2)
                val count = u32(e + 4)
                val size = when (type) {
                    1, 2, 6, 7 -> 1
                    3, 8 -> 2
                    4, 9 -> 4
                    5, 10 -> 8
                    else -> continue
                }
                if (count <= 0 || count > 1 shl 24) continue
                val total = size * count
                val at = if (total <= 4) e + 8 else u32(e + 8).toInt()
                if (at < 0 || at + total > b.size) continue
                tags[id] = LongArray(count.toInt()) { k ->
                    val p = at + k * size
                    when (size) {
                        1 -> u8(p).toLong()
                        2 -> u16(p).toLong()
                        4 -> u32(p)
                        else -> u32(p) // RATIONAL は分子だけ (ここでは使わない)
                    }
                }
            }
        }

        fun decode(maxDim: Int): Decoded? {
            readIfd()
            val w = tag1(256, 0).toInt()
            val h = tag1(257, 0).toInt()
            if (w <= 0 || h <= 0) return null
            val bpsAll = tag(258) ?: longArrayOf(1)
            val bps = bpsAll[0].toInt()
            if (bpsAll.any { it.toInt() != bps } || bps !in setOf(1, 2, 4, 8, 16)) return null
            val spp = tag1(277, 1).toInt()
            if (spp !in 1..8) return null
            if (tag1(339, 1) !in setOf(1L, 2L)) return null // 浮動小数点は非対応
            val compression = tag1(259, 1).toInt()
            var photometric = tag1(262, if (spp >= 3) 2 else 1).toInt()
            val planar = tag1(284, 1).toInt()
            val predictor = tag1(317, 1).toInt()
            val fillReversed = tag1(266, 1).toInt() == 2
            val extra = tag(338)?.firstOrNull()?.toInt() ?: 0

            if (compression !in setOf(1, 5, 7, 8, 32946, 32773)) return null
            if (compression == 7) {
                if (jpeg == null) return null
                // JPEG の中身は YCbCr でも、デコーダが RGB に直して返す。
                if (photometric == 6) photometric = 2
            }
            if (photometric !in setOf(0, 1, 2, 3, 5)) return null
            if (photometric == 3 && tag(320) == null) return null
            if (photometric == 2 && spp < 3) return null
            if (photometric == 5 && spp < 4) return null

            // 色の数 (CMYK は 4、RGB は 3、それ以外は 1) と、その後ろの透明度。
            val colorCh = when (photometric) { 2 -> 3; 5 -> 4; else -> 1 }
            val alphaCh = if (spp > colorCh && (extra == 1 || extra == 2)) colorCh else -1
            val premultiplied = extra == 1

            // 間引き: 長い辺が maxDim 以下になる整数の間隔。
            val step = maxOf(1, (maxOf(w, h) + maxDim - 1) / maxDim)
            val ow = (w + step - 1) / step
            val oh = (h + step - 1) / step
            if (ow.toLong() * oh > 64L * 1024 * 1024) return null
            // 間引いたあとの、サンプル (0..255。パレットは番号) の置き場。
            val keepCh = minOf(spp, colorCh + if (alphaCh >= 0) 1 else 0)
            val samples = ByteArray(ow * oh * keepCh)

            val tiled = tag(322) != null && tag(323) != null && tag(324) != null
            val cw: Int
            val ch: Int
            val offsets: LongArray
            val counts: LongArray?
            if (tiled) {
                cw = tag1(322, 0).toInt()
                ch = tag1(323, 0).toInt()
                offsets = tag(324)!!
                counts = tag(325)
            } else {
                cw = w
                ch = tag1(278, h.toLong()).coerceIn(1, h.toLong()).toInt()
                offsets = tag(273) ?: return null
                counts = tag(279)
            }
            if (cw <= 0 || ch <= 0) return null
            val across = (w + cw - 1) / cw
            val down = (h + ch - 1) / ch
            val planes = if (planar == 2) spp else 1
            val sppInChunk = if (planar == 2) 1 else spp
            val rowBytes = (cw.toLong() * bps * sppInChunk + 7) / 8
            if (rowBytes > Int.MAX_VALUE / 2) return null

            val jpegTables = tag(347)?.let { t -> ByteArray(t.size) { t[it].toByte() } }

            for (plane in 0 until planes) {
                for (cy in 0 until down) {
                    for (cx in 0 until across) {
                        val idx = (plane * down + cy) * across + cx
                        if (idx >= offsets.size) continue
                        val off = offsets[idx].toInt()
                        val len = counts?.getOrNull(idx)?.toInt() ?: (b.size - off)
                        if (off < 0 || len <= 0 || off + len > b.size) continue
                        val x0 = cx * cw
                        val y0 = cy * ch
                        // ストリップの最後は行が少ない。タイルは常に満杯の大きさ。
                        val rows = if (tiled) ch else minOf(ch, h - y0)

                        if (compression == 7) {
                            val img = jpeg!!.decode(mergeJpeg(jpegTables, off, len)) ?: continue
                            val (jw, jh, px) = img
                            for (yy in 0 until minOf(jh, rows)) {
                                val y = y0 + yy
                                if (y >= h || y % step != 0) continue
                                for (xx in 0 until minOf(jw, cw)) {
                                    val x = x0 + xx
                                    if (x >= w || x % step != 0) continue
                                    val c = px[yy * jw + xx]
                                    val o = ((y / step) * ow + x / step) * keepCh
                                    if (colorCh == 1) {
                                        samples[o] = ((c shr 8) and 0xFF).toByte()
                                    } else {
                                        samples[o] = (c shr 16).toByte()
                                        samples[o + 1] = (c shr 8).toByte()
                                        samples[o + 2] = c.toByte()
                                    }
                                }
                            }
                            continue
                        }

                        val need = (rowBytes * rows).toInt()
                        val raw = when (compression) {
                            1 -> b.copyOfRange(off, minOf(off + maxOf(len, need), b.size))
                            5 -> lzw(off, len, need)
                            8, 32946 -> inflate(off, len, need)
                            32773 -> packBits(off, len, need)
                            else -> null
                        } ?: continue
                        if (fillReversed) for (i in raw.indices) raw[i] = reverseBits(raw[i])
                        val chunk = if (raw.size >= need) raw else raw.copyOf(need)
                        if (predictor == 2) undoPredictor(chunk, cw, rows, rowBytes.toInt(), sppInChunk, bps)

                        for (yy in 0 until rows) {
                            val y = y0 + yy
                            if (y >= h || y % step != 0) continue
                            val rowStart = yy * rowBytes.toInt()
                            for (xx in 0 until cw) {
                                val x = x0 + xx
                                if (x >= w) break
                                if (x % step != 0) continue
                                val o = ((y / step) * ow + x / step) * keepCh
                                for (s in 0 until sppInChunk) {
                                    val sampleIndex = if (planar == 2) plane else s
                                    if (sampleIndex >= keepCh) continue
                                    val v = sample(chunk, rowStart, xx * sppInChunk + s, bps)
                                    samples[o + sampleIndex] = normalize(v, bps, photometric == 3).toByte()
                                }
                            }
                        }
                    }
                }
            }

            val colorMap = tag(320)
            val pixels = IntArray(ow * oh)
            for (i in 0 until ow * oh) {
                val o = i * keepCh
                fun s(k: Int) = samples[o + k].toInt() and 0xFF
                var a = if (alphaCh >= 0) s(alphaCh) else 255
                var r: Int
                var g: Int
                var bl: Int
                when (photometric) {
                    0 -> { r = 255 - s(0); g = r; bl = r }
                    1 -> { r = s(0); g = r; bl = r }
                    3 -> {
                        val n = 1 shl bps
                        val k = s(0)
                        val cm = colorMap!!
                        r = ((cm.getOrNull(k) ?: 0) shr 8).toInt()
                        g = ((cm.getOrNull(n + k) ?: 0) shr 8).toInt()
                        bl = ((cm.getOrNull(2 * n + k) ?: 0) shr 8).toInt()
                    }
                    5 -> {
                        val k = 255 - s(3)
                        r = (255 - s(0)) * k / 255
                        g = (255 - s(1)) * k / 255
                        bl = (255 - s(2)) * k / 255
                    }
                    else -> { r = s(0); g = s(1); bl = s(2) }
                }
                if (premultiplied && a in 1..254) {
                    r = minOf(255, r * 255 / a)
                    g = minOf(255, g * 255 / a)
                    bl = minOf(255, bl * 255 / a)
                } else if (premultiplied && a == 0) {
                    a = 0
                }
                pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or bl
            }
            return Decoded(ow, oh, pixels, step > 1)
        }

        /** 行 [rowStart] の [index] 番目のサンプル (生の値)。 */
        private fun sample(chunk: ByteArray, rowStart: Int, index: Int, bps: Int): Int = when (bps) {
            8 -> chunk[rowStart + index].toInt() and 0xFF
            16 -> {
                val p = rowStart + index * 2
                val hi = chunk[if (little) p + 1 else p].toInt() and 0xFF
                val lo = chunk[if (little) p else p + 1].toInt() and 0xFF
                (hi shl 8) or lo
            }
            else -> {
                val bit = index * bps
                val byte = chunk[rowStart + bit / 8].toInt() and 0xFF
                (byte shr (8 - bps - bit % 8)) and ((1 shl bps) - 1)
            }
        }

        /** 0..255 にそろえる。パレットの番号はそのまま。 */
        private fun normalize(v: Int, bps: Int, palette: Boolean): Int = when {
            palette -> v and 0xFF
            bps == 16 -> v shr 8
            bps == 8 -> v
            else -> v * 255 / ((1 shl bps) - 1)
        }

        private fun undoPredictor(c: ByteArray, cw: Int, rows: Int, rowBytes: Int, spp: Int, bps: Int) {
            for (r in 0 until rows) {
                val s = r * rowBytes
                when (bps) {
                    8 -> for (i in spp until cw * spp) {
                        c[s + i] = (c[s + i] + c[s + i - spp]).toByte()
                    }
                    16 -> for (i in spp until cw * spp) {
                        val cur = sample(c, s, i, 16)
                        val prev = sample(c, s, i - spp, 16)
                        val v = (cur + prev) and 0xFFFF
                        val p = s + i * 2
                        if (little) { c[p] = v.toByte(); c[p + 1] = (v shr 8).toByte() }
                        else { c[p] = (v shr 8).toByte(); c[p + 1] = v.toByte() }
                    }
                }
            }
        }

        /** TIFF の LZW (上位ビットから詰める・コード幅が 1 つ早く増える方式)。 */
        private fun lzw(off: Int, len: Int, need: Int): ByteArray? {
            val out = java.io.ByteArrayOutputStream(need)
            val table = arrayOfNulls<ByteArray>(4096)
            for (i in 0 until 256) table[i] = byteArrayOf(i.toByte())
            var next = 258
            var width = 9
            var prev: ByteArray? = null
            var p = off
            val end = off + len
            var buf = 0L
            var bits = 0
            while (out.size() < need) {
                // width ビットを上位から読む。
                while (bits < width && p < end) {
                    buf = (buf shl 8) or (b[p++].toLong() and 0xFF)
                    bits += 8
                }
                if (bits < width) break
                val code = ((buf ushr (bits - width)) and ((1L shl width) - 1)).toInt()
                bits -= width
                if (code == 257) break
                if (code == 256) {
                    next = 258
                    width = 9
                    prev = null
                    continue
                }
                val entry: ByteArray = when {
                    code < next && table[code] != null -> table[code]!!
                    code == next && prev != null -> prev + prev[0]
                    else -> return if (out.size() > 0) out.toByteArray() else null
                }
                out.write(entry)
                if (prev != null && next < 4096) {
                    table[next++] = prev + entry[0]
                }
                prev = entry
                width = when {
                    next >= 2047 -> 12
                    next >= 1023 -> 11
                    next >= 511 -> 10
                    else -> 9
                }
            }
            return out.toByteArray()
        }

        private fun inflate(off: Int, len: Int, need: Int): ByteArray? {
            val inf = Inflater()
            return try {
                inf.setInput(b, off, len)
                val out = ByteArray(need)
                var n = 0
                while (n < need && !inf.finished()) {
                    val r = inf.inflate(out, n, need - n)
                    if (r == 0 && (inf.needsInput() || inf.needsDictionary())) break
                    n += r
                }
                out
            } catch (_: Exception) {
                null
            } finally {
                inf.end()
            }
        }

        private fun packBits(off: Int, len: Int, need: Int): ByteArray {
            val out = ByteArray(need)
            var p = off
            var o = 0
            val end = off + len
            while (p < end && o < need) {
                val n = b[p++].toInt()
                when {
                    n >= 0 -> {
                        val cnt = minOf(n + 1, need - o, end - p)
                        System.arraycopy(b, p, out, o, cnt)
                        p += n + 1
                        o += cnt
                    }
                    n != -128 -> {
                        if (p >= end) break
                        val v = b[p++]
                        val cnt = minOf(1 - n, need - o)
                        out.fill(v, o, o + cnt)
                        o += cnt
                    }
                }
            }
            return out
        }

        /** 共通の表 (JPEGTables) と、ストリップの JPEG をつないで 1 つの JPEG にする。 */
        private fun mergeJpeg(tables: ByteArray?, off: Int, len: Int): ByteArray {
            val strip = b.copyOfRange(off, off + len)
            if (tables == null || tables.size < 4) return strip
            // 表の末尾の EOI (FFD9) と、ストリップ先頭の SOI (FFD8) を落としてつなぐ。
            val t = if (tables[tables.size - 2] == 0xFF.toByte() && tables[tables.size - 1] == 0xD9.toByte()) {
                tables.copyOf(tables.size - 2)
            } else {
                tables
            }
            val s = if (strip.size >= 2 && strip[0] == 0xFF.toByte() && strip[1] == 0xD8.toByte()) {
                strip.copyOfRange(2, strip.size)
            } else {
                strip
            }
            return t + s
        }

        private fun reverseBits(x: Byte): Byte = (Integer.reverse(x.toInt() and 0xFF) ushr 24).toByte()
    }
}
