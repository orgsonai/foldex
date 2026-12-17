// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Zero to Ship

package com.zerotoship.foldex.ui.viewer

/**
 * GIF を 1 コマずつ取り出すための最小限のデコーダ。
 *
 * Coil の GIF 対応 (coil-gif) は「流しっぱなし」の再生しかできず、一時停止・コマ送り・
 * 任意のコマへの移動ができない。ビューアでコマ送りをするため、自前で読む。
 *
 * [parse] で全体を 1 回なめて各コマの位置・待ち時間・重ね方だけを集め、LZW は
 * [decodeFrame] で必要になったコマだけ解く。重ね合わせは [AnimRenderer] が行う。
 */
internal class GifAnimation private constructor(
    private val bytes: ByteArray,
    override val width: Int,
    override val height: Int,
    private val globalColors: IntArray?,
    private val data: List<FrameData>,
    override val frames: List<AnimFrame>,
) : AnimatedImage {

    private class FrameData(
        val interlaced: Boolean,
        val localColors: IntArray?,
        /** 透明にする色番号。無ければ -1。 */
        val transparentIndex: Int,
        /** LZW の最小コードサイズのバイト位置。 */
        val dataStart: Int,
    )

    // LZW 用の作業領域 (使い回す)。decodeFrame は AnimRenderer から 1 本のスレッドでしか呼ばれない。
    private val prefix = ShortArray(4096)
    private val suffix = ByteArray(4096)
    private val pixelStack = ByteArray(4097)
    private var indices = ByteArray(0)

    override fun decodeFrame(index: Int, out: IntArray): Boolean {
        val f = frames[index]
        val d = data[index]
        val colors = d.localColors ?: globalColors ?: return false
        val n = f.w * f.h
        if (indices.size < n) indices = ByteArray(n)
        val decoded = decodeLzw(d.dataStart, n)
        val trans = d.transparentIndex
        // インターレースは 4 回に分けて行が並んでいる (0,8,16.. / 4,12.. / 2,6.. / 1,3..)。
        val passStarts = intArrayOf(0, 4, 2, 1)
        val passSteps = intArrayOf(8, 8, 4, 2)
        var pass = 0
        var line = 0
        for (row in 0 until f.h) {
            val r = if (d.interlaced) {
                while (line >= f.h && pass < 3) {
                    pass++
                    line = passStarts[pass]
                }
                val cur = line
                line += passSteps[pass]
                cur
            } else {
                row
            }
            val src = row * f.w
            val dst = r * f.w
            for (col in 0 until f.w) {
                val s = src + col
                // 途中で切れているコマの残りは透明にする。
                val ci = if (s < decoded) indices[s].toInt() and 0xFF else -1
                out[dst + col] = if (ci < 0 || ci == trans || ci >= colors.size) 0 else colors[ci]
            }
        }
        return true
    }

    /** [start] から LZW を解いて [indices] に色番号を入れる。解けた数を返す。 */
    private fun decodeLzw(start: Int, npix: Int): Int {
        val b = bytes
        var pos = start
        if (pos >= b.size) return 0
        val dataSize = b[pos++].toInt() and 0xFF
        if (dataSize !in 1..11) return 0
        val clear = 1 shl dataSize
        val eoi = clear + 1
        var available = clear + 2
        var codeSize = dataSize + 1
        var codeMask = (1 shl codeSize) - 1
        for (c in 0 until clear) {
            prefix[c] = 0
            suffix[c] = c.toByte()
        }
        var oldCode = -1
        var first = 0
        var datum = 0
        var bits = 0
        var blockRemain = 0
        var out = 0
        while (out < npix) {
            if (bits < codeSize) {
                if (blockRemain == 0) {
                    if (pos >= b.size) break
                    blockRemain = b[pos++].toInt() and 0xFF
                    if (blockRemain == 0) break
                }
                if (pos >= b.size) break
                datum = datum or ((b[pos++].toInt() and 0xFF) shl bits)
                bits += 8
                blockRemain--
                continue
            }
            var code = datum and codeMask
            datum = datum ushr codeSize
            bits -= codeSize
            if (code == clear) {
                codeSize = dataSize + 1
                codeMask = (1 shl codeSize) - 1
                available = clear + 2
                oldCode = -1
                continue
            }
            if (code == eoi) break
            if (oldCode == -1) {
                if (code >= clear) break // 壊れている
                indices[out++] = suffix[code]
                oldCode = code
                first = code
                continue
            }
            if (code > available) break // 壊れている
            val inCode = code
            var top = 0
            if (code == available) {
                pixelStack[top++] = first.toByte()
                code = oldCode
            }
            while (code >= clear) {
                if (top >= 4096) return out
                pixelStack[top++] = suffix[code]
                code = prefix[code].toInt()
            }
            first = suffix[code].toInt() and 0xFF
            pixelStack[top++] = first.toByte()
            if (available < 4096) {
                prefix[available] = oldCode.toShort()
                suffix[available] = first.toByte()
                available++
                if (available and codeMask == 0 && available < 4096) {
                    codeSize++
                    codeMask += available
                }
            }
            oldCode = inCode
            while (top > 0 && out < npix) indices[out++] = pixelStack[--top]
        }
        return out
    }

    companion object {
        /** 壊れていて読めないときは null。 */
        fun parse(bytes: ByteArray): GifAnimation? = runCatching { parseOrThrow(bytes) }.getOrNull()

        private fun parseOrThrow(b: ByteArray): GifAnimation? {
            if (b.size < 13) return null
            val sig = String(b, 0, 6, Charsets.US_ASCII)
            if (sig != "GIF87a" && sig != "GIF89a") return null
            fun u8(p: Int) = b[p].toInt() and 0xFF
            fun u16(p: Int) = u8(p) or (u8(p + 1) shl 8)

            val width = u16(6)
            val height = u16(8)
            if (width <= 0 || height <= 0 || width.toLong() * height > AnimatedImage.MAX_PIXELS) return null
            val packed = u8(10)
            var pos = 13
            var gct: IntArray? = null
            if (packed and 0x80 != 0) {
                val n = 2 shl (packed and 7)
                gct = readColors(b, pos, n)
                pos += n * 3
            }

            fun skipSubBlocks() {
                while (pos < b.size) {
                    val len = u8(pos++)
                    if (len == 0) return
                    pos += len
                }
            }

            val frames = ArrayList<AnimFrame>()
            val data = ArrayList<FrameData>()
            var disposal = 0
            var delayMs = 0
            var transparent = -1
            loop@ while (pos < b.size) {
                when (u8(pos++)) {
                    0x21 -> { // 拡張ブロック
                        if (pos >= b.size) break@loop
                        val label = u8(pos++)
                        if (label == 0xF9 && pos + 5 < b.size) {
                            val size = u8(pos)
                            val p = u8(pos + 1)
                            disposal = (p shr 2) and 7
                            delayMs = u16(pos + 2) * 10
                            transparent = if (p and 1 != 0) u8(pos + 4) else -1
                            pos += 1 + size
                        }
                        skipSubBlocks()
                    }
                    0x2C -> { // 画像 (1 コマ)
                        if (pos + 9 > b.size) break@loop
                        val fx = u16(pos)
                        val fy = u16(pos + 2)
                        val fw = u16(pos + 4)
                        val fh = u16(pos + 6)
                        val fp = u8(pos + 8)
                        pos += 9
                        var lct: IntArray? = null
                        if (fp and 0x80 != 0) {
                            val n = 2 shl (fp and 7)
                            if (pos + n * 3 > b.size) break@loop
                            lct = readColors(b, pos, n)
                            pos += n * 3
                        }
                        val dataStart = pos
                        pos++ // LZW 最小コードサイズ
                        skipSubBlocks()
                        if (fw > 0 && fh > 0 && fw.toLong() * fh <= AnimatedImage.MAX_PIXELS) {
                            frames += AnimFrame(
                                x = fx, y = fy, w = fw, h = fh,
                                delayMs = AnimFrame.normalizeDelay(delayMs),
                                dispose = when (disposal) {
                                    2 -> AnimFrame.DISPOSE_BACKGROUND
                                    3 -> AnimFrame.DISPOSE_PREVIOUS
                                    else -> AnimFrame.DISPOSE_NONE
                                },
                                blend = true,
                            )
                            data += FrameData(
                                interlaced = fp and 0x40 != 0,
                                localColors = lct,
                                transparentIndex = transparent,
                                dataStart = dataStart,
                            )
                        }
                        disposal = 0
                        delayMs = 0
                        transparent = -1
                    }
                    0x3B -> break@loop // 終端
                    else -> break@loop // 想定外のバイト。読めたところまでで打ち切る
                }
            }
            if (frames.isEmpty()) return null
            return GifAnimation(b, width, height, gct, data, frames)
        }

        private fun readColors(b: ByteArray, pos: Int, n: Int): IntArray {
            val out = IntArray(n)
            for (i in 0 until n) {
                val p = pos + i * 3
                if (p + 2 >= b.size) break
                out[i] = (0xFF shl 24) or
                    ((b[p].toInt() and 0xFF) shl 16) or
                    ((b[p + 1].toInt() and 0xFF) shl 8) or
                    (b[p + 2].toInt() and 0xFF)
            }
            return out
        }
    }
}
