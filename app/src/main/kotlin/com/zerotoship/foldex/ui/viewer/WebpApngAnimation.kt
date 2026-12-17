// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Zero to Ship

package com.zerotoship.foldex.ui.viewer

import java.util.zip.CRC32

/**
 * 1 コマぶんの「単独の画像ファイル」を画素にする手段。端末では BitmapFactory を使う。
 * [out] の先頭から [w] * [h] 個、透明度つき ARGB (乗算済みではない) を書き込む。
 */
internal fun interface FrameFileDecoder {
    fun decode(file: ByteArray, w: Int, h: Int, out: IntArray): Boolean
}

/**
 * アニメーション WebP / APNG に共通の作り: 各コマを単独の画像ファイルに組み直し、
 * 端末の画像デコーダで画素にする。コマ送りのために自前で分解している
 * (端末の AnimatedImageDrawable は流しっぱなししかできない)。
 */
internal abstract class SplitFrameAnimation(
    override val width: Int,
    override val height: Int,
    override val frames: List<AnimFrame>,
    private val decoder: FrameFileDecoder,
) : AnimatedImage {
    /** [index] コマ目だけを収めた単独の画像ファイル。 */
    abstract fun frameFile(index: Int): ByteArray

    override fun decodeFrame(index: Int, out: IntArray): Boolean {
        val f = frames[index]
        return runCatching { decoder.decode(frameFile(index), f.w, f.h, out) }.getOrDefault(false)
    }
}

/**
 * アニメーション WebP。RIFF の ANMF チャンクを 1 コマずつ取り出す。
 * 仕様: https://developers.google.com/speed/webp/docs/riff_container
 */
internal class WebpAnimation private constructor(
    private val bytes: ByteArray,
    width: Int,
    height: Int,
    frames: List<AnimFrame>,
    /** 各コマの画像データ (ANMF の中の ALPH / VP8 / VP8L チャンク) の [開始, 終了)。 */
    private val ranges: List<IntRange>,
    private val hasAlph: List<Boolean>,
    decoder: FrameFileDecoder,
) : SplitFrameAnimation(width, height, frames, decoder) {

    override fun frameFile(index: Int): ByteArray {
        val r = ranges[index]
        val body = bytes.copyOfRange(r.first, r.last + 1)
        val f = frames[index]
        val chunks = if (hasAlph[index]) {
            // 透明度が別チャンク (ALPH) のときは、拡張形式 (VP8X) の見出しを付けないと読めない。
            val vp8x = ByteArray(18)
            "VP8X".toByteArray(Charsets.US_ASCII).copyInto(vp8x, 0)
            putLe32(vp8x, 4, 10)
            vp8x[8] = 0x10 // 透明度あり
            putLe24(vp8x, 12, f.w - 1)
            putLe24(vp8x, 15, f.h - 1)
            vp8x + body
        } else {
            body
        }
        val out = ByteArray(12 + chunks.size)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        putLe32(out, 4, 4 + chunks.size)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        chunks.copyInto(out, 12)
        return out
    }

    companion object {
        /** アニメーションでない・壊れているときは null。 */
        fun parse(b: ByteArray, decoder: FrameFileDecoder): WebpAnimation? =
            runCatching { parseOrThrow(b, decoder) }.getOrNull()

        private fun parseOrThrow(b: ByteArray, decoder: FrameFileDecoder): WebpAnimation? {
            if (b.size < 30 || fourcc(b, 0) != "RIFF" || fourcc(b, 8) != "WEBP") return null
            val end = minOf(b.size, 8 + le32(b, 4))
            var pos = 12
            var width = 0
            var height = 0
            var animated = false
            val frames = ArrayList<AnimFrame>()
            val ranges = ArrayList<IntRange>()
            val alph = ArrayList<Boolean>()
            while (pos + 8 <= end) {
                val id = fourcc(b, pos)
                val size = le32(b, pos + 4)
                val data = pos + 8
                if (size < 0 || data + size > end) break
                when (id) {
                    "VP8X" -> {
                        if (size < 10) return null
                        animated = b[data].toInt() and 0x02 != 0
                        width = le24(b, data + 4) + 1
                        height = le24(b, data + 7) + 1
                    }
                    "ANMF" -> if (size >= 16) {
                        val fx = le24(b, data) * 2
                        val fy = le24(b, data + 3) * 2
                        val fw = le24(b, data + 6) + 1
                        val fh = le24(b, data + 9) + 1
                        val dur = le24(b, data + 12)
                        val flags = b[data + 15].toInt()
                        // 中のチャンクのうち、画像に要る ALPH / VP8 / VP8L だけを集める。
                        var p = data + 16
                        val fEnd = data + size
                        var first = -1
                        var last = -1
                        var hasAlph = false
                        while (p + 8 <= fEnd) {
                            val cid = fourcc(b, p)
                            val csz = le32(b, p + 4)
                            if (csz < 0) break
                            val cEnd = minOf(fEnd, p + 8 + csz + (csz and 1))
                            if (cid == "ALPH" || cid == "VP8 " || cid == "VP8L") {
                                if (first < 0) first = p
                                last = cEnd - 1
                                if (cid == "ALPH") hasAlph = true
                            }
                            p = cEnd
                        }
                        if (first >= 0 && fw.toLong() * fh <= AnimatedImage.MAX_PIXELS) {
                            frames += AnimFrame(
                                x = fx, y = fy, w = fw, h = fh,
                                delayMs = AnimFrame.normalizeDelay(dur),
                                dispose = if (flags and 0x01 != 0) AnimFrame.DISPOSE_BACKGROUND else AnimFrame.DISPOSE_NONE,
                                blend = flags and 0x02 == 0,
                            )
                            ranges += first..last
                            alph += hasAlph
                        }
                    }
                }
                pos = data + size + (size and 1)
            }
            if (!animated || frames.size < 2 || width <= 0 || height <= 0) return null
            if (width.toLong() * height > AnimatedImage.MAX_PIXELS) return null
            return WebpAnimation(b, width, height, frames, ranges, alph, decoder)
        }

        private fun fourcc(b: ByteArray, p: Int) = String(b, p, 4, Charsets.US_ASCII)
        private fun le24(b: ByteArray, p: Int) =
            (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8) or ((b[p + 2].toInt() and 0xFF) shl 16)
        private fun le32(b: ByteArray, p: Int) = le24(b, p) or ((b[p + 3].toInt() and 0xFF) shl 24)
        private fun putLe24(b: ByteArray, p: Int, v: Int) {
            b[p] = v.toByte(); b[p + 1] = (v shr 8).toByte(); b[p + 2] = (v shr 16).toByte()
        }
        private fun putLe32(b: ByteArray, p: Int, v: Int) {
            putLe24(b, p, v); b[p + 3] = (v shr 24).toByte()
        }
    }
}

/**
 * APNG (動く PNG)。fcTL / fdAT チャンクを 1 コマずつ普通の PNG に組み直す。
 * 仕様: https://wiki.mozilla.org/APNG_Specification
 */
internal class ApngAnimation private constructor(
    width: Int,
    height: Int,
    frames: List<AnimFrame>,
    /** IHDR の幅・高さ以外 (ビット深度・色の種類など 5 バイト)。 */
    private val ihdrTail: ByteArray,
    /** 最初の画像データより前にある、各コマにも要るチャンク (PLTE / tRNS / gAMA など)。 */
    private val sharedChunks: ByteArray,
    /** 各コマの画像データ (IDAT / fdAT から取り出した中身) の並び。 */
    private val data: List<List<ByteArray>>,
    decoder: FrameFileDecoder,
) : SplitFrameAnimation(width, height, frames, decoder) {

    override fun frameFile(index: Int): ByteArray {
        val f = frames[index]
        val out = java.io.ByteArrayOutputStream()
        out.write(PNG_SIGNATURE)
        val ihdr = ByteArray(13)
        putBe32(ihdr, 0, f.w)
        putBe32(ihdr, 4, f.h)
        ihdrTail.copyInto(ihdr, 8)
        writeChunk(out, "IHDR", ihdr)
        out.write(sharedChunks)
        for (d in data[index]) writeChunk(out, "IDAT", d)
        writeChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    companion object {
        private val PNG_SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

        /** アニメーションでない・壊れているときは null。 */
        fun parse(b: ByteArray, decoder: FrameFileDecoder): ApngAnimation? =
            runCatching { parseOrThrow(b, decoder) }.getOrNull()

        /** 先頭の [b] (ファイルの一部でよい) に acTL があれば APNG とみなす。 */
        fun looksAnimated(b: ByteArray): Boolean {
            if (b.size < 16 || !b.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE)) return false
            var pos = 8
            while (pos + 8 <= b.size) {
                val len = be32(b, pos)
                when (String(b, pos + 4, 4, Charsets.US_ASCII)) {
                    "acTL" -> return true
                    "IDAT", "IEND" -> return false
                }
                if (len < 0) return false
                pos += 12 + len
            }
            return false
        }

        private fun parseOrThrow(b: ByteArray, decoder: FrameFileDecoder): ApngAnimation? {
            if (!looksAnimated(b)) return null
            var pos = 8
            var width = 0
            var height = 0
            var ihdrTail: ByteArray? = null
            val shared = java.io.ByteArrayOutputStream()
            var seenImageData = false

            class Pending(val fc: ByteArray, val parts: ArrayList<ByteArray> = ArrayList())
            val done = ArrayList<Pending>()
            var current: Pending? = null

            while (pos + 12 <= b.size) {
                val len = be32(b, pos)
                if (len < 0 || pos + 12 + len > b.size) break
                val type = String(b, pos + 4, 4, Charsets.US_ASCII)
                val d = pos + 8
                when (type) {
                    "IHDR" -> {
                        width = be32(b, d)
                        height = be32(b, d + 4)
                        ihdrTail = b.copyOfRange(d + 8, d + 13)
                    }
                    "acTL" -> Unit
                    "fcTL" -> {
                        current?.let { done += it }
                        current = Pending(b.copyOfRange(d, d + len))
                    }
                    "IDAT" -> {
                        seenImageData = true
                        // fcTL より前の IDAT は「アニメーションに含まれない既定の画像」なので使わない。
                        current?.parts?.add(b.copyOfRange(d, d + len))
                    }
                    "fdAT" -> {
                        seenImageData = true
                        current?.parts?.add(b.copyOfRange(d + 4, d + len)) // 先頭 4 バイトは通し番号
                    }
                    "IEND" -> break
                    else -> if (!seenImageData) {
                        // PLTE・tRNS・gAMA などは各コマの PNG にもそのまま入れる。
                        shared.write(b, pos, 12 + len)
                    }
                }
                pos += 12 + len
            }
            current?.let { done += it }
            val tail = ihdrTail ?: return null
            if (width <= 0 || height <= 0 || width.toLong() * height > AnimatedImage.MAX_PIXELS) return null

            val frames = ArrayList<AnimFrame>()
            val data = ArrayList<List<ByteArray>>()
            for (p in done) {
                if (p.parts.isEmpty() || p.fc.size < 26) continue
                val fc = p.fc
                val fw = be32(fc, 4)
                val fh = be32(fc, 8)
                val fx = be32(fc, 12)
                val fy = be32(fc, 16)
                val num = ((fc[20].toInt() and 0xFF) shl 8) or (fc[21].toInt() and 0xFF)
                val den = (((fc[22].toInt() and 0xFF) shl 8) or (fc[23].toInt() and 0xFF)).let { if (it == 0) 100 else it }
                var dispose = when (fc[24].toInt()) {
                    1 -> AnimFrame.DISPOSE_BACKGROUND
                    2 -> AnimFrame.DISPOSE_PREVIOUS
                    else -> AnimFrame.DISPOSE_NONE
                }
                // 先頭コマの「前に戻す」は「透明に戻す」として扱う (仕様どおり)。
                if (frames.isEmpty() && dispose == AnimFrame.DISPOSE_PREVIOUS) dispose = AnimFrame.DISPOSE_BACKGROUND
                if (fw <= 0 || fh <= 0 || fx < 0 || fy < 0 || fw.toLong() * fh > AnimatedImage.MAX_PIXELS) continue
                frames += AnimFrame(
                    x = fx, y = fy, w = fw, h = fh,
                    delayMs = AnimFrame.normalizeDelay(num * 1000 / den),
                    dispose = dispose,
                    blend = fc[25].toInt() == 1,
                )
                data += p.parts
            }
            if (frames.size < 2) return null
            return ApngAnimation(width, height, frames, tail, shared.toByteArray(), data, decoder)
        }

        private fun be32(b: ByteArray, p: Int) =
            ((b[p].toInt() and 0xFF) shl 24) or ((b[p + 1].toInt() and 0xFF) shl 16) or
                ((b[p + 2].toInt() and 0xFF) shl 8) or (b[p + 3].toInt() and 0xFF)

        private fun putBe32(b: ByteArray, p: Int, v: Int) {
            b[p] = (v shr 24).toByte(); b[p + 1] = (v shr 16).toByte(); b[p + 2] = (v shr 8).toByte(); b[p + 3] = v.toByte()
        }

        private fun writeChunk(out: java.io.ByteArrayOutputStream, type: String, data: ByteArray) {
            val head = ByteArray(8)
            putBe32(head, 0, data.size)
            type.toByteArray(Charsets.US_ASCII).copyInto(head, 4)
            out.write(head)
            out.write(data)
            val crc = CRC32()
            crc.update(head, 4, 4)
            crc.update(data)
            val c = ByteArray(4)
            putBe32(c, 0, crc.value.toInt())
            out.write(c)
        }
    }
}
