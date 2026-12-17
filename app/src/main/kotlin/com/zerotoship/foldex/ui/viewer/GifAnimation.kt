// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Zero to Ship

package com.zerotoship.foldex.ui.viewer

/**
 * GIF を 1 コマずつ取り出すための最小限のデコーダ。
 *
 * Coil の GIF 対応 (coil-gif) は「流しっぱなし」の再生しかできず、一時停止・コマ送り・
 * 任意のコマへの移動ができない。ビューアでコマ送りをするため、自前で読む。
 *
 * - [parse] で全体を 1 回なめて、各コマの位置・待ち時間・重ね方だけを集める (LZW はまだ解かない)。
 * - [GifRenderer] が必要になったコマだけ LZW を解いて合成する。
 */
internal class GifAnimation private constructor(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
    val globalColors: IntArray?,
    val frames: List<Frame>,
) {
    class Frame(
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val interlaced: Boolean,
        val localColors: IntArray?,
        /** 透明にする色番号。無ければ -1。 */
        val transparentIndex: Int,
        /** 表示後の後始末 (0/1: そのまま, 2: 背景に戻す, 3: 前の状態に戻す)。 */
        val disposal: Int,
        val delayMs: Int,
        /** LZW の最小コードサイズのバイト位置。 */
        val dataStart: Int,
    )

    val totalDurationMs: Long get() = frames.sumOf { it.delayMs.toLong() }

    companion object {
        /** 画面の画素数の上限 (4M 画素 ≒ 2000x2000)。作業用に 1 枚 16 MB の画素を数枚持つので、これを超える GIF は静止画で出す。 */
        private const val MAX_PIXELS = 4 * 1024 * 1024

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
            if (width <= 0 || height <= 0 || width.toLong() * height > MAX_PIXELS) return null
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

            val frames = ArrayList<Frame>()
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
                        if (fw > 0 && fh > 0 && fw.toLong() * fh <= MAX_PIXELS) {
                            frames += Frame(
                                x = fx, y = fy, w = fw, h = fh,
                                interlaced = fp and 0x40 != 0,
                                localColors = lct,
                                transparentIndex = transparent,
                                disposal = disposal,
                                // 0〜10ms は各ブラウザと同じく 100ms として扱う (速すぎて見えないため)。
                                delayMs = if (delayMs <= 10) 100 else delayMs,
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
            return GifAnimation(b, width, height, gct, frames)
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

/**
 * [GifAnimation] の任意のコマを ARGB 画素 ([display]) に組み立てる。
 *
 * GIF は「前のコマの上に次のコマを重ねる」形式なので、N コマ目を出すには 0〜N コマ目を順に
 * 重ねる必要がある。前へ戻るたびに先頭からやり直すと重いので、途中の状態をいくつか
 * 控えておき ([checkpoints])、そこから組み立て直す。
 *
 * スレッド安全ではない。呼び出し側で 1 本に絞ること。
 */
internal class GifRenderer(private val gif: GifAnimation) {
    private val w = gif.width
    private val h = gif.height

    /** 次のコマを重ねる前の画面 (= 前のコマの後始末が済んだ状態)。 */
    private var base = IntArray(w * h)
    /** [base] の上に次に重ねるコマ番号。 */
    private var nextIndex = 0

    /** 直近に組み立てたコマの画素。 */
    val display = IntArray(w * h)
    var displayedIndex = -1
        private set

    /** コマ番号 → そのコマを重ねる前の [base]。 */
    private val checkpoints = HashMap<Int, IntArray>()
    private val checkpointInterval: Int = run {
        val frameBytes = w.toLong() * h * 4
        val total = frameBytes * gif.frames.size
        // 控えの合計を 24 MB 程度に抑える。
        ((total + CHECKPOINT_BUDGET - 1) / CHECKPOINT_BUDGET).toInt().coerceAtLeast(1)
    }

    // LZW 用の作業領域 (使い回す)。
    private val prefix = ShortArray(4096)
    private val suffix = ByteArray(4096)
    private val pixelStack = ByteArray(4097)
    private var indices = ByteArray(0)

    /** [index] コマ目を [display] に組み立てる。 */
    fun render(index: Int) {
        val target = index.coerceIn(0, gif.frames.lastIndex)
        if (target == displayedIndex) return
        if (target < nextIndex || target - nextIndex > checkpointInterval) {
            // 戻る / 遠くへ飛ぶ: target 以下で一番近い控えから組み立て直す。
            val cp = (target downTo 1).firstOrNull { it % checkpointInterval == 0 && checkpoints.containsKey(it) }
            if (cp != null && (target < nextIndex || cp > nextIndex)) {
                checkpoints[cp]!!.copyInto(base)
                nextIndex = cp
            } else if (target < nextIndex) {
                base.fill(0)
                nextIndex = 0
            }
        }
        // 最後のコマを重ねると nextIndex は 0 に戻るので、「target を重ねたら終わり」で止める。
        while (true) {
            val i = nextIndex
            drawNext(store = i == target)
            if (i == target) break
        }
    }

    private fun drawNext(store: Boolean) {
        val i = nextIndex
        if (i > 0 && i % checkpointInterval == 0 && !checkpoints.containsKey(i)) {
            checkpoints[i] = base.copyOf()
        }
        val f = gif.frames[i]
        val restore = if (f.disposal == 3) base.copyOf() else null
        drawFrame(f)
        if (store) {
            base.copyInto(display)
            displayedIndex = i
        }
        when (f.disposal) {
            2 -> clearRect(f) // 背景に戻す (ブラウザと同じく透明にする)
            3 -> restore?.copyInto(base)
        }
        nextIndex = i + 1
        if (nextIndex >= gif.frames.size) {
            // 1 周した。次は先頭から (先頭コマの前は真っさら)。
            base.fill(0)
            nextIndex = 0
        }
    }

    private fun clearRect(f: GifAnimation.Frame) {
        val x1 = minOf(f.x + f.w, w)
        val y1 = minOf(f.y + f.h, h)
        for (y in f.y until y1) {
            val row = y * w
            for (x in f.x until x1) base[row + x] = 0
        }
    }

    private fun drawFrame(f: GifAnimation.Frame) {
        val colors = f.localColors ?: gif.globalColors ?: return
        val n = f.w * f.h
        if (indices.size < n) indices = ByteArray(n)
        val decoded = decodeLzw(f.dataStart, n)
        val trans = f.transparentIndex
        var src = 0
        // インターレースは 4 回に分けて行が並んでいる (0,8,16.. / 4,12.. / 2,6.. / 1,3..)。
        val passStarts = intArrayOf(0, 4, 2, 1)
        val passSteps = intArrayOf(8, 8, 4, 2)
        var pass = 0
        var line = 0
        for (row in 0 until f.h) {
            val r = if (f.interlaced) {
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
            val dy = f.y + r
            if (dy >= h || src >= decoded) {
                src += f.w
                continue
            }
            val rowBase = dy * w
            for (col in 0 until f.w) {
                if (src >= decoded) break
                val ci = indices[src++].toInt() and 0xFF
                val dx = f.x + col
                if (dx >= w || ci == trans || ci >= colors.size) continue
                base[rowBase + dx] = colors[ci]
            }
            // 行の途中で break した場合も含め、次の行の先頭へそろえる。
            src = (row + 1) * f.w
        }
    }

    /** [start] から LZW を解いて [indices] に色番号を入れる。解けた数を返す。 */
    private fun decodeLzw(start: Int, npix: Int): Int {
        val b = gif.bytes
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

    private companion object {
        const val CHECKPOINT_BUDGET = 24L * 1024 * 1024
    }
}
