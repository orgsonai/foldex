// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Zero to Ship

package com.zerotoship.foldex.ui.viewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.size.pxOrElse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * TIFF を Coil で表示するためのデコーダ。中身は [TiffImage]。
 * ビューアだけでなく、一覧のサムネイルもこれで出る。
 */
class TiffCoilDecoder(
    private val source: ImageSource,
    private val options: Options,
) : Decoder {

    override suspend fun decode(): DecodeResult? = withContext(Dispatchers.Default) {
        val src = source.source()
        // 大きすぎるファイルはメモリに載せない。
        if (src.request(MAX_BYTES + 1)) return@withContext null
        val bytes = src.readByteArray()
        // 求められた大きさ (表示枠) に合わせて間引く。上限は Canvas で描ける大きさに抑える。
        val want = maxOf(
            options.size.width.pxOrElse { MAX_DIM },
            options.size.height.pxOrElse { MAX_DIM },
        ).coerceIn(1, MAX_DIM)
        val img = TiffImage.decode(bytes, want, JpegFromBitmapFactory) ?: return@withContext null
        val bmp = Bitmap.createBitmap(img.pixels, img.width, img.height, Bitmap.Config.ARGB_8888)
        DecodeResult(image = bmp.asImage(), isSampled = img.sampled)
    }

    class Factory : Decoder.Factory {
        override fun create(result: SourceFetchResult, options: Options, imageLoader: ImageLoader): Decoder? {
            val isTiff = result.mimeType == "image/tiff" || runCatching {
                val peek = result.source.source().peek()
                peek.request(4) && TiffImage.isTiff(peek.readByteArray(4))
            }.getOrDefault(false)
            return if (isTiff) TiffCoilDecoder(result.source, options) else null
        }
    }

    private companion object {
        const val MAX_BYTES = 200L * 1024 * 1024
        const val MAX_DIM = 4096

        /** TIFF の中の JPEG (ストリップ / タイル) を端末のデコーダで画素にする。 */
        val JpegFromBitmapFactory = TiffImage.JpegDecoder { jpeg ->
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return@JpegDecoder null
            try {
                val px = IntArray(bmp.width * bmp.height)
                bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                Triple(bmp.width, bmp.height, px)
            } finally {
                bmp.recycle()
            }
        }
    }
}
