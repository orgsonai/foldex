// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Zero to Ship

package com.zerotoship.foldex.ui.imageedit.engine

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Debug
import com.zerotoship.foldex.ui.imageedit.model.EditDocument
import java.lang.ref.WeakReference

/** 重い処理はこの入口を通す。枠待ちの後に空きメモリを読み直す。 */
internal object ImageRenderResources {
    private val gate = ImageWorkGate()
    private data class PreviewMemory(val bitmap: WeakReference<Bitmap>, val bytes: Long)
    private val previews = mutableListOf<PreviewMemory>()

    suspend fun <T> run(
        context: Context,
        doc: EditDocument,
        work: ImageWork,
        block: (targetLongEdge: Int?) -> T,
    ): ImageWorkResult<T> = gate.run {
        var plan = RenderBudget.plan(doc, work, snapshot(context).availableForWork(previewBytes()))
        if (plan is RenderAdmission.Rejected) {
            // 使い終わったプレビューや前の画面の画像は、GC が走るまで「使用中」に見える
            // (Bitmap の画素は GC で Java 側の参照が消えたときに解放される)。断る前に一度
            // 片付けさせ、空きを読み直す。これが無いと編集を続けるうちに空きが 0 に見えて、
            // すべての操作を断るようになる。
            reclaim()
            plan = RenderBudget.plan(doc, work, snapshot(context).availableForWork(previewBytes()))
        }
        when (val p = plan) {
            is RenderAdmission.Rejected -> ImageWorkResult.Rejected(p.suggestedLongEdge)
            is RenderAdmission.Allowed -> ImageWorkResult.Completed(block(p.targetLongEdge))
        }
    }

    /** UI に渡す前、枠を保持したまま登録。表示済み Bitmap は手動 recycle しない。 */
    fun retainPreview(bitmap: Bitmap) {
        synchronized(previews) {
            previews.add(PreviewMemory(WeakReference(bitmap), bitmap.allocationByteCount.toLong()))
        }
    }

    /**
     * もう画面に出さないプレビューを予算の計算から外す。Compose が直前のフレームで
     * まだ描いている可能性があるので recycle はせず、解放は GC に任せる。
     */
    fun releasePreview(bitmap: Bitmap) {
        synchronized(previews) {
            previews.removeAll { it.bitmap.get().let { b -> b == null || b === bitmap } }
        }
    }

    /** GC を促して、参照の切れた Bitmap の画素を返させる。 */
    private fun reclaim() {
        Runtime.getRuntime().gc()
        // 画素の解放は GC 後に別スレッド (Cleaner) で行われるので、少しだけ待つ。
        Thread.sleep(RECLAIM_WAIT_MS)
        Runtime.getRuntime().gc()
    }

    private const val RECLAIM_WAIT_MS = 80L

    private fun previewBytes(): Long = synchronized(previews) {
        var total = 0L
        val iterator = previews.iterator()
        while (iterator.hasNext()) {
            val preview = iterator.next()
            val bitmap = preview.bitmap.get()
            if (bitmap == null || bitmap.isRecycled) iterator.remove()
            else total += preview.bytes
        }
        total
    }

    private fun snapshot(context: Context): ImageMemorySnapshot {
        val manager = context.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        val runtime = Runtime.getRuntime()
        val used = runtime.totalMemory() - runtime.freeMemory()
        return ImageMemorySnapshot(
            memoryClassBytes = manager.memoryClass.toLong() * RenderBudget.MIB,
            managedFreeBytes = runtime.maxMemory() - used,
            managedUsedBytes = used,
            nativeUsedBytes = Debug.getNativeHeapAllocatedSize(),
            systemAvailableBytes = memory.availMem,
            systemThresholdBytes = memory.threshold,
            lowRam = manager.isLowRamDevice,
            lowMemory = memory.lowMemory,
        )
    }
}

internal sealed interface ImageWorkResult<out T> {
    data class Completed<T>(val value: T) : ImageWorkResult<T>
    data class Rejected(val suggestedLongEdge: Int?) : ImageWorkResult<Nothing>
}
