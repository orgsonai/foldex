// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Zero to Ship

@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.zerotoship.foldex.ui.imageedit

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import com.zerotoship.foldex.ui.imageedit.engine.SelectionPaths
import com.zerotoship.foldex.ui.imageedit.model.SelectionBrush
import com.zerotoship.foldex.ui.imageedit.model.SelectionMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke as DrawStroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.zerotoship.foldex.ui.imageedit.model.EditPoint
import com.zerotoship.foldex.ui.imageedit.model.EditRect
import com.zerotoship.foldex.ui.imageedit.model.EditSize
import com.zerotoship.foldex.ui.imageedit.model.SelectionShape
import com.zerotoship.foldex.ui.imageedit.model.SelectionCoordinates
import com.zerotoship.foldex.ui.imageedit.model.SelectionSpec
import com.zerotoship.foldex.ui.imageedit.model.Stroke
import com.zerotoship.foldex.ui.imageedit.model.StrokeMode
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * 編集中のプレビューを表示するキャンバス。
 *
 * 操作の割り当ては全ツール共通で固定する (迷わせないため):
 *  - **指 2 本**: ズーム (0.5〜8 倍) と移動。どのツール中でも効く
 *  - **指 1 本**: 選んでいるツールの操作 ([CanvasMode])
 */
@Composable
fun EditCanvas(
    preview: Bitmap?,
    /** 論理キャンバスの大きさ。画面座標との変換に使う。 */
    canvasSize: EditSize?,
    mode: CanvasMode,
    backdrop: SelectionBackdrop = SelectionBackdrop.CHECKERBOARD,
    highlight: SelectionSpec? = null,
    modifier: Modifier = Modifier,
) {
    var zoom by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }
    var viewport by remember { mutableStateOf(Size.Zero) }
    var grabbed by remember { mutableStateOf(CropGrab.NONE) }
    // 描画中のストローク (画面座標)。指を離したら論理座標へ直して確定する。
    val livePoints = remember { mutableStateListOf<Offset>() }
    var brushOverflow by remember { mutableStateOf(false) }
    // 指を離した直後の線。確定した線が入った新しいプレビューが届くまで重ねて見せる
    // (これが無いと、描き直しを待つ一瞬だけ線が消えてちらつく)。
    var pendingStroke by remember { mutableStateOf<Pair<List<Offset>, BrushSettings>?>(null) }
    LaunchedEffect(preview) { pendingStroke = null }
    LaunchedEffect(pendingStroke) {
        // 描き直しが失敗してプレビューが変わらなかったときに、いつまでも残さない。
        if (pendingStroke != null) {
            delay(PENDING_STROKE_TIMEOUT_MS)
            pendingStroke = null
        }
    }

    val handleTouchPx = with(LocalDensity.current) { HANDLE_TOUCH_DP.dp.toPx() }
    val image = remember(preview) { preview?.takeIf { !it.isRecycled }?.asImageBitmap() }

    // 画像が実際に描かれる矩形。ジェスチャの座標変換と描画の両方がこれを見る。
    val imageRect = if (image == null || viewport == Size.Zero) {
        Rect.Zero
    } else {
        imageRectOf(viewport, image.width, image.height, zoom, panX, panY)
    }

    // ジェスチャ処理の中から最新値を読むためのラッチ。pointerInput のキーに入れると
    // ズームや設定の変化のたびにジェスチャが再起動してドラッグが途切れる。
    val latestRect = rememberUpdatedState(imageRect)
    val latestMode = rememberUpdatedState(mode)
    val latestZoom = rememberUpdatedState(zoom)
    val latestCanvas = rememberUpdatedState(canvasSize)

    val selection = when (mode) {
        is CanvasMode.Select -> mode.current
        is CanvasMode.ObjectSelect -> mode.current
        is CanvasMode.SelectionBrush -> mode.current
        else -> highlight
    }
    val logicalSelectionPath = remember(selection) { runCatching { selection?.let { SelectionPaths.toPath(it, 1f) } } }
    val selectedPath = remember(logicalSelectionPath, imageRect, canvasSize) {
        runCatching { logicalSelectionPath.getOrThrow()?.let { path ->
            if (canvasSize != null) pathInViewport(path, imageRect, canvasSize) else null
        } }
    }
    val brushMode = mode as? CanvasMode.SelectionBrush
    val gesturePoints = livePoints.toList()
    val liveBrushPath = remember(gesturePoints, brushMode?.diameter, imageRect, canvasSize) {
        runCatching {
            if (brushMode == null || canvasSize == null || gesturePoints.isEmpty()) null else {
                SelectionBrush.fromViewport(gesturePoints.map { EditPoint(it.x, it.y) },
                    EditRect(imageRect.left, imageRect.top, imageRect.right, imageRect.bottom), canvasSize, brushMode.diameter)
                    ?.let { selectionPath(it, imageRect, canvasSize) }
            }
        }
    }
    val failedPath = selectedPath.isFailure || liveBrushPath.isFailure
    LaunchedEffect(failedPath) { if (failedPath) brushMode?.onFailure?.invoke() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { viewport = Size(it.width.toFloat(), it.height.toFloat()) }
            .pointerInput(mode.key, viewport, canvasSize) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val startMode = latestMode.value
                    val startRect = latestRect.value
                    val startCanvas = latestCanvas.value
                    try {
                        brushOverflow = false
                        livePoints.clear()
                        grabbed = if (startMode is CanvasMode.Crop && !startRect.isEmpty) {
                            hitTestCrop(down.position, startMode.rect, startRect, handleTouchPx)
                        } else {
                            CropGrab.NONE
                        }
                        if (startMode is CanvasMode.Brush && !startRect.isEmpty) {
                            livePoints.clear()
                            livePoints.add(down.position)
                        }
                        if ((startMode is CanvasMode.Select || startMode is CanvasMode.SelectionBrush) && !startRect.isEmpty) {
                            livePoints.clear()
                            livePoints.add(down.position)
                        }

                        var multiTouch = false
                        var consumedElsewhere = down.isConsumed
                        var moved = false
                        do {
                            val event = awaitPointerEvent()
                            if (startMode is CanvasMode.SelectionBrush && event.changes.any { it.isConsumed }) {
                                consumedElsewhere = true
                                livePoints.clear()
                            }
                            if (event.changes.any {
                                it.id == down.id && (it.position - down.position).getDistance() > viewConfiguration.touchSlop
                            }) moved = true
                            val pressed = event.changes.count { it.pressed }
                            val rect = latestRect.value
                            val current = latestMode.value
                            if (pressed == 0 && current is CanvasMode.SelectionBrush && !multiTouch && !consumedElsewhere && !brushOverflow) {
                                val end = event.changes.firstOrNull { it.id == down.id }?.position
                                if (end != null && livePoints.isNotEmpty() && end != livePoints.last()) {
                                    if (livePoints.size >= SelectionSpec.MAX_BRUSH_POINTS) { brushOverflow = true; livePoints.clear() }
                                    else livePoints.add(end)
                                }
                            }
                            when {
                                pressed >= 2 -> {
                                    // 2 本指: ズーム + 移動。描きかけのストロークは捨てる
                                    // (拡大しようとして線が引かれるのを防ぐ)。
                                    multiTouch = true
                                    livePoints.clear()
                                    grabbed = CropGrab.NONE
                                    val z = event.calculateZoom()
                                    val pan = event.calculatePan()
                                    if (z != 1f || pan != Offset.Zero) {
                                        zoom = (zoom * z).coerceIn(MIN_ZOOM, MAX_ZOOM)
                                        panX += pan.x
                                        panY += pan.y
                                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                                    }
                                }
                                pressed == 1 && !multiTouch -> when (current) {
                                    is CanvasMode.Crop -> {
                                        val pan = event.calculatePan()
                                        if (grabbed != CropGrab.NONE && pan != Offset.Zero && !rect.isEmpty) {
                                            current.onChange(
                                                dragCrop(
                                                    current.rect,
                                                    grabbed,
                                                    pan.x / rect.width,
                                                    pan.y / rect.height,
                                                ),
                                            )
                                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                                        }
                                    }
                                    is CanvasMode.Brush -> {
                                        val pos = event.changes.firstOrNull { it.pressed }?.position
                                        if (pos != null) {
                                            val last = livePoints.lastOrNull()
                                            if (last == null ||
                                                abs(pos.x - last.x) + abs(pos.y - last.y) >= MIN_POINT_DISTANCE_PX
                                            ) {
                                                livePoints.add(pos)
                                            }
                                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                                        }
                                    }
                                    is CanvasMode.SelectionBrush -> {
                                        val pos = event.changes.firstOrNull { it.id == down.id }?.position
                                        if (!consumedElsewhere && !brushOverflow && pos != null && livePoints.isNotEmpty()) {
                                            if ((pos - livePoints.last()).getDistance() >= MIN_POINT_DISTANCE_PX) {
                                                if (livePoints.size >= SelectionSpec.MAX_BRUSH_POINTS) {
                                                    brushOverflow = true
                                                    livePoints.clear()
                                                } else livePoints.add(pos)
                                            }
                                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                                        }
                                    }
                                    is CanvasMode.Select -> {
                                        val pos = event.changes.firstOrNull { it.pressed }?.position
                                        if (pos != null && livePoints.isNotEmpty()) {
                                            if (current.shape == SelectionShape.LASSO) {
                                                // 投げ縄は軌跡そのものが形になるので点を積む。
                                                val last = livePoints.last()
                                                if (abs(pos.x - last.x) + abs(pos.y - last.y) >=
                                                    MIN_POINT_DISTANCE_PX
                                                ) {
                                                    livePoints.add(pos)
                                                }
                                            } else {
                                                // 矩形と楕円は「始点と今の指」の 2 点で決まる。
                                                if (livePoints.size < 2) {
                                                    livePoints.add(pos)
                                                } else {
                                                    livePoints[1] = pos
                                                }
                                            }
                                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                                        }
                                    }
                                    is CanvasMode.ObjectSelect -> Unit
                                    is CanvasMode.TextMove -> {
                                        val pan = event.calculatePan()
                                        val canvas = latestCanvas.value
                                        if (pan != Offset.Zero && !rect.isEmpty && canvas != null) {
                                            current.onDrag(
                                                pan.x / rect.width * canvas.width,
                                                pan.y / rect.height * canvas.height,
                                            )
                                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                                        }
                                    }
                                    is CanvasMode.View -> {
                                        if (latestZoom.value > 1f) {
                                            val pan = event.calculatePan()
                                            if (pan != Offset.Zero) {
                                                panX += pan.x
                                                panY += pan.y
                                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                                            }
                                        }
                                    }
                                }
                            }
                        } while (event.changes.any { it.pressed })

                        // 指を離した。ツールごとの後始末。
                        val finished = latestMode.value
                        if (finished is CanvasMode.ObjectSelect && !multiTouch && !moved) {
                            // 前の推論の完了でパネルの高さが変わっても、触れた瞬間の写真位置を使う。
                            if (startCanvas != null) {
                                SelectionCoordinates.fromViewport(
                                    EditPoint(down.position.x, down.position.y),
                                    EditRect(startRect.left, startRect.top, startRect.right, startRect.bottom),
                                    startCanvas,
                                )?.let(finished.onTap)
                            }
                        }
                        if (finished is CanvasMode.Brush && livePoints.isNotEmpty() && !multiTouch) {
                            val canvas = latestCanvas.value
                            val rect = latestRect.value
                            if (canvas != null && !rect.isEmpty) {
                                pendingStroke = livePoints.toList() to finished.settings
                                finished.onStroke(
                                    buildStroke(livePoints.toList(), rect, canvas, finished.settings),
                                )
                            }
                        }
                        if (finished is CanvasMode.SelectionBrush && !multiTouch && !consumedElsewhere) {
                            if (brushOverflow) finished.onFailure()
                            else if (startCanvas != null && !startRect.isEmpty) {
                                SelectionBrush.fromViewport(livePoints.map { EditPoint(it.x, it.y) },
                                    EditRect(startRect.left, startRect.top, startRect.right, startRect.bottom),
                                    startCanvas, (startMode as? CanvasMode.SelectionBrush)?.diameter ?: finished.diameter)
                                    ?.let(finished.onStroke)
                            }
                        }
                        if (finished is CanvasMode.Select && !multiTouch) {
                            val canvas = latestCanvas.value
                            val rect = latestRect.value
                            if (canvas != null && !rect.isEmpty) {
                                // 動かさずに離した (タップ) と判定したら null が返り、選択解除になる。
                                finished.onSelected(
                                    buildSelection(livePoints.toList(), rect, canvas, finished.shape),
                                )
                            }
                        }
                        if (finished is CanvasMode.TextMove) finished.onDragEnd()
                    } finally {
                        livePoints.clear()
                        brushOverflow = false
                        grabbed = CropGrab.NONE
                    }
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            if (image == null || imageRect.isEmpty) return@Canvas
            fun DrawScope.drawContent(visible: Rect) {
                when (backdrop) {
                    SelectionBackdrop.CHECKERBOARD -> drawCheckerboard(imageRect, visible)
                    SelectionBackdrop.WHITE -> drawRect(Color.White, imageRect.topLeft, imageRect.size)
                    SelectionBackdrop.BLACK -> drawRect(Color.Black, imageRect.topLeft, imageRect.size)
                }
                drawImage(
                    image = image,
                    dstOffset = IntOffset(imageRect.left.roundToInt(), imageRect.top.roundToInt()),
                    dstSize = IntSize(
                        imageRect.width.roundToInt().coerceAtLeast(1),
                        imageRect.height.roundToInt().coerceAtLeast(1),
                    ),
                    filterQuality = FilterQuality.Medium,
                )
                when (mode) {
                    is CanvasMode.Crop -> drawCropOverlay(imageRect, mode.rect)
                    is CanvasMode.Brush -> {
                        pendingStroke?.let { (points, settings) -> drawLiveStroke(points, settings) }
                        drawLiveStroke(livePoints, mode.settings)
                    }
                    is CanvasMode.Select -> canvasSize?.let {
                        selectedPath.getOrNull()?.let { drawSelection(it) }
                        drawLiveSelection(imageRect, livePoints, mode.shape)
                    }
                    is CanvasMode.ObjectSelect -> canvasSize?.let {
                        selectedPath.getOrNull()?.let { drawSelection(it) }
                    }
                    is CanvasMode.SelectionBrush -> {
                        selectedPath.getOrNull()?.let { drawSelection(it) }
                        liveBrushPath.getOrNull()?.let { path ->
                            clipRect(imageRect.left, imageRect.top, imageRect.right, imageRect.bottom) {
                                drawPath(path, if (mode.operation == SelectionMode.SUBTRACT) Color(0x80F25D5D) else Color(0x804AC88A))
                            }
                        }
                        gesturePoints.lastOrNull()?.let { point ->
                            val width = mode.diameter * imageRect.width / (canvasSize?.width ?: 1)
                            val height = mode.diameter * imageRect.height / (canvasSize?.height ?: 1)
                            val corner = Offset(point.x - width / 2, point.y - height / 2)
                            drawOval(Color.Black, corner, Size(width, height), style = DrawStroke(3f))
                            drawOval(Color.White, corner, Size(width, height), style = DrawStroke(1.5f))
                        }
                    }
                    is CanvasMode.TextMove -> mode.bounds?.let { bounds ->
                        canvasSize?.let { drawTextFrame(imageRect, bounds, it) }
                    }
                    is CanvasMode.View -> selectedPath.getOrNull()?.let { drawSelection(it) }
                }
            }
            drawContent(Rect(0f, 0f, size.width, size.height))
            // 指と反対側の隅に同じ描画を拡大する。別の画像や輪郭を使わない。
            if (mode is CanvasMode.SelectionBrush && gesturePoints.isNotEmpty() && !brushOverflow) {
                val point = gesturePoints.last()
                val side = minOf(120.dp.toPx(), size.width * .38f, size.height * .45f)
                val padding = 8.dp.toPx()
                val left = if (point.x < size.width / 2) size.width - side - padding else padding
                val top = padding
                val factor = 2f
                val source = Rect(point.x - side / (2 * factor), point.y - side / (2 * factor),
                    point.x + side / (2 * factor), point.y + side / (2 * factor))
                clipRect(left, top, left + side, top + side) {
                    drawRect(Color(0xFF222222))
                    withTransform({
                        translate(left + side / 2, top + side / 2)
                        scale(factor, factor, pivot = Offset.Zero)
                        translate(-point.x, -point.y)
                    }) { drawContent(source) }
                }
                drawRect(Color.White, Offset(left, top), Size(side, side), style = DrawStroke(2.dp.toPx()))
            }
        }
        if (failedPath) androidx.compose.material3.Text(
            androidx.compose.ui.res.stringResource(com.zerotoship.foldex.R.string.image_selection_path_failed),
            color = androidx.compose.material3.MaterialTheme.colorScheme.error,
        )
    }
}

/**
 * キャンバスで受け付ける 1 本指操作。2 本指のズーム/移動はモードによらず常に効く。
 */
sealed interface CanvasMode {
    /** ジェスチャ処理を張り替える単位。設定値が変わっただけでは再起動させない。 */
    val key: String

    /** 何も編集しない (拡大中は 1 本指で移動)。 */
    data object View : CanvasMode {
        override val key: String get() = "view"
    }

    data class Crop(
        val rect: EditRect,
        val onChange: (EditRect) -> Unit,
    ) : CanvasMode {
        override val key: String get() = "crop"
    }

    data class Brush(
        val settings: BrushSettings,
        val onStroke: (Stroke) -> Unit,
    ) : CanvasMode {
        override val key: String get() = "brush"
    }

    /**
     * 選択範囲をなぞって作る。確定済みの範囲は [current] として受け取り、輪郭を描く。
     * [onSelected] に null が来たら「タップした = 選択解除」。
     */
    data class Select(
        val shape: SelectionShape,
        val current: SelectionSpec?,
        val onSelected: (SelectionSpec?) -> Unit,
    ) : CanvasMode {
        // 形が変わったらジェスチャを張り替える (積み方が変わるため)。
        override val key: String get() = "select-" + shape.name
    }

    data class SelectionBrush(
        val current: SelectionSpec?,
        val diameter: Float,
        val operation: SelectionMode,
        val onStroke: (SelectionSpec.BrushStroke) -> Unit,
        val onFailure: () -> Unit,
    ) : CanvasMode {
        override val key: String get() = "selection-brush-$diameter-${operation.name}"
    }

    data class ObjectSelect(
        val current: SelectionSpec?,
        val onTap: (EditPoint) -> Unit,
    ) : CanvasMode {
        override val key: String get() = "select-object"
    }

    data class TextMove(
        /** 編集中テキストの範囲 (論理キャンバス座標)。枠線で示す。 */
        val bounds: EditRect?,
        /** 論理キャンバス座標での移動量。 */
        val onDrag: (Float, Float) -> Unit,
        val onDragEnd: () -> Unit,
    ) : CanvasMode {
        override val key: String get() = "textmove"
    }
}

enum class SelectionBackdrop { CHECKERBOARD, WHITE, BLACK }

/** ブラシの設定。太さは**画面上の px** で持つ (見たままの太さで描けるように)。 */
data class BrushSettings(
    val widthScreenPx: Float,
    val color: Int,
    val mode: StrokeMode,
    val hardness: Float,
    val alpha: Float,
)

// ---- 座標変換 ----

/** ビューポートの中で画像が占める矩形 (Fit + ズーム + 移動)。 */
private fun imageRectOf(
    viewport: Size,
    imageWidth: Int,
    imageHeight: Int,
    zoom: Float,
    panX: Float,
    panY: Float,
): Rect {
    val baseScale = min(viewport.width / imageWidth, viewport.height / imageHeight)
    val w = imageWidth * baseScale * zoom
    val h = imageHeight * baseScale * zoom
    val left = (viewport.width - w) / 2f + panX
    val top = (viewport.height - h) / 2f + panY
    return Rect(left, top, left + w, top + h)
}

/**
 * 画面座標の軌跡を論理キャンバス座標のストロークに直す。
 * 太さも同じ比率で換算するので、画面で見たとおりの太さで残る。
 */
private fun buildStroke(
    screenPoints: List<Offset>,
    imageRect: Rect,
    canvas: EditSize,
    settings: BrushSettings,
): Stroke {
    val scaleX = canvas.width / imageRect.width
    val scaleY = canvas.height / imageRect.height
    val points = screenPoints.map { p ->
        EditPoint(
            x = (p.x - imageRect.left) * scaleX,
            y = (p.y - imageRect.top) * scaleY,
        )
    }
    val color = if (settings.mode == StrokeMode.ERASE) {
        settings.color
    } else {
        withAlpha(settings.color, settings.alpha)
    }
    return Stroke(
        points = Stroke.simplify(points, minDistance = MIN_POINT_DISTANCE_PX * scaleX),
        widthPx = settings.widthScreenPx * scaleX,
        color = color,
        mode = settings.mode,
        hardness = settings.hardness,
    )
}

/**
 * 指の軌跡を選択範囲に直す。座標は論理キャンバス座標へ換算し、画像の外へは出さない。
 *
 * ほとんど動かさずに離したときは **null** を返す。呼び出し側はそれを「タップ = 選択解除」
 * として扱う (選んだ後に外を軽く叩いて解除する、という素直な操作になる)。
 */
private fun buildSelection(
    screenPoints: List<Offset>,
    imageRect: Rect,
    canvas: EditSize,
    shape: SelectionShape,
): SelectionSpec? {
    if (screenPoints.isEmpty() || imageRect.isEmpty) return null
    val scaleX = canvas.width / imageRect.width
    val scaleY = canvas.height / imageRect.height
    val bounds = EditRect.ofSize(canvas.width, canvas.height)

    // 画像からはみ出した分は縁で止める。外側を選べてしまうと反転したときの形が狂う。
    fun toLogical(o: Offset) = EditPoint(
        x = ((o.x - imageRect.left) * scaleX).coerceIn(0f, bounds.right),
        y = ((o.y - imageRect.top) * scaleY).coerceIn(0f, bounds.bottom),
    )

    val first = screenPoints.first()
    val last = screenPoints.last()
    if (abs(last.x - first.x) + abs(last.y - first.y) < MIN_SELECTION_DRAG_PX) return null

    return when (shape) {
        SelectionShape.OBJECT, SelectionShape.BRUSH -> null
        SelectionShape.LASSO -> {
            if (screenPoints.size < MIN_LASSO_POINTS) return null
            SelectionSpec.Lasso(screenPoints.map(::toLogical))
        }
        SelectionShape.RECT, SelectionShape.ELLIPSE -> {
            val a = toLogical(first)
            val b = toLogical(last)
            val rect = EditRect(a.x, a.y, b.x, b.y).normalized()
            if (rect.isEmpty) {
                null
            } else if (shape == SelectionShape.RECT) {
                SelectionSpec.Rect(rect)
            } else {
                SelectionSpec.Ellipse(rect)
            }
        }
    }
}

private fun withAlpha(color: Int, alpha: Float): Int {
    val a = (alpha.coerceIn(0f, 1f) * 255).roundToInt()
    return (color and 0x00FFFFFF) or (a shl 24)
}

// ---- 描画 ----

private fun DrawScope.drawCheckerboard(area: Rect, visible: Rect) {
    val cell = CHECKER_CELL_PX
    val light = Color(0xFF3A3A3A)
    val dark = Color(0xFF2E2E2E)
    val region = area.intersect(visible)
    if (region.isEmpty) return
    drawRect(color = dark, topLeft = region.topLeft, size = region.size)
    val firstRow = kotlin.math.floor((region.top - area.top) / cell).toInt()
    val lastRow = kotlin.math.ceil((region.bottom - area.top) / cell).toInt()
    val firstCol = kotlin.math.floor((region.left - area.left) / cell).toInt()
    val lastCol = kotlin.math.ceil((region.right - area.left) / cell).toInt()
    clipRect(region.left, region.top, region.right, region.bottom) {
        for (row in firstRow until lastRow) for (col in firstCol until lastCol) {
            if ((row + col) % 2 == 0) drawRect(light, Offset(area.left + col * cell, area.top + row * cell), Size(cell, cell))
        }
    }
}

/** 描いている最中の線。指を離すまでは確定していないので、ここで重ねて見せる。 */
private fun DrawScope.drawLiveStroke(points: List<Offset>, settings: BrushSettings) {
    if (points.isEmpty()) return
    val path = Path()
    path.moveTo(points[0].x, points[0].y)
    for (i in 1 until points.size) {
        val prev = points[i - 1]
        val cur = points[i]
        path.quadraticTo(prev.x, prev.y, (prev.x + cur.x) / 2f, (prev.y + cur.y) / 2f)
    }
    points.lastOrNull()?.let { path.lineTo(it.x, it.y) }
    // 消しゴムは「消える様子」を重ねて描けないので、半透明の白でなぞった跡を示す。
    val color = if (settings.mode == StrokeMode.ERASE) {
        Color.White.copy(alpha = 0.6f)
    } else {
        Color(settings.color).copy(alpha = settings.alpha)
    }
    drawPath(
        path = path,
        color = color,
        style = DrawStroke(
            width = settings.widthScreenPx,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        ),
    )
}

/** 編集中テキストの位置を点線の枠で示す。 */
private fun DrawScope.drawTextFrame(area: Rect, bounds: EditRect, canvas: EditSize) {
    val sx = area.width / canvas.width
    val sy = area.height / canvas.height
    val pad = 6f
    val left = area.left + bounds.left * sx - pad
    val top = area.top + bounds.top * sy - pad
    val right = area.left + bounds.right * sx + pad
    val bottom = area.top + bounds.bottom * sy + pad
    drawRect(
        color = Color(0xFF4C8DFF),
        topLeft = Offset(left, top),
        size = Size((right - left).coerceAtLeast(1f), (bottom - top).coerceAtLeast(1f)),
        style = DrawStroke(
            width = 2f,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f)),
        ),
    )
}

/** 枠の外を暗くし、罫線と隅ハンドルを描く。 */
/**
 * 確定した選択範囲を示す。半透明の面 + 実線の輪郭。
 *
 * 動く点線 (marching ants) は使わない。1 フレームごとに位置をずらす描き直しが必要で、
 * 大きい写真を載せたまま常時再描画すると目に見えて重くなるため。
 */
private fun DrawScope.drawSelection(path: Path) {
    drawPath(path, color = SELECTION_FILL)
    drawPath(path, color = SELECTION_EDGE, style = DrawStroke(width = 2f))
}

/** なぞっている最中の形。まだ確定していないので輪郭だけ (点線) にする。 */
private fun DrawScope.drawLiveSelection(area: Rect, points: List<Offset>, shape: SelectionShape) {
    if (points.size < 2 || area.isEmpty) return
    val dash = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f)
    when (shape) {
        SelectionShape.OBJECT, SelectionShape.BRUSH -> Unit
        SelectionShape.LASSO -> {
            val path = Path()
            path.moveTo(points[0].x, points[0].y)
            for (i in 1 until points.size) path.lineTo(points[i].x, points[i].y)
            drawPath(path, color = SELECTION_EDGE, style = DrawStroke(width = 2f, pathEffect = dash))
        }
        SelectionShape.RECT, SelectionShape.ELLIPSE -> {
            val r = Rect(
                min(points.first().x, points.last().x),
                min(points.first().y, points.last().y),
                max(points.first().x, points.last().x),
                max(points.first().y, points.last().y),
            )
            if (shape == SelectionShape.RECT) {
                drawRect(
                    color = SELECTION_EDGE,
                    topLeft = r.topLeft,
                    size = r.size,
                    style = DrawStroke(width = 2f, pathEffect = dash),
                )
            } else {
                drawOval(
                    color = SELECTION_EDGE,
                    topLeft = r.topLeft,
                    size = r.size,
                    style = DrawStroke(width = 2f, pathEffect = dash),
                )
            }
        }
    }
}

/** 保存と同じ Path を画面の枠へ写す。合成失敗は呼び出し元へ伝える。 */
private fun selectionPath(spec: SelectionSpec, area: Rect, canvas: EditSize): Path? {
    return pathInViewport(SelectionPaths.toPath(spec, 1f), area, canvas)
}

private fun pathInViewport(path: android.graphics.Path, area: Rect, canvas: EditSize): Path? {
    if (area.isEmpty) return null
    val matrix = android.graphics.Matrix().apply {
        setScale(area.width / canvas.width, area.height / canvas.height)
        postTranslate(area.left, area.top)
    }
    return android.graphics.Path(path).apply { transform(matrix) }.asComposePath()
}

private fun DrawScope.drawCropOverlay(area: Rect, crop: EditRect) {
    val l = area.left + crop.left * area.width
    val t = area.top + crop.top * area.height
    val r = area.left + crop.right * area.width
    val b = area.top + crop.bottom * area.height
    val shade = Color(0x99000000)

    // 枠の外側 4 領域を暗幕で覆う。
    drawRect(shade, topLeft = Offset(area.left, area.top), size = Size(area.width, t - area.top))
    drawRect(shade, topLeft = Offset(area.left, b), size = Size(area.width, area.bottom - b))
    drawRect(shade, topLeft = Offset(area.left, t), size = Size(l - area.left, b - t))
    drawRect(shade, topLeft = Offset(r, t), size = Size(area.right - r, b - t))

    // 三分割の目安線 (構図を合わせやすくする)。
    val guide = Color(0x66FFFFFF)
    for (i in 1..2) {
        val x = l + (r - l) * i / 3f
        val y = t + (b - t) * i / 3f
        drawLine(guide, Offset(x, t), Offset(x, b), strokeWidth = 1f)
        drawLine(guide, Offset(l, y), Offset(r, y), strokeWidth = 1f)
    }

    // 外枠と隅ハンドル。
    val white = Color.White
    drawRect(
        color = white,
        topLeft = Offset(l, t),
        size = Size(r - l, b - t),
        style = DrawStroke(width = 2f),
    )
    val arm = HANDLE_ARM_PX
    listOf(
        Triple(l, t, 1f to 1f),
        Triple(r, t, -1f to 1f),
        Triple(l, b, 1f to -1f),
        Triple(r, b, -1f to -1f),
    ).forEach { (x, y, dir) ->
        val (dx, dy) = dir
        drawLine(white, Offset(x, y), Offset(x + arm * dx, y), strokeWidth = 6f)
        drawLine(white, Offset(x, y), Offset(x, y + arm * dy), strokeWidth = 6f)
    }
}

// ---- 切り抜き枠の操作 ----

internal enum class CropGrab { NONE, MOVE, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT, LEFT, RIGHT, TOP, BOTTOM }

/** タップ位置がどこを掴んだかを判定する。隅 → 辺 → 内側 の順に優先。 */
internal fun hitTestCrop(pos: Offset, crop: EditRect, area: Rect, touchPx: Float): CropGrab {
    val l = area.left + crop.left * area.width
    val t = area.top + crop.top * area.height
    val r = area.left + crop.right * area.width
    val b = area.top + crop.bottom * area.height

    val nearL = abs(pos.x - l) <= touchPx
    val nearR = abs(pos.x - r) <= touchPx
    val nearT = abs(pos.y - t) <= touchPx
    val nearB = abs(pos.y - b) <= touchPx
    val insideX = pos.x in (l - touchPx)..(r + touchPx)
    val insideY = pos.y in (t - touchPx)..(b + touchPx)

    return when {
        nearL && nearT -> CropGrab.TOP_LEFT
        nearR && nearT -> CropGrab.TOP_RIGHT
        nearL && nearB -> CropGrab.BOTTOM_LEFT
        nearR && nearB -> CropGrab.BOTTOM_RIGHT
        nearL && insideY -> CropGrab.LEFT
        nearR && insideY -> CropGrab.RIGHT
        nearT && insideX -> CropGrab.TOP
        nearB && insideX -> CropGrab.BOTTOM
        insideX && insideY -> CropGrab.MOVE
        else -> CropGrab.NONE
    }
}

/** 掴んだ場所に応じて枠を動かす。0..1 に収め、最小サイズを下回らせない。 */
internal fun dragCrop(crop: EditRect, grab: CropGrab, dxN: Float, dyN: Float): EditRect {
    fun clampRect(l: Float, t: Float, r: Float, b: Float): EditRect = EditRect(
        left = l.coerceIn(0f, r - MIN_CROP),
        top = t.coerceIn(0f, b - MIN_CROP),
        right = r.coerceIn(l + MIN_CROP, 1f),
        bottom = b.coerceIn(t + MIN_CROP, 1f),
    )
    return when (grab) {
        CropGrab.MOVE -> {
            val w = crop.width
            val h = crop.height
            val l = (crop.left + dxN).coerceIn(0f, 1f - w)
            val t = (crop.top + dyN).coerceIn(0f, 1f - h)
            EditRect(l, t, l + w, t + h)
        }
        CropGrab.LEFT -> clampRect(crop.left + dxN, crop.top, crop.right, crop.bottom)
        CropGrab.RIGHT -> clampRect(crop.left, crop.top, crop.right + dxN, crop.bottom)
        CropGrab.TOP -> clampRect(crop.left, crop.top + dyN, crop.right, crop.bottom)
        CropGrab.BOTTOM -> clampRect(crop.left, crop.top, crop.right, crop.bottom + dyN)
        CropGrab.TOP_LEFT -> clampRect(crop.left + dxN, crop.top + dyN, crop.right, crop.bottom)
        CropGrab.TOP_RIGHT -> clampRect(crop.left, crop.top + dyN, crop.right + dxN, crop.bottom)
        CropGrab.BOTTOM_LEFT -> clampRect(crop.left + dxN, crop.top, crop.right, crop.bottom + dyN)
        CropGrab.BOTTOM_RIGHT -> clampRect(crop.left, crop.top, crop.right + dxN, crop.bottom + dyN)
        CropGrab.NONE -> crop
    }
}

/**
 * 枠を [ratio] (幅 / 高さ) に合わせ直す。中心を保ったまま、はみ出さない範囲で最大にする。
 * [canvasWidth] / [canvasHeight] は論理キャンバスの画素数 — 正規化座標では縦横比が
 * 歪むので、実画素で比率を計算する必要がある。
 */
internal fun fitCropToRatio(
    crop: EditRect,
    ratio: Float,
    canvasWidth: Int,
    canvasHeight: Int,
): EditRect {
    val cx = (crop.left + crop.right) / 2f
    val cy = (crop.top + crop.bottom) / 2f
    var wN = crop.width
    var hN = wN * canvasWidth / (ratio * canvasHeight)
    if (hN > 1f) {
        hN = 1f
        wN = hN * ratio * canvasHeight / canvasWidth
    }
    val halfW = min(wN, 1f) / 2f
    val halfH = min(hN, 1f) / 2f
    val ccx = cx.coerceIn(halfW, 1f - halfW)
    val ccy = cy.coerceIn(halfH, 1f - halfH)
    return EditRect(ccx - halfW, ccy - halfH, ccx + halfW, ccy + halfH)
}

/** 切り抜きの比率プリセット。 */
enum class CropAspect(val ratio: Float?) {
    FREE(null),
    ORIGINAL(null),
    SQUARE(1f),
    R4_3(4f / 3f),
    R3_4(3f / 4f),
    R16_9(16f / 9f),
    R9_16(9f / 16f),
    ;

    /** [ORIGINAL] はキャンバスの比率を使うので、その解決を含めた実効比率を返す。 */
    fun effectiveRatio(canvasWidth: Int, canvasHeight: Int): Float? = when (this) {
        FREE -> null
        ORIGINAL -> canvasWidth.toFloat() / canvasHeight
        else -> ratio
    }
}

private const val MIN_ZOOM = 0.5f
private const val PENDING_STROKE_TIMEOUT_MS = 3000L
private const val MAX_ZOOM = 8f
private const val MIN_CROP = 0.02f
private const val HANDLE_TOUCH_DP = 28
private const val HANDLE_ARM_PX = 40f
private const val CHECKER_CELL_PX = 24f

/** これ未満しか動いていない点は捨てる (画面 px)。 */
private const val MIN_POINT_DISTANCE_PX = 3f

/** これ未満のドラッグは「タップ」とみなして選択を解除する (画面 px)。 */
private const val MIN_SELECTION_DRAG_PX = 12f

/** 投げ縄が多角形として成立する最小の点数。 */
private const val MIN_LASSO_POINTS = 3

/** 選択範囲の面と輪郭。写真の上でも見えるよう、彩度の高い青を薄く敷く。 */
private val SELECTION_FILL = Color(0x332196F3)
private val SELECTION_EDGE = Color(0xFF2196F3)
