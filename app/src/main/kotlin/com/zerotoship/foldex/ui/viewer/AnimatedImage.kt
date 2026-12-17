// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Zero to Ship

package com.zerotoship.foldex.ui.viewer

/**
 * 動く画像 (GIF / アニメーション WebP / APNG) の 1 コマぶんの情報。
 *
 * どの形式も「前のコマの上に、画面の一部 ([x],[y],[w],[h]) を重ねる」作りなので、共通の形にそろえて
 * [AnimRenderer] でまとめて組み立てる。
 */
internal class AnimFrame(
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
    val delayMs: Int,
    /** 表示したあとの後始末。[DISPOSE_NONE] / [DISPOSE_BACKGROUND] / [DISPOSE_PREVIOUS]。 */
    val dispose: Int,
    /** true: 前の画面に透明度を見て重ねる。false: 範囲をこのコマで置き換える。 */
    val blend: Boolean,
) {
    companion object {
        const val DISPOSE_NONE = 0
        /** 範囲を透明に戻す (各ブラウザと同じく背景色ではなく透明にする)。 */
        const val DISPOSE_BACKGROUND = 1
        /** 範囲をこのコマを重ねる前の状態に戻す。 */
        const val DISPOSE_PREVIOUS = 2

        /** 待ち時間 0〜10ms は各ブラウザと同じく 100ms として扱う (速すぎて見えないため)。 */
        fun normalizeDelay(ms: Int): Int = if (ms <= 10) 100 else ms
    }
}

/** 動く画像。コマの一覧と、1 コマを取り出す手段を持つ。 */
internal interface AnimatedImage {
    val width: Int
    val height: Int
    val frames: List<AnimFrame>

    /**
     * [index] コマ目の画素 (透明度つき ARGB、乗算済みではない) を [out] の先頭から
     * frames[index].w * frames[index].h 個書き込む。読めなかったら false。
     */
    fun decodeFrame(index: Int, out: IntArray): Boolean

    companion object {
        /** 画面の画素数の上限 (4M 画素 ≒ 2000x2000)。作業用に 1 枚 16 MB の画素を数枚持つので、これを超えたら静止画で出す。 */
        const val MAX_PIXELS = 4 * 1024 * 1024
    }
}

/**
 * [AnimatedImage] の任意のコマを ARGB 画素 ([display]) に組み立てる。
 *
 * N コマ目を出すには 0〜N コマ目を順に重ねる必要がある。前へ戻るたびに先頭からやり直すと
 * 重いので、途中の状態をいくつか控えておき ([checkpoints])、そこから組み立て直す。
 *
 * スレッド安全ではない。呼び出し側で 1 本に絞ること。
 */
internal class AnimRenderer(private val img: AnimatedImage) {
    private val w = img.width
    private val h = img.height
    private val frames = img.frames

    /** 次のコマを重ねる前の画面 (= 前のコマの後始末が済んだ状態)。 */
    private val base = IntArray(w * h)
    /** [base] の上に次に重ねるコマ番号。 */
    private var nextIndex = 0

    /** 直近に組み立てたコマの画素。 */
    val display = IntArray(w * h)
    var displayedIndex = -1
        private set

    /** コマ番号 → そのコマを重ねる前の [base]。 */
    private val checkpoints = HashMap<Int, IntArray>()
    private val checkpointInterval: Int = run {
        val total = w.toLong() * h * 4 * frames.size
        // 控えの合計を 24 MB 程度に抑える。
        ((total + CHECKPOINT_BUDGET - 1) / CHECKPOINT_BUDGET).toInt().coerceAtLeast(1)
    }

    /** 1 コマぶんの画素の置き場 (使い回す)。 */
    private var framePixels = IntArray(0)

    /** [index] コマ目を [display] に組み立てる。 */
    fun render(index: Int) {
        val target = index.coerceIn(0, frames.lastIndex)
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
        val f = frames[i]
        val restore = if (f.dispose == AnimFrame.DISPOSE_PREVIOUS) base.copyOf() else null
        drawFrame(i, f)
        if (store) {
            base.copyInto(display)
            displayedIndex = i
        }
        when (f.dispose) {
            AnimFrame.DISPOSE_BACKGROUND -> clearRect(f)
            AnimFrame.DISPOSE_PREVIOUS -> restore?.copyInto(base)
        }
        nextIndex = i + 1
        if (nextIndex >= frames.size) {
            // 1 周した。次は先頭から (先頭コマの前は真っさら)。
            base.fill(0)
            nextIndex = 0
        }
    }

    private fun clearRect(f: AnimFrame) {
        val x1 = minOf(f.x + f.w, w)
        val y1 = minOf(f.y + f.h, h)
        for (y in f.y until y1) {
            val row = y * w
            for (x in f.x until x1) base[row + x] = 0
        }
    }

    private fun drawFrame(index: Int, f: AnimFrame) {
        val n = f.w * f.h
        if (framePixels.size < n) framePixels = IntArray(n)
        // 読めないコマは「何も重ねない」として先へ進む (前のコマが残る)。
        if (!img.decodeFrame(index, framePixels)) return
        val px = framePixels
        for (row in 0 until f.h) {
            val dy = f.y + row
            if (dy >= h) break
            val dstRow = dy * w
            val srcRow = row * f.w
            for (col in 0 until f.w) {
                val dx = f.x + col
                if (dx >= w) break
                val src = px[srcRow + col]
                val p = dstRow + dx
                if (!f.blend) {
                    base[p] = src
                    continue
                }
                val sa = src ushr 24
                when (sa) {
                    0 -> Unit
                    255 -> base[p] = src
                    else -> base[p] = blendOver(src, base[p])
                }
            }
        }
    }

    private companion object {
        const val CHECKPOINT_BUDGET = 24L * 1024 * 1024

        /** 乗算済みでない ARGB 同士の「上に重ねる」合成。 */
        fun blendOver(src: Int, dst: Int): Int {
            val sa = src ushr 24
            val da = dst ushr 24
            if (da == 0) return src
            // outA = sa + da * (1 - sa)  (0..255 の整数で計算)
            val dw = da * (255 - sa) / 255
            val oa = sa + dw
            if (oa == 0) return 0
            fun ch(shift: Int): Int {
                val s = (src shr shift) and 0xFF
                val d = (dst shr shift) and 0xFF
                return (s * sa + d * dw + oa / 2) / oa
            }
            return (oa shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }
    }
}
