// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Zero to Ship

package com.zerotoship.foldex.ui.imageedit

import android.content.Context
import android.graphics.Bitmap
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zerotoship.foldex.core.common.Result
import com.zerotoship.foldex.core.model.FileUri
import com.zerotoship.foldex.storage.StorageProviderRouter
import com.zerotoship.foldex.ui.imageedit.engine.DocumentRenderer
import com.zerotoship.foldex.ui.imageedit.engine.ExifTransfer
import com.zerotoship.foldex.ui.imageedit.engine.ImageRenderResources
import com.zerotoship.foldex.ui.imageedit.engine.ImageWork
import com.zerotoship.foldex.ui.imageedit.engine.ImageWorkResult
import com.zerotoship.foldex.ui.imageedit.engine.RenderBudget
import com.zerotoship.foldex.ui.imageedit.engine.ImageSource
import com.zerotoship.foldex.ui.imageedit.engine.ExportFailure
import com.zerotoship.foldex.ui.imageedit.engine.ExportReceipt
import com.zerotoship.foldex.ui.imageedit.engine.ExternalImageExport
import com.zerotoship.foldex.ui.imageedit.engine.FileFingerprint
import com.zerotoship.foldex.ui.imageedit.engine.ImageExportCoordinator
import com.zerotoship.foldex.ui.imageedit.engine.ImageExportResult
import com.zerotoship.foldex.ui.imageedit.engine.LocalImageExport
import com.zerotoship.foldex.ui.imageedit.engine.PreparedImage
import com.zerotoship.foldex.ui.imageedit.engine.ObjectSelectionEngine
import com.zerotoship.foldex.ui.imageedit.engine.ObjectSelectionResult
import com.zerotoship.foldex.ui.imageedit.model.CanvasTransforms
import com.zerotoship.foldex.ui.imageedit.model.EditDocument
import com.zerotoship.foldex.ui.imageedit.model.EditHistory
import com.zerotoship.foldex.ui.imageedit.model.EditPoint
import com.zerotoship.foldex.ui.imageedit.model.EditRect
import com.zerotoship.foldex.ui.imageedit.model.EditSize
import com.zerotoship.foldex.ui.imageedit.model.FillMode
import com.zerotoship.foldex.ui.imageedit.model.MetadataPolicy
import com.zerotoship.foldex.ui.imageedit.model.Transparency
import com.zerotoship.foldex.ui.imageedit.model.transparency
import com.zerotoship.foldex.ui.imageedit.model.OutputSpec
import com.zerotoship.foldex.ui.imageedit.model.ImageFormat
import com.zerotoship.foldex.ui.imageedit.model.Layer
import com.zerotoship.foldex.ui.imageedit.model.LayerTransform
import com.zerotoship.foldex.ui.imageedit.model.MosaicEditSession
import com.zerotoship.foldex.ui.imageedit.model.SaveNaming
import com.zerotoship.foldex.ui.imageedit.model.SelectionMode
import com.zerotoship.foldex.ui.imageedit.model.SelectionSpec
import com.zerotoship.foldex.ui.imageedit.model.Stroke
import com.zerotoship.foldex.ui.imageedit.model.applying
import com.zerotoship.foldex.ui.imageedit.model.invertedIn
import com.zerotoship.foldex.ui.imageedit.model.mapPoints
import com.zerotoship.foldex.ui.imageedit.model.TextStyleSpec
import com.zerotoship.foldex.ui.imageedit.draft.*
import com.zerotoship.foldex.R
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/**
 * 画像エディタの状態と操作。
 *
 * 編集の実体は [EditDocument] (画素を持たない値オブジェクト) の差し替えだけで、
 * 元画像には一切書き込まない。表示用のプレビューはドキュメントが変わるたびに
 * [DocumentRenderer] で作り直し、保存時だけ同じ描画を原寸で通す。
 */
@HiltViewModel
class ImageEditViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val storage: StorageProviderRouter,
    private val savedState: SavedStateHandle,
) : ViewModel() {

    private val _state = MutableStateFlow(ImageEditUiState())
    val state: StateFlow<ImageEditUiState> = _state.asStateFlow()

    private val _events = Channel<ImageEditEvent>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private val history = EditHistory()
    private var mosaicSession: MosaicEditSession? = null

    /** 元ファイル (ローカル実体、またはリモート/SAF のキャッシュ実体)。 */
    private var sourceFile: File? = null

    /** リモート / SAF から開いた場合の元 URI。ローカル直編集なら null。 */
    private var sourceUri: FileUri? = null

    private var imageSource: ImageSource? = null
    private var sourceFingerprint: FileFingerprint? = null
    private var preparedForPicker: PreparedImage? = null
    private var unconfirmedReceipt: ExportReceipt? = null
    private var exportMetadataWarning = false
    private var targetRetryRequest: SaveRequest? = null
    private val exportCoordinator = ImageExportCoordinator(File(appContext.cacheDir, "image-exports"))
    private val externalExport = ExternalImageExport(storage)
    private var previewJob: Job? = null
    private var estimateJob: Job? = null
    private var estimateRequest = 0L
    private var selectionJob: Job? = null
    private var selectionRequest = 0L

    private val draftStore = ImageDraftStore(imageDraftRoot(appContext.filesDir))
    private var draftRecord: ImageDraft? = null
    private var originalFile: File? = null
    private var originalFingerprint: FileFingerprint? = null
    private var draftRevision = 0L
    private var draftSaveJob: Job? = null
    private val draftMutex = Mutex()
    private var loadStarted = false
    private var closing = false

    init {
        viewModelScope.launch {
            state.map { it.document }.distinctUntilChanged().collect { doc ->
                if (doc != null && !textMoveInProgress) scheduleDraft()
            }
        }
    }

    // ---- 読み込み・下書き ----

    fun load(file: File, displayName: String, sourceUriString: String?, requestedDraftId: String? = null) {
        if (loadStarted) return
        loadStarted = true
        _state.update { it.copy(loading = true, fileName = displayName) }
        viewModelScope.launch {
            try {
                val id = requestedDraftId ?: savedState.get<String>(DRAFT_ID)
                if (id != null) {
                    val result = withContext(Dispatchers.IO) { draftStore.open(id) }
                    when (result) {
                        is Result.Failure -> {
                            _state.update { it.copy(loading = false, error = draftError(result.error)) }
                            return@launch
                        }
                        is Result.Success -> {
                            installDraft(result.value.draft)
                            if (result.value.recoveredPrevious) {
                                _events.trySend(ImageEditEvent.Message(appContext.getString(R.string.image_draft_recovered)))
                            }
                        }
                    }
                } else {
                    sourceUri = sourceUriString?.let { FileUri.fromStorageStringOrNull(it) }
                    if (!sourceUriString.isNullOrBlank() && sourceUri == null) error("Invalid source")
                    val src = ImageSource(file)
                    val size = withContext(Dispatchers.IO) { src.size }
                    if (size.width <= 1 && size.height <= 1) error("Invalid image")
                    val base = EditDocument.ofSingleImage(LAYER_ID, displayName, file.absolutePath, size,
                        ImageFormat.fromFileName(displayName), sourceTransparency = src.transparency)
                    val doc = if (size.longEdge > MAX_OUTPUT_LONG_EDGE) base.withOutputLongEdge(MAX_OUTPUT_LONG_EDGE) else base
                    originalFile = (sourceUri as? FileUri.Local)?.let { File(it.absolutePath) } ?: file
                    sourceFile = file
                    sourceFingerprint = withContext(Dispatchers.IO) { FileFingerprint.read(file) }
                    originalFingerprint = sourceFingerprint
                    imageSource = src
                    val newId = java.util.UUID.randomUUID().toString()
                    // OS による再生成時は、途中まで作成した別の文書を新規作成しない。
                    savedState[DRAFT_ID] = newId
                    val context = currentCoroutineContext()
                    val created = withContext(Dispatchers.IO) {
                        draftStore.create(newId, file, displayName, sourceUriString, doc) { context.ensureActive() }
                    }
                    if (created is Result.Success) {
                        src.release()
                        installDraft(created.value)
                    } else {
                        savedState.remove<String>(DRAFT_ID)
                        val hasLocation = withContext(Dispatchers.IO) { ExifTransfer.hasLocation(file) }
                        _state.update { it.copy(document = doc, loading = false, draftStatus = ImageDraftStatus.FAILED,
                            draftError = draftError((created as Result.Failure).error),
                            originalBytes = file.length(), hasLocation = hasLocation,
                            canOverwrite = sourceUri == null || sourceUri is FileUri.Local,
                            originalName = originalFile?.name.orEmpty()) }
                    }
                    if (doc.output.scale < 1f) _events.trySend(ImageEditEvent.Message(
                        appContext.getString(R.string.image_large_limited, MAX_OUTPUT_LONG_EDGE)))
                }
                refreshPreview()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(loading = false, error = appContext.getString(R.string.image_open_failed)) }
            }
        }
    }

    private suspend fun installDraft(draft: ImageDraft) {
        val image = draft.document.layers.filterIsInstance<Layer.Image>().single()
        val file = draftStore.assetFile(draft.id, image.sourceKey)
        val src = ImageSource(file)
        val loadedSize = withContext(Dispatchers.IO) { src.size }
        if (loadedSize != image.sourceSize) error("Source dimensions changed")
        draftRecord = draft
        savedState[DRAFT_ID] = draft.id
        draftRevision = withContext(Dispatchers.IO) { draftStore.nextRevision(draft.id, draft.revision) - 1 }
        sourceFile = file
        sourceFingerprint = draft.assets.getValue(image.sourceKey)
        originalFile = File(draft.origin.localPath)
        originalFingerprint = draft.origin.fingerprint
        sourceUri = draft.origin.uri?.let { FileUri.fromStorageString(it) }
        imageSource = src
        unconfirmedReceipt = draft.pendingExport
        exportMetadataWarning = draft.pendingExportMetadataWarning
        history.clear()
        val location = withContext(Dispatchers.IO) { ExifTransfer.hasLocation(file) }
        _state.update { it.copy(document = draft.document, loading = false, fileName = draft.name,
            originalName = originalFile?.name.orEmpty(), originalBytes = file.length(), hasLocation = location,
            dirty = draft.dirty, canUndo = false, canRedo = false, draftStatus = ImageDraftStatus.SAVED, draftError = null,
            canOverwrite = sourceUri == null || sourceUri is FileUri.Local,
            unconfirmedSave = draft.pendingExport?.destination?.displayName()) }
    }

    private fun scheduleDraft() {
        if (closing) return
        draftRevision++
        draftSaveJob?.cancel()
        if (draftRecord == null) return
        _state.update { it.copy(draftStatus = ImageDraftStatus.PENDING) }
        draftSaveJob = viewModelScope.launch {
            delay(1_000)
            persistDraft()
        }
    }

    /** 画面を閉じるときと出力の受領記録では、デバウンスを待たず確定する。 */
    private suspend fun persistDraft(): Boolean = draftMutex.withLock {
        val doc = _state.value.document ?: return@withLock true
        val record = draftRecord ?: run {
            _state.update { it.copy(draftStatus = ImageDraftStatus.FAILED) }
            return@withLock false
        }
        val revision = ++draftRevision
        val snapshot = record.copy(revision = revision, updatedAt = System.currentTimeMillis(), document = doc,
            origin = record.origin.copy(fingerprint = originalFingerprint ?: record.origin.fingerprint),
            dirty = _state.value.dirty, pendingExport = unconfirmedReceipt,
            pendingExportMetadataWarning = unconfirmedReceipt != null && exportMetadataWarning)
        val result = withContext(NonCancellable + Dispatchers.IO) { draftStore.save(snapshot) }
        when (result) {
            is Result.Success -> {
                if (revision == draftRevision) _state.update { it.copy(draftStatus = ImageDraftStatus.SAVED, draftError = null) }
                true
            }
            is Result.Failure -> {
                _state.update { it.copy(draftStatus = ImageDraftStatus.FAILED, draftError = draftError(result.error)) }
                false
            }
        }
    }

    fun flushDraftOnBackground() {
        if (closing || _state.value.document == null || draftRecord == null) return
        if (textMoveInProgress) commitTextMove()
        draftSaveJob?.cancel()
        draftSaveJob = viewModelScope.launch { persistDraft() }
    }

    fun retryDraft() {
        if (_state.value.saving) return
        viewModelScope.launch {
            if (draftRecord == null) {
                val doc = _state.value.document ?: return@launch
                val file = sourceFile ?: return@launch
                _state.update { it.copy(saving = true, draftStatus = ImageDraftStatus.PENDING) }
                pauseRendering()
                val id = java.util.UUID.randomUUID().toString()
                val result = withContext(Dispatchers.IO) {
                    draftStore.create(id, file, _state.value.fileName, sourceUri?.toStorageString(), doc)
                }
                if (result is Result.Success) {
                    val wasDirty = _state.value.dirty
                    imageSource?.release()
                    installDraft(result.value)
                    _state.update { it.copy(dirty = wasDirty) }
                    refreshPreview()
                } else _state.update { it.copy(draftStatus = ImageDraftStatus.FAILED,
                    draftError = draftError((result as Result.Failure).error)) }
                _state.update { it.copy(saving = false) }
            }
            persistDraft()
        }
    }

    fun closeEditor(keepDraft: Boolean) {
        if (_state.value.saving) return
        if (_state.value.document == null) { _events.trySend(ImageEditEvent.Close); return }
        closing = true
        draftSaveJob?.cancel()
        _state.update { it.copy(saving = true) }
        viewModelScope.launch {
            pauseRendering()
            val okay = if (keepDraft) persistDraft() else draftMutex.withLock {
                draftRecord?.let { record ->
                    withContext(Dispatchers.IO) { draftStore.discard(record.id) }.isSuccess
                } ?: true
            }
            if (okay) _events.send(ImageEditEvent.Close)
            else {
                closing = false
                _state.update { it.copy(saving = false) }
                refreshPreview()
                _events.trySend(ImageEditEvent.Message(appContext.getString(R.string.image_draft_close_failed)))
            }
        }
    }

    private suspend fun pauseRendering() {
        val selecting = selectionJob
        cancelAutomaticSelection()
        selecting?.cancelAndJoin()
        previewJob?.cancelAndJoin()
        estimateJob?.cancelAndJoin()
        imageSource?.release()
    }

    private fun draftError(reason: DraftFailure): String = appContext.getString(when (reason) {
        DraftFailure.BUSY -> R.string.image_draft_busy
        DraftFailure.UNSUPPORTED -> R.string.image_draft_unsupported
        DraftFailure.CORRUPT, DraftFailure.MISSING_SOURCE -> R.string.image_draft_corrupt
        DraftFailure.CONFLICT -> R.string.image_draft_conflict
        DraftFailure.TOO_LARGE -> R.string.image_draft_too_large
        DraftFailure.IO -> R.string.image_draft_failed
    })

    // ---- 編集操作 ----

    fun rotateRight() = reshape(
        transformOthers = { layer, canvas -> CanvasTransforms.rotateRight(layer, canvas, ::textSizeOf) },
        pointMap = CanvasTransforms::rotateRightMap,
        transformImage = { it.rotatedRight() },
    )

    fun rotateLeft() = reshape(
        transformOthers = { layer, canvas -> CanvasTransforms.rotateLeft(layer, canvas, ::textSizeOf) },
        pointMap = CanvasTransforms::rotateLeftMap,
        transformImage = { it.rotatedLeft() },
    )

    fun flipHorizontal() = reshape(
        transformOthers = { layer, canvas -> CanvasTransforms.flipHorizontal(layer, canvas, ::textSizeOf) },
        pointMap = CanvasTransforms::flipHorizontalMap,
        transformImage = { it.copy(flipH = !it.flipH) },
    )

    fun flipVertical() = reshape(
        transformOthers = { layer, canvas -> CanvasTransforms.flipVertical(layer, canvas, ::textSizeOf) },
        pointMap = CanvasTransforms::flipVerticalMap,
        transformImage = { it.copy(flipV = !it.flipV) },
    )

    /** 切り抜きを確定する。[rect] は現在の論理キャンバス座標 (見たままの向き)。 */
    fun applyCrop(rect: EditRect) {
        if (_state.value.saving) return
        val doc = _state.value.document ?: return
        val layer = doc.activeLayer as? Layer.Image ?: return
        val sourceRect = canvasRectToSourceRect(layer, rect) ?: return
        val cropped = layer.withCrop(sourceRect)
        history.record(doc)
        // 切り抜くと原点が動く。後から描いた線や文字を同じ分だけずらして追従させる。
        val next = doc.copy(
            layers = doc.layers.map { other ->
                if (other.id == layer.id) cropped
                else CanvasTransforms.translate(other, -rect.left, -rect.top)
            },
            selection = doc.selection?.mapPoints(
                CanvasTransforms.translateMap(-rect.left, -rect.top),
            ),
        ).withCanvasFitting(cropped.logicalSize)
        applyDocument(next, recordHistory = false)
    }

    /** 切り抜きを解除して元の範囲に戻す。 */
    fun resetCrop() {
        if (_state.value.saving) return
        val doc = _state.value.document ?: return
        val layer = doc.activeLayer as? Layer.Image ?: return
        val crop = layer.crop ?: return
        val restored = layer.withoutCrop()
        history.record(doc)
        // 解除で原点が元へ戻るので、線や文字も元の位置関係に戻す。
        val next = doc.copy(
            layers = doc.layers.map { other ->
                if (other.id == layer.id) restored
                else CanvasTransforms.translate(other, crop.left, crop.top)
            },
            selection = doc.selection?.mapPoints(
                CanvasTransforms.translateMap(crop.left, crop.top),
            ),
        ).withCanvasFitting(restored.logicalSize)
        applyDocument(next, recordHistory = false)
    }

    /**
     * キャンバスの形が変わる操作 (回転・反転) をまとめて扱う。
     * 画像レイヤーは自分のフィールドを書き換え、その他のレイヤーは座標系を追従させる。
     */
    private fun reshape(
        transformOthers: (Layer, EditSize) -> Layer,
        /** 選択範囲を追従させる座標変換。レイヤーと同じ式を使う (CanvasTransforms が正本)。 */
        pointMap: (EditSize) -> (EditPoint) -> EditPoint,
        transformImage: (Layer.Image) -> Layer.Image,
    ) {
        if (_state.value.saving) return
        val doc = _state.value.document ?: return
        val image = doc.activeLayer as? Layer.Image ?: return
        history.record(doc)
        val canvas = EditSize(doc.canvas.width, doc.canvas.height)
        val transformedImage = transformImage(image)
        val next = doc.copy(
            layers = doc.layers.map { layer ->
                if (layer.id == image.id) transformedImage else transformOthers(layer, canvas)
            },
            selection = doc.selection?.mapPoints(pointMap(canvas)),
        ).withCanvasFitting(transformedImage.logicalSize)
        applyDocument(next, recordHistory = false)
    }

    /** テキストが占める大きさ (論理キャンバス座標)。座標変換で中心を求めるのに使う。 */
    private fun textSizeOf(layer: Layer.Text): EditSize {
        val bounds = DocumentRenderer.measureText(layer)
        return EditSize(
            width = bounds.width.toInt().coerceAtLeast(1),
            height = bounds.height.toInt().coerceAtLeast(1),
        )
    }

    /** 出力の長辺を [longEdge] px にする (解像度の変更)。 */
    fun setOutputLongEdge(longEdge: Int) {
        if (_state.value.saving) return
        val doc = _state.value.document ?: return
        val max = maxOf(doc.canvas.width, doc.canvas.height)
        val clamped = longEdge.coerceIn(minOf(MIN_OUTPUT_LONG_EDGE, max), minOf(max, MAX_OUTPUT_LONG_EDGE))
        if (clamped == doc.outputSize.longEdge) return
        history.record(doc)
        applyDocument(doc.withOutputLongEdge(clamped))
    }

    /** 出力を元の [percent] % にする。 */
    fun setOutputPercent(percent: Int) {
        val doc = _state.value.document ?: return
        val max = maxOf(doc.canvas.width, doc.canvas.height)
        setOutputLongEdge((max * percent / 100f).toInt())
    }

    fun setFormat(format: ImageFormat) {
        if (_state.value.saving) return
        val doc = _state.value.document ?: return
        if (doc.output.format == format) return
        applyDocument(doc.copy(output = doc.output.copy(format = format)), recordHistory = false)
    }

    fun setQuality(quality: Int) {
        if (_state.value.saving) return
        val doc = _state.value.document ?: return
        val q = quality.coerceIn(1, 100)
        if (doc.output.quality == q) return
        applyDocument(doc.copy(output = doc.output.copy(quality = q)), recordHistory = false)
    }

    fun setJpegBackground(color: Int) {
        val doc = _state.value.document ?: return
        setOutputPolicy(doc.output.copy(jpegBackground = color or (0xff shl 24)))
    }

    fun setMetadataPolicy(policy: MetadataPolicy) {
        val doc = _state.value.document ?: return
        setOutputPolicy(doc.output.copy(metadata = policy))
    }

    fun setTargetBytes(bytes: Int?) {
        val doc = _state.value.document ?: return
        if (bytes != null && bytes <= 0) return
        setOutputPolicy(doc.output.copy(targetBytes = bytes))
    }

    /** 出力設定だけなら表示画像と選択を描き直す必要はない。 */
    private fun setOutputPolicy(output: OutputSpec) {
        val doc = _state.value.document ?: return
        if (_state.value.saving || mosaicSession != null || output == doc.output) return
        targetRetryRequest = null
        _state.update { it.copy(
            document = doc.copy(output = output), dirty = true, estimatedBytes = null,
            targetSizeFailure = null, memorySuggestion = null,
        ) }
        requestEstimate()
    }

    fun undo() {
        if (_state.value.saving) return
        cancelAutomaticSelection()
        mosaicSession?.let { if (it.undo()) updateMosaicPreview(); return }
        val current = _state.value.document ?: return
        val previous = history.undo(current) ?: return
        applyDocument(previous, recordHistory = false)
    }

    fun redo() {
        if (_state.value.saving) return
        cancelAutomaticSelection()
        mosaicSession?.let { if (it.redo()) updateMosaicPreview(); return }
        val current = _state.value.document ?: return
        val next = history.redo(current) ?: return
        applyDocument(next, recordHistory = false)
    }

    fun selectTool(tool: EditTool?) {
        if (_state.value.saving) return
        cancelAutomaticSelection()
        cancelMosaic()
        _state.update { it.copy(activeTool = if (it.activeTool == tool) null else tool) }
        if (_state.value.activeTool == EditTool.RESIZE) requestEstimate()
    }

    // ---- ブラシ / 消しゴム (v2) ----

    /** 1 本描き終わったときに呼ぶ。ストロークは点列のまま積む (画素には焼かない)。 */
    fun addStroke(stroke: Stroke) {
        if (_state.value.saving) return
        if (stroke.points.isEmpty()) return
        val doc = _state.value.document ?: return
        history.record(doc)
        val target = doc.layers.filterIsInstance<Layer.Drawing>().lastOrNull()
        val next = if (target == null) {
            // 最初の 1 本。描画用のレイヤーを画像の上に作る。
            doc.copy(
                layers = doc.layers + Layer.Drawing(
                    id = "draw-${doc.layers.size}",
                    name = appContext.getString(R.string.image_drawing_layer),
                    strokes = listOf(stroke),
                ),
            )
        } else {
            doc.updateLayer(target.id) { (it as Layer.Drawing).plus(stroke) }
        }
        applyDocument(next, recordHistory = false)
    }

    // ---- テキスト (v2) ----

    /** キャンバス中央に新しいテキストを置き、それを編集対象にする。 */
    fun addText(initialSizePx: Float, color: Int) {
        if (_state.value.saving) return
        val doc = _state.value.document ?: return
        history.record(doc)
        val id = "text-${doc.layers.size}"
        val layer = Layer.Text(
            id = id,
            name = appContext.getString(R.string.image_text),
            text = "",
            style = TextStyleSpec(sizePx = initialSizePx, color = color),
            transform = LayerTransform(
                offsetX = doc.canvas.width * 0.1f,
                offsetY = doc.canvas.height * 0.45f,
            ),
        )
        _state.update { it.copy(editingTextId = id) }
        applyDocument(doc.copy(layers = doc.layers + layer), recordHistory = false)
    }

    /**
     * 編集中テキストの内容・見た目を更新する。
     * ここは履歴に積まない — 打ち間違いは入力欄でそのまま直せるので、
     * 1 文字ごとに Undo 履歴が伸びる方が邪魔になる。
     */
    fun updateText(block: (Layer.Text) -> Layer.Text) {
        if (_state.value.saving) return
        val doc = _state.value.document ?: return
        val id = _state.value.editingTextId ?: return
        val current = doc.layers.firstOrNull { it.id == id } as? Layer.Text ?: return
        applyDocument(doc.updateLayer(id) { block(current) }, recordHistory = false)
    }

    /** テキストを指で動かす。指を離したとき ([commitTextMove]) に履歴へ積む。 */
    fun moveEditingText(dx: Float, dy: Float) {
        if (_state.value.saving) return
        val doc = _state.value.document ?: return
        val id = _state.value.editingTextId ?: return
        if (!textMoveInProgress) {
            history.record(doc)
            textMoveInProgress = true
            draftSaveJob?.cancel()
        }
        applyDocument(
            doc.updateLayer(id) { (it as Layer.Text).movedBy(dx, dy) },
            recordHistory = false,
        )
    }

    fun commitTextMove() {
        textMoveInProgress = false
        scheduleDraft()
    }

    /** 編集中のテキストを消す。空のまま完了したときも呼ばれる。 */
    fun deleteEditingText() {
        if (_state.value.saving) return
        val doc = _state.value.document ?: return
        val id = _state.value.editingTextId ?: return
        history.record(doc)
        _state.update { it.copy(editingTextId = null) }
        applyDocument(doc.copy(layers = doc.layers.filterNot { it.id == id }), recordHistory = false)
    }

    /** 編集対象を切り替える (null で編集をやめる)。中身が空のテキストは残さず消す。 */
    fun selectText(id: String?) {
        if (_state.value.saving) return
        val doc = _state.value.document
        val current = _state.value.editingTextId
        if (doc != null && current != null && current != id) {
            val layer = doc.layers.firstOrNull { it.id == current } as? Layer.Text
            if (layer != null && layer.text.isBlank()) {
                applyDocument(
                    doc.copy(layers = doc.layers.filterNot { it.id == current }),
                    recordHistory = false,
                )
            }
        }
        _state.update { it.copy(editingTextId = id) }
    }

    private var textMoveInProgress = false

    // ---- 選択範囲 (v3) ----

    fun selectObject(point: EditPoint, mode: SelectionMode) {
        val state = _state.value
        val doc = state.document ?: return
        if (state.saving || state.mosaicDraft != null || state.previewing || state.previewFailed ||
            state.activeTool != EditTool.SELECT
        ) return
        cancelAutomaticSelection()
        val request = selectionRequest
        val resolve = sourceResolver()
        _state.update { it.copy(selectingObject = true) }
        selectionJob = viewModelScope.launch {
            try {
                val work = withContext(Dispatchers.Default) {
                    val context = currentCoroutineContext()
                    ImageRenderResources.run(appContext, doc, ImageWork.SELECTION) { edge ->
                        context.ensureActive()
                        // UI の Bitmap を推論側で解放しないよう、専用の縮小画像を作る。
                        val bitmap = DocumentRenderer.render(doc, resolve, targetLongEdge = edge) {
                            context.ensureActive()
                        }.getOrNull() ?: return@run ObjectSelectionResult.Failed
                        try {
                            ObjectSelectionEngine.select(appContext, bitmap, point, doc.canvasSize) {
                                context.ensureActive()
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
                val result = when (work) {
                    is ImageWorkResult.Completed -> work.value
                    is ImageWorkResult.Rejected -> ObjectSelectionResult.MemoryLimited
                }
                // 選択の解除・ツール変更・編集が先に進んでいれば古い結果を捨てる。
                if (selectionRequest != request || _state.value.document !== doc) return@launch
                when (result) {
                    is ObjectSelectionResult.Success -> updateSelection(
                        doc.selection.applying(mode, result.selection), cancelPending = false,
                    )
                    ObjectSelectionResult.Empty -> objectSelectionMessage(R.string.image_object_empty)
                    ObjectSelectionResult.Unavailable -> objectSelectionMessage(R.string.image_object_unavailable)
                    ObjectSelectionResult.Failed -> objectSelectionMessage(R.string.image_object_failed)
                    ObjectSelectionResult.MemoryLimited -> objectSelectionMessage(R.string.image_memory_busy)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (selectionRequest == request) objectSelectionMessage(R.string.image_object_failed)
            } finally {
                if (selectionRequest == request) _state.update { it.copy(selectingObject = false) }
            }
        }
    }

    fun cancelAutomaticSelection() {
        selectionRequest++
        selectionJob?.cancel()
        selectionJob = null
        _state.update { it.copy(selectingObject = false) }
    }

    private fun objectSelectionMessage(message: Int) {
        _events.trySend(ImageEditEvent.Message(appContext.getString(message)))
    }

    /** 一筆・一回の選択を Undo 一手にする。モザイク調整中は未確定の範囲だけを変える。 */
    fun applySelection(mode: SelectionMode, drawn: SelectionSpec) {
        val area = currentSelection()
        updateSelection(area.applying(mode, drawn))
    }

    fun invertSelection() {
        val doc = _state.value.document ?: return
        updateSelection(currentSelection().invertedIn(doc.canvasSize))
    }

    fun clearSelection() = updateSelection(null)

    private fun currentSelection(): SelectionSpec? = mosaicSession?.draft?.area?.takeUnless { it.isEmpty }
        ?: if (mosaicSession == null) _state.value.document?.selection else null

    fun selectionBrushFailed() {
        _events.trySend(ImageEditEvent.Message(appContext.getString(R.string.image_selection_brush_failed)))
    }

    /** 選択範囲を [color] で塗る。 */
    fun fillSelection(color: Int) = addFill(FillMode.COLOR, color)

    /** 選択範囲を透明にする (下の写真ごとくり抜く)。 */
    fun eraseSelection() = addFill(FillMode.CLEAR, 0)

    fun beginMosaic() {
        val doc = _state.value.document ?: return
        val area = doc.selection?.takeUnless { it.isEmpty } ?: return
        if (_state.value.saving || mosaicSession != null) return
        cancelAutomaticSelection()
        mosaicSession = MosaicEditSession.create(doc, Layer.Mosaic(
            id = doc.freshLayerId("mosaic"), name = appContext.getString(R.string.image_mosaic), area = area,
            blockSizePx = (minOf(doc.canvas.width, doc.canvas.height) * 0.025f).coerceAtLeast(2f),
        ))
        updateMosaicPreview()
    }

    fun editMosaic(id: String) {
        val doc = _state.value.document ?: return
        if (_state.value.saving || mosaicSession != null) return
        val session = MosaicEditSession.edit(doc, id) ?: return
        cancelAutomaticSelection()
        mosaicSession = session
        _state.update { it.copy(activeTool = EditTool.SELECT) }
        updateMosaicPreview()
    }

    fun toggleMosaicArea() {
        if (mosaicSession == null || _state.value.saving) return
        mosaicSession?.commitSize()
        _state.update { it.copy(mosaicSelectingArea = !it.mosaicSelectingArea) }
        refreshPreview()
    }

    fun setMosaicBlockSize(size: Float) {
        val session = mosaicSession ?: return
        if (!size.isFinite() || _state.value.saving) return
        session.setBlockSize(size.coerceIn(2f, session.maximumBlockSize))
        updateMosaicPreview(debounce = true)
    }

    fun commitMosaicSize() {
        mosaicSession?.commitSize()
        _state.update { it.copy(canUndo = mosaicSession?.canUndo ?: history.canUndo) }
    }

    private fun updateMosaicPreview(debounce: Boolean = false) {
        val session = mosaicSession ?: return
        _state.update { it.copy(mosaicDraft = session.draft, mosaicEditingExisting = session.existing,
            mosaicMaximumBlockSize = session.maximumBlockSize, canUndo = session.canUndo, canRedo = session.canRedo) }
        if (!_state.value.mosaicSelectingArea) refreshPreview(debounce)
    }

    fun commitMosaic() {
        if (_state.value.previewing || _state.value.previewFailed || _state.value.saving || _state.value.mosaicSelectingArea) return
        val session = mosaicSession ?: return
        val doc = _state.value.document ?: return
        if (doc !== session.base) { cancelMosaic(); return }
        val committed = session.commit()
        if (committed == doc) { cancelMosaic(); return }
        history.record(doc)
        mosaicSession = null
        applyDocument(committed, recordHistory = false)
    }

    fun deleteMosaic() {
        val session = mosaicSession ?: return
        if (!session.existing || _state.value.saving || _state.value.document !== session.base) return
        history.record(session.base)
        mosaicSession = null
        applyDocument(session.delete(), recordHistory = false)
    }

    fun cancelMosaic() {
        if (mosaicSession == null) return
        mosaicSession = null
        _state.update { it.copy(mosaicDraft = null, mosaicSelectingArea = false, mosaicEditingExisting = false,
            canUndo = history.canUndo, canRedo = history.canRedo) }
        refreshPreview()
    }

    /**
     * 塗り / 透明化をレイヤーとして積む。画素は書き換えないので、Undo で完全に戻せるし
     * 保存時には原寸で描き直される。
     */
    private fun addFill(mode: FillMode, color: Int) {
        if (_state.value.saving) return
        val doc = _state.value.document ?: return
        val area = doc.selection ?: return
        if (area.isEmpty) return
        history.record(doc)
        val nameRes = if (mode == FillMode.CLEAR) {
            R.string.image_fill_layer_clear
        } else {
            R.string.image_fill_layer_color
        }
        val next = doc.copy(
            layers = doc.layers + Layer.Fill(
                id = doc.freshLayerId("fill"),
                name = appContext.getString(nameRes),
                area = area,
                color = color,
                mode = mode,
            ),
        )
        applyDocument(next, recordHistory = false)
    }

    /**
     * 選択が変わってもプレビューの絵は変わらない (枠は Compose 側が上に描く) ので、
     * 描き直さずに状態だけ差し替える。写真 1 枚の再レンダリングは数百 ms かかるため、
     * なぞっている間これを走らせると選択が明らかにもたつく。
     */
    private fun updateSelection(next: SelectionSpec?, cancelPending: Boolean = true) {
        if (_state.value.saving) return
        if (cancelPending) cancelAutomaticSelection()
        val session = mosaicSession
        if (session != null) {
            if (!_state.value.mosaicSelectingArea) return
            session.setArea(next)
            updateMosaicPreview()
            return
        }
        val doc = _state.value.document ?: return
        if (doc.selection == next) return
        history.record(doc)
        _state.update { it.copy(document = doc.copy(selection = next), dirty = true,
            canUndo = history.canUndo, canRedo = history.canRedo) }
    }

    /** まだ使われていないレイヤー ID を作る。レイヤーを消した後でも衝突しない。 */
    private fun EditDocument.freshLayerId(prefix: String): String {
        var n = layers.size
        while (layers.any { it.id == "$prefix-$n" }) n++
        return "$prefix-$n"
    }

    private fun applyDocument(doc: EditDocument, recordHistory: Boolean = true) {
        mosaicSession = null
        cancelAutomaticSelection()
        targetRetryRequest = null
        _state.update {
            it.copy(
                document = doc,
                targetSizeFailure = null,
                previewTransparency = doc.transparency(),
                mosaicDraft = null,
                mosaicSelectingArea = false,
                mosaicEditingExisting = false,
                dirty = true,
                canUndo = history.canUndo,
                canRedo = history.canRedo,
                // ドキュメントが変わったら前回の実測値は無効。
                estimatedBytes = null,
                estimateMemoryLimited = false,
                memorySuggestion = null,
            )
        }
        refreshPreview()
        if (recordHistory || _state.value.activeTool == EditTool.RESIZE) requestEstimate()
    }

    // ---- プレビュー ----

    /** ひとつ前に表示していたプレビュー。Compose が直前のフレームで描いている間だけ予算に数える。 */
    private var previousPreview: Bitmap? = null

    private fun refreshPreview(debounce: Boolean = false) {
        val base = _state.value.document ?: return
        val doc = mosaicSession?.preview(showEffect = !_state.value.mosaicSelectingArea) ?: base
        val resolve = sourceResolver()
        previewJob?.cancel()
        _state.update { it.copy(previewing = true, previewFailed = false) }
        previewJob = viewModelScope.launch {
            // UI へ渡す前にキャンセルされた画像は、この所有者が必ず解放する。
            var ownedBitmap: Bitmap? = null
            var transparency = doc.transparency()
            try {
                if (debounce) delay(100)
                val work = withContext(Dispatchers.Default) {
                    val context = currentCoroutineContext()
                    ImageRenderResources.run(appContext, doc, ImageWork.PREVIEW) { edge ->
                        context.ensureActive()
                        DocumentRenderer.render(doc, resolve, targetLongEdge = edge) {
                            context.ensureActive()
                        }.getOrNull()?.also {
                            ownedBitmap = it
                            if (transparency != Transparency.OPAQUE && DocumentRenderer.hasTransparency(it) { context.ensureActive() }) {
                                transparency = Transparency.HAS_ALPHA
                            }
                            ImageRenderResources.retainPreview(it)
                        }
                    }
                }
                val bitmap = (work as? ImageWorkResult.Completed)?.value
                if (bitmap == null) {
                    val message = if (work is ImageWorkResult.Rejected) R.string.image_memory_busy
                        else R.string.image_preview_failed
                    _events.trySend(ImageEditEvent.Message(appContext.getString(message)))
                } else {
                    // Compose の前フレームが参照する旧画像 (ひとつ前) までは共通予算に数え、
                    // それより古いものは外す。外さないと、GC が走るまで編集のたびに
                    // 「使用中」が積み上がり、やがてすべての操作を断るようになる。
                    val replaced = _state.value.preview
                    previousPreview?.let { if (it !== bitmap && it !== replaced) ImageRenderResources.releasePreview(it) }
                    previousPreview = replaced
                    _state.update { it.copy(preview = bitmap, previewTransparency = transparency) }
                    ownedBitmap = null
                }
                _state.update { it.copy(previewing = false, previewFailed = bitmap == null) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(previewing = false, previewFailed = true) }
                _events.trySend(ImageEditEvent.Message(appContext.getString(R.string.image_preview_failed)))
            } finally {
                ownedBitmap?.recycle()
            }
        }
    }

    /**
     * 保存したときのファイルサイズを**実測**する。
     * 予測式ではなく実際に原寸でエンコードして測るので正確だが数百 ms かかる。
     * 呼ぶのは入力が落ち着いてから (UI 側で debounce する)。
     */
    fun requestEstimate() {
        val doc = _state.value.document ?: return
        if (_state.value.saving) return
        val file = sourceFile ?: return
        val fingerprint = sourceFingerprint ?: return
        estimateJob?.cancel()
        val request = ++estimateRequest
        _state.update { it.copy(estimating = true, estimatedBytes = null, estimateMemoryLimited = false) }
        estimateJob = viewModelScope.launch {
            try {
                delay(250)
                val work = withContext(Dispatchers.Default) {
                    val context = currentCoroutineContext()
                    ImageRenderResources.run(appContext, doc, ImageWork.EXPORT) {
                        // 容量計測も同じ JPEG 背景と撮影情報を適用し、最終ファイルを測る。
                        val measurement = doc.copy(output = doc.output.copy(targetBytes = null))
                        exportCoordinator.prepare(measurement, sourceResolver(), file, fingerprint) {
                            context.ensureActive()
                        }.getOrNull()?.use { image ->
                            image.fingerprint.size.takeIf { it <= Int.MAX_VALUE }?.toInt()
                        }
                    }
                }
                if (request == estimateRequest && _state.value.document === doc) {
                    _state.update { it.copy(
                        estimatedBytes = (work as? ImageWorkResult.Completed)?.value,
                        estimateMemoryLimited = work is ImageWorkResult.Rejected,
                    ) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 見積もれなくても編集データは保持する。保存側で失敗理由を表示する。
            } finally {
                if (request == estimateRequest) _state.update { it.copy(estimating = false) }
            }
        }
    }

    // ---- 保存 ----

    fun save(request: SaveRequest) {
        val doc = _state.value.document ?: return
        val file = sourceFile ?: return
        val fingerprint = sourceFingerprint ?: return
        if (_state.value.saving || _state.value.mosaicDraft != null || unconfirmedReceipt != null) return
        if (request.overwrite && (!_state.value.canOverwrite ||
                !SaveNaming.canOverwrite(_state.value.originalName, doc.output.format))
        ) {
            showExportFailure(ExportFailure.DESTINATION_EXISTS)
            return
        }
        val previousSelection = selectionJob
        cancelAutomaticSelection()
        estimateRequest++
        _state.update { it.copy(saving = true, estimating = false) }
        viewModelScope.launch {
            // Dispatcher を戻る瞬間のキャンセルでも、一時ファイルの所有者を失わない。
            var ownedPrepared: PreparedImage? = null
            try {
                estimateJob?.cancelAndJoin()
                previewJob?.cancelAndJoin()
                previousSelection?.cancelAndJoin()
                val work = withContext(Dispatchers.Default) {
                    val context = currentCoroutineContext()
                    ImageRenderResources.run(appContext, doc, ImageWork.EXPORT) {
                        try {
                            exportCoordinator.prepare(
                                doc, sourceResolver(), file, fingerprint,
                            ) { context.ensureActive() }.also { ownedPrepared = it.getOrNull() }
                        } finally {
                            imageSource?.release()
                        }
                    }
                }
                val prepared = when (work) {
                    is ImageWorkResult.Completed -> work.value
                    is ImageWorkResult.Rejected -> {
                        _state.update { it.copy(
                            saving = false, previewing = false,
                            memorySuggestion = work.suggestedLongEdge?.let { edge -> doc.withOutputLongEdge(edge).outputSize },
                        ) }
                        if (work.suggestedLongEdge == null) {
                            _events.trySend(ImageEditEvent.Message(appContext.getString(R.string.image_memory_busy)))
                        }
                        refreshPreview()
                        return@launch
                    }
                }
                when (prepared) {
                    is Result.Failure -> {
                        _state.update { it.copy(saving = false, previewing = false) }
                        val failure = prepared.error
                        if (failure.reason == ExportFailure.TARGET_TOO_SMALL && doc.output.targetBytes != null) {
                            targetRetryRequest = request
                            _state.update { it.copy(targetSizeFailure = TargetSizeFailure(
                                doc.output.targetBytes,
                                failure.actualBytes ?: 0,
                                failure.suggestedLongEdge?.let { edge -> doc.withOutputLongEdge(edge).outputSize },
                            )) }
                        } else showExportFailure(failure.reason)
                        refreshPreview()
                    }
                    is Result.Success -> {
                        exportMetadataWarning = prepared.value.metadataWarning
                        if (request.chooseLocation || sourceUri is FileUri.Saf) {
                            preparedForPicker = prepared.value
                            ownedPrepared = null
                            _events.send(ImageEditEvent.ChooseDestination(
                                SaveNaming.editedName(_state.value.fileName, doc.output.format),
                                doc.output.format.mimeType,
                            ))
                        } else {
                            prepared.value.use { image ->
                                // 最終配置に入ったらキャンセルで完了結果を失わない。
                                withContext(NonCancellable) {
                                    val remote = sourceUri as? FileUri.Remote
                                    val destination = remote?.let { ExternalImageExport.newSibling(it, _state.value.fileName, doc.output.format) }
                                        ?: originalFile?.takeIf { request.overwrite }?.let { FileUri.Local(it.absolutePath) }
                                    if (destination != null) {
                                        unconfirmedReceipt = ExportReceipt(destination, image.fingerprint)
                                        persistDraft()
                                    }
                                    val outcome = withContext(Dispatchers.IO) {
                                        when (val source = sourceUri) {
                                            is FileUri.Remote -> externalExport.deliver(image, destination!!, source)
                                            else -> LocalImageExport().deliver(
                                                image,
                                                originalFile ?: file,
                                                originalFingerprint ?: fingerprint, doc.output.format, request.overwrite,
                                            )
                                        }
                                    }
                                    finishExport(outcome)
                                }
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(saving = false, previewing = false) }
                throw cancelled
            } catch (_: Exception) {
                preparedForPicker?.close()
                preparedForPicker = null
                _state.update { it.copy(saving = false, previewing = false) }
                showExportFailure(ExportFailure.WRITE_FAILED)
            } finally {
                ownedPrepared?.close()
            }
        }
    }

    fun dismissTargetSizeFailure() {
        targetRetryRequest = null
        _state.update { it.copy(targetSizeFailure = null) }
    }

    fun applyTargetSizeSuggestion() {
        val size = _state.value.targetSizeFailure?.suggestedSize ?: return
        dismissTargetSizeFailure()
        setOutputLongEdge(size.longEdge)
        selectTool(EditTool.RESIZE)
    }

    fun saveWithoutTarget() {
        val request = targetRetryRequest ?: return
        dismissTargetSizeFailure()
        setTargetBytes(null)
        save(request)
    }

    fun dismissMemorySuggestion() {
        _state.update { it.copy(memorySuggestion = null) }
    }

    fun applyMemorySuggestion() {
        val size = _state.value.memorySuggestion ?: return
        dismissMemorySuggestion()
        setOutputLongEdge(size.longEdge)
        selectTool(EditTool.RESIZE)
    }

    /** ACTION_CREATE_DOCUMENT が返した新規出力だけを受け取る。null は取消。 */
    fun destinationSelected(uri: String?) {
        val prepared = preparedForPicker ?: return
        preparedForPicker = null
        if (uri == null) {
            prepared.close()
            _state.update { it.copy(saving = false, previewing = false) }
            refreshPreview()
            return
        }
        viewModelScope.launch {
            prepared.use { image ->
                withContext(NonCancellable) {
                    unconfirmedReceipt = ExportReceipt(FileUri.Saf(uri), image.fingerprint)
                    persistDraft()
                    val outcome = withContext(Dispatchers.IO) {
                        externalExport.deliver(image, FileUri.Saf(uri), sourceUri)
                    }
                    finishExport(outcome)
                }
            }
        }.invokeOnCompletion { prepared.close() }
    }

    fun verifySavedImage() {
        val receipt = unconfirmedReceipt ?: return
        if (_state.value.saving) return
        _state.update { it.copy(saving = true) }
        viewModelScope.launch {
            withContext(NonCancellable) {
                val outcome = withContext(Dispatchers.IO) { externalExport.verify(receipt) }
                finishExport(outcome)
            }
        }
    }

    fun dismissSaveVerification() {
        if (_state.value.saving) return
        unconfirmedReceipt = null
        scheduleDraft()
        _state.update { it.copy(unconfirmedSave = null) }
        refreshPreview()
    }

    private suspend fun finishExport(result: ImageExportResult) {
        val previousReceipt = unconfirmedReceipt
        if (result is ImageExportResult.Saved && previousReceipt?.destination == originalFile?.let { FileUri.Local(it.absolutePath) }) {
            originalFingerprint = previousReceipt?.expected ?: originalFingerprint
        }
        unconfirmedReceipt = (result as? ImageExportResult.Unconfirmed)?.receipt
        _state.update {
            it.copy(
                previewing = false,
                dirty = if (result is ImageExportResult.Saved) false else it.dirty,
                unconfirmedSave = unconfirmedReceipt?.destination?.displayName(),
            )
        }
        persistDraft()
        _state.update { it.copy(saving = false) }
        refreshPreview()
        when (result) {
            is ImageExportResult.Saved -> _events.trySend(ImageEditEvent.Saved(result.displayPath, exportMetadataWarning))
            is ImageExportResult.Unconfirmed -> Unit // 画面の確認ダイアログから同じ URI を再検証する。
            is ImageExportResult.Failed -> {
                showExportFailure(result.reason, result.displayPath)
            }
        }
    }

    private fun showExportFailure(reason: ExportFailure, displayPath: String? = null) {
        val text = appContext.getString(when (reason) {
            ExportFailure.SOURCE_CHANGED -> R.string.image_export_source_changed
            ExportFailure.SOURCE_UNREADABLE -> R.string.image_export_source_unreadable
            ExportFailure.NOT_ENOUGH_MEMORY -> R.string.image_not_enough_memory
            ExportFailure.RENDER_FAILED -> R.string.image_preview_failed
            ExportFailure.ENCODE_FAILED -> R.string.image_encode_failed
            ExportFailure.INVALID_OUTPUT -> R.string.image_export_invalid
            ExportFailure.TARGET_TOO_SMALL -> R.string.image_export_target_small
            ExportFailure.ATOMIC_REPLACE_UNAVAILABLE -> R.string.image_export_replace_unavailable
            ExportFailure.DESTINATION_EXISTS -> R.string.image_export_conflict
            ExportFailure.VERIFICATION_FAILED -> R.string.image_export_verify_failed
            ExportFailure.WRITE_FAILED -> R.string.write_failed
        })
        _events.trySend(ImageEditEvent.Message(
            appContext.getString(R.string.image_save_failed_reason, text) +
                if (displayPath == null) "" else "\n$displayPath",
        ))
    }

    override fun onCleared() {
        draftSaveJob?.cancel()
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { draftStore.close() }
        selectionJob?.cancel()
        previewJob?.cancel()
        estimateJob?.cancel()
        imageSource?.release()
        // 閉じた画面のプレビューは、次に開く編集画面の予算に数えない。
        _state.value.preview?.let(ImageRenderResources::releasePreview)
        previousPreview?.let(ImageRenderResources::releasePreview)
        previousPreview = null
        preparedForPicker?.close()
        preparedForPicker = null
        super.onCleared()
    }

    // ---- 内部 ----

    private fun sourceResolver(): (String) -> ImageSource? {
        val src = imageSource
        val key = (_state.value.document?.layers?.firstOrNull { it is Layer.Image } as? Layer.Image)?.sourceKey
        return { requested -> if (key != null && requested == key) src else null }
    }

    /**
     * 論理キャンバス座標 (= 回転・反転を適用した「見たまま」) の矩形を、
     * 元画像の座標系へ写す。切り抜きは元画像座標で記録するので、この逆変換が要る。
     *
     * 描画は `反転 → 回転 → 素の画像` の順に効くので、解くときは逆順に戻す。
     */
    private fun canvasRectToSourceRect(layer: Layer.Image, rect: EditRect): EditRect? {
        val crop = layer.cropRect
        val logical = layer.logicalSize

        // 見た目の中での正規化座標 (0..1)
        var x0 = (rect.left / logical.width).coerceIn(0f, 1f)
        var y0 = (rect.top / logical.height).coerceIn(0f, 1f)
        var x1 = (rect.right / logical.width).coerceIn(0f, 1f)
        var y1 = (rect.bottom / logical.height).coerceIn(0f, 1f)

        // 1) 反転を戻す
        if (layer.flipH) {
            val l = 1f - x1
            x1 = 1f - x0
            x0 = l
        }
        if (layer.flipV) {
            val t = 1f - y1
            y1 = 1f - y0
            y0 = t
        }

        // 2) 回転を戻す (u,v = 回転前の正規化座標)
        val u0: Float
        val v0: Float
        val u1: Float
        val v1: Float
        when (layer.quarterTurns % 4) {
            1 -> { u0 = y0; v0 = 1f - x1; u1 = y1; v1 = 1f - x0 }
            2 -> { u0 = 1f - x1; v0 = 1f - y1; u1 = 1f - x0; v1 = 1f - y0 }
            3 -> { u0 = 1f - y1; v0 = x0; u1 = 1f - y0; v1 = x1 }
            else -> { u0 = x0; v0 = y0; u1 = x1; v1 = y1 }
        }

        // 3) 現在の切り抜き範囲の中の相対位置 → 元画像座標
        val out = EditRect(
            left = crop.left + u0 * crop.width,
            top = crop.top + v0 * crop.height,
            right = crop.left + u1 * crop.width,
            bottom = crop.top + v1 * crop.height,
        )
        return if (out.isEmpty) null else out
    }

    companion object {
        /** 出力の上限。これを超える画像は出力倍率を下げた状態で開く。 */
        const val MAX_OUTPUT_LONG_EDGE: Int = RenderBudget.MAX_OUTPUT_EDGE

        const val MIN_OUTPUT_LONG_EDGE: Int = 16

        private const val DRAFT_ID = "image_draft_id"
        private const val LAYER_ID = "layer-0"
    }
}

/** 画面の状態。 */
data class ImageEditUiState(
    val draftStatus: ImageDraftStatus = ImageDraftStatus.PENDING,
    val draftError: String? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val fileName: String = "",
    val document: EditDocument? = null,
    val preview: Bitmap? = null,
    val previewing: Boolean = false,
    val previewFailed: Boolean = false,
    val mosaicDraft: Layer.Mosaic? = null,
    val mosaicSelectingArea: Boolean = false,
    val mosaicEditingExisting: Boolean = false,
    val mosaicMaximumBlockSize: Float = 3f,
    val selectingObject: Boolean = false,
    val activeTool: EditTool? = null,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val dirty: Boolean = false,
    val saving: Boolean = false,
    val estimating: Boolean = false,
    /** 保存したときの実測バイト数。null なら未計測。 */
    val estimatedBytes: Int? = null,
    val estimateMemoryLimited: Boolean = false,
    val memorySuggestion: EditSize? = null,
    val previewTransparency: Transparency = Transparency.UNKNOWN,
    val targetSizeFailure: TargetSizeFailure? = null,
    val originalBytes: Long = 0,
    /** 元画像が位置情報を持っているか (保存ダイアログの表示判断に使う)。 */
    val hasLocation: Boolean = false,
    /** 原子的なローカル置換を試せるか。形式変更は別名保存する。 */
    val canOverwrite: Boolean = false,
    val originalName: String = "",
    val unconfirmedSave: String? = null,
    /** 編集中のテキストレイヤー ID。null なら文字を触っていない。 */
    val editingTextId: String? = null,
) {
    val outputSize: EditSize? get() = document?.outputSize

    /** 編集中のテキストレイヤー。 */
    val editingText: Layer.Text?
        get() = editingTextId?.let { id ->
            document?.layers?.firstOrNull { it.id == id } as? Layer.Text
        }

    /** 既に置いてあるテキストレイヤー (切り替え用)。 */
    val textLayers: List<Layer.Text>
        get() = document?.layers?.filterIsInstance<Layer.Text>().orEmpty()

    /** いま選ばれている範囲。null なら選択なし。 */
    val selection: SelectionSpec? get() = if (mosaicDraft != null && mosaicSelectingArea) {
        mosaicDraft.area.takeUnless { it.isEmpty }
    } else document?.selection

    val mosaics: List<Layer.Mosaic> get() = document?.layers?.filterIsInstance<Layer.Mosaic>().orEmpty()

    /** 面積のある選択があるか (塗りつぶし等のボタンを出す判断に使う)。 */
    val hasSelection: Boolean get() = selection?.isEmpty == false
}

enum class ImageDraftStatus { PENDING, SAVED, FAILED }

/** ツールバーで選ぶツール。 */
enum class EditTool { CROP, RESIZE, SELECT, BRUSH, TEXT }

/** 保存の指定。 */
data class SaveRequest(
    val overwrite: Boolean,
    val chooseLocation: Boolean = false,
)

data class TargetSizeFailure(val targetBytes: Int, val actualBytes: Long, val suggestedSize: EditSize?)

sealed interface ImageEditEvent {
    data object Close : ImageEditEvent
    data class Message(val text: String) : ImageEditEvent
    data class Saved(val displayPath: String, val metadataWarning: Boolean = false) : ImageEditEvent
    data class ChooseDestination(val name: String, val mimeType: String) : ImageEditEvent
}
