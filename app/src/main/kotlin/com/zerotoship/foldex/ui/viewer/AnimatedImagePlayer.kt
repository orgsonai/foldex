// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Zero to Ship

package com.zerotoship.foldex.ui.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.zerotoship.foldex.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

/** 動くかもしれない画像の拡張子。content:// の識別子も末尾にファイル名が入っているので拡張子で見る。 */
private val ANIMATABLE_EXT = setOf("gif", "webp", "png", "apng")

/** 拡張子から、動く画像として読んでみる価値があるかを見る。 */
internal fun isAnimatableId(id: String): Boolean =
    id.substringAfterLast('/').substringAfterLast('.', "").lowercase() in ANIMATABLE_EXT

/** このファイルの大きさまでは読み込む。超えたら静止画として出す。 */
private const val MAX_ANIM_BYTES = 100L * 1024 * 1024

/** 動くかどうかを見分けるために先頭から読む量。 */
private const val SNIFF_BYTES = 64 * 1024

/**
 * 画像識別子 (絶対パス or content:// URI) の GIF / アニメーション WebP / APNG を読んで解析する。
 * 動かない・読めない・壊れている・1 コマしか無いときは null (呼び出し側は静止画で出す)。
 */
internal suspend fun loadAnimatedImage(context: Context, id: String): AnimatedImage? = withContext(Dispatchers.IO) {
    runCatching {
        fun open(): java.io.InputStream? =
            if (id.startsWith("content://")) context.contentResolver.openInputStream(id.toUri())
            else File(id).inputStream()

        // 先頭だけ読んで、動く画像でなければ全体を読まずに戻る (普通の PNG / WebP の方が多い)。
        val head = open()?.use { input ->
            val buf = ByteArray(SNIFF_BYTES)
            var n = 0
            while (n < buf.size) {
                val r = input.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            buf.copyOf(n)
        } ?: return@runCatching null
        val kind = when {
            head.size >= 6 && String(head, 0, 3, Charsets.US_ASCII) == "GIF" -> Kind.GIF
            // VP8X チャンクの「アニメーションあり」の印を見る。
            head.size >= 21 && String(head, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(head, 8, 4, Charsets.US_ASCII) == "WEBP" &&
                String(head, 12, 4, Charsets.US_ASCII) == "VP8X" &&
                head[20].toInt() and 0x02 != 0 -> Kind.WEBP
            ApngAnimation.looksAnimated(head) -> Kind.APNG
            else -> return@runCatching null
        }

        val bytes = open()?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > MAX_ANIM_BYTES) return@runCatching null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: return@runCatching null
        when (kind) {
            Kind.GIF -> GifAnimation.parse(bytes)
            Kind.WEBP -> WebpAnimation.parse(bytes, BitmapFrameDecoder)
            Kind.APNG -> ApngAnimation.parse(bytes, BitmapFrameDecoder)
        }?.takeIf { it.frames.size > 1 }
    }.getOrNull()
}

private enum class Kind { GIF, WEBP, APNG }

/** WebP / APNG の 1 コマを端末の画像デコーダで画素にする。 */
private val BitmapFrameDecoder = FrameFileDecoder { file, w, h, out ->
    val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
    val bmp = BitmapFactory.decodeByteArray(file, 0, file.size, opts) ?: return@FrameFileDecoder false
    try {
        if (bmp.width != w || bmp.height != h) return@FrameFileDecoder false
        // getPixels は乗算済みでない ARGB で返す。
        bmp.getPixels(out, 0, w, 0, 0, w, h)
        true
    } finally {
        bmp.recycle()
    }
}

/** 動く画像 1 つぶんの再生状態。表示中のコマ・再生中か、と描き込み先の Bitmap を持つ。 */
@Stable
internal class AnimPlayerState(val anim: AnimatedImage) {
    private val renderer = AnimRenderer(anim)
    private val bitmap: Bitmap = Bitmap.createBitmap(anim.width, anim.height, Bitmap.Config.ARGB_8888)
    val image = bitmap.asImageBitmap()
    private val mutex = Mutex()

    val frameCount: Int get() = anim.frames.size

    /** 表示したいコマ番号。書き換えると [renderLoop] が組み立てて出す。 */
    var frame by mutableIntStateOf(0)
    var playing by mutableStateOf(true)

    /** Bitmap の中身を書き換えた回数。描画側がこれを読むことで描き直しが起きる。 */
    var drawTick by mutableIntStateOf(0)
        private set

    fun step(delta: Int) {
        playing = false
        frame = Math.floorMod(frame + delta, frameCount)
    }

    /** [frame] が変わるたびにそのコマを組み立てて表示する (呼んだ側が止めるまで戻らない)。 */
    suspend fun renderLoop() {
        // コマの組み立ては重いことがあるので裏で行う。snapshotFlow は受け手が追いつくまで
        // 途中の値を飛ばすので、組み立てが遅い GIF でも詰まらない。
        snapshotFlow { frame }.collect { show(it) }
    }

    /** 再生中だけ回す。コマの待ち時間ごとに次のコマへ進める。 */
    suspend fun tickLoop() {
        while (true) {
            delay(anim.frames[frame].delayMs.toLong())
            frame = (frame + 1) % frameCount
        }
    }

    private suspend fun show(index: Int) {
        mutex.withLock {
            withContext(Dispatchers.Default) { renderer.render(index) }
            // Bitmap への書き込みは描画と同じ main スレッドで行う。
            bitmap.setPixels(renderer.display, 0, anim.width, 0, 0, anim.width, anim.height)
            drawTick++
        }
    }
}

/** 動く画像の現在のコマを、枠に収まる大きさで中央に描く ([ContentScale.Fit] 相当)。 */
@Composable
internal fun AnimatedImageFrame(state: AnimPlayerState, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        state.drawTick // 読むことで、コマが変わったときに描き直される
        val iw = state.anim.width
        val ih = state.anim.height
        val s = min(size.width / iw, size.height / ih)
        val dw = (iw * s).roundToInt().coerceAtLeast(1)
        val dh = (ih * s).roundToInt().coerceAtLeast(1)
        drawImage(
            image = state.image,
            dstOffset = IntOffset(((size.width - dw) / 2).roundToInt(), ((size.height - dh) / 2).roundToInt()),
            dstSize = IntSize(dw, dh),
        )
    }
}

/** 再生 / 一時停止、前後のコマ、コマ位置のスライダー。 */
@Composable
internal fun AnimatedImageControls(state: AnimPlayerState, modifier: Modifier = Modifier) {
    val n = state.frameCount
    Surface(
        color = Color.Black.copy(alpha = 0.6f),
        contentColor = Color.White,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            Slider(
                value = state.frame.toFloat(),
                onValueChange = {
                    state.playing = false
                    state.frame = it.roundToInt().coerceIn(0, n - 1)
                },
                valueRange = 0f..(n - 1).toFloat(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${state.frame + 1} / $n",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { state.step(-1) }) {
                    Icon(Icons.Default.SkipPrevious, contentDescription = stringResource(R.string.anim_previous_frame))
                }
                IconButton(onClick = { state.playing = !state.playing }) {
                    if (state.playing) {
                        Icon(Icons.Default.Pause, contentDescription = stringResource(R.string.anim_pause))
                    } else {
                        Icon(Icons.Default.PlayArrow, contentDescription = stringResource(R.string.anim_play))
                    }
                }
                IconButton(onClick = { state.step(1) }) {
                    Icon(Icons.Default.SkipNext, contentDescription = stringResource(R.string.anim_next_frame))
                }
                Text(
                    stringResource(R.string.anim_frame_delay, state.anim.frames[state.frame].delayMs),
                    style = MaterialTheme.typography.labelMedium,
                    textAlign = TextAlign.End,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** [state] のコマ表示と、[playing] かつ [active] の間の自動送りを回す。 */
@Composable
internal fun AnimatedImagePlaybackEffects(state: AnimPlayerState, active: Boolean) {
    LaunchedEffect(state) { state.renderLoop() }
    LaunchedEffect(state, state.playing, active) {
        if (state.playing && active) state.tickLoop()
    }
}
