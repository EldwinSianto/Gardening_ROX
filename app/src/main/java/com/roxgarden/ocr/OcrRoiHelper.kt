package com.roxgarden.ocr

import android.graphics.PointF
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Spesifikasi Region of Interest (ROI) dalam fraksi layar (`0.0..1.0`) beserta faktor
 * pembesaran ([scaleFactor]) sebelum diproses DBNet + Recognizer.
 *
 * Manfaat utama pada ROX (1280x720):
 * - Full-frame di-downscale DBNet ke sisi maks 960px (0.75x), sehingga teks oranye kecil
 *   seperti `"Floor 100"` (~14px) menyusut ke ~10.5px dan sering lolos dari detektor.
 * - Dengan ROI-crop + upscale 2.0x, area banner menjadi ~28px tajam sekaligus memangkas
 *   total piksel deteksi & jumlah kotak recognizer ~5-8x.
 */
data class OcrRoiSpec(
    val leftFrac: Float,
    val topFrac: Float,
    val rightFrac: Float,
    val bottomFrac: Float,
    val scaleFactor: Float = 2.0f,
    val tag: String = "roi"
)

/** Persegi panjang crop dalam koordinat piksel yang sudah di-clamp ke batas bitmap sumber. */
data class PixelCropRect(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int
)

/** Dimensi bitmap ROI hasil upscale beserta faktor skala aktual per sumbu. */
data class ScaledRoiInfo(
    val cropRect: PixelCropRect,
    val scaledWidth: Int,
    val scaledHeight: Int,
    val scaleX: Float,
    val scaleY: Float
)

/**
 * Helper murni JVM untuk perhitungan crop ROI, batas upscale (<= LIMIT_SIDE_LEN DBNet),
 * pemetaan balik koordinat ke ruang piksel layar penuh, dan penggabungan [OcrResult].
 */
object OcrRoiHelper {
    const val DEFAULT_MAX_UPSCALED_SIDE = 960
    private const val MIN_CROP_SIDE_PX = 4

    /** Hitung [PixelCropRect] ter-clamp untuk [roi] pada gambar berukuran [srcWidth] x [srcHeight]. */
    fun computePixelCropRect(
        srcWidth: Int,
        srcHeight: Int,
        roi: OcrRoiSpec
    ): PixelCropRect? {
        if (srcWidth < MIN_CROP_SIDE_PX || srcHeight < MIN_CROP_SIDE_PX) return null

        val lFrac = roi.leftFrac.coerceIn(0f, 1f)
        val tFrac = roi.topFrac.coerceIn(0f, 1f)
        val rFrac = roi.rightFrac.coerceIn(0f, 1f)
        val bFrac = roi.bottomFrac.coerceIn(0f, 1f)
        if (rFrac <= lFrac || bFrac <= tFrac) return null

        val left = floor(lFrac * srcWidth).toInt().coerceIn(0, srcWidth - 1)
        val top = floor(tFrac * srcHeight).toInt().coerceIn(0, srcHeight - 1)
        val right = ceil(rFrac * srcWidth).toInt().coerceIn(left, srcWidth)
        val bottom = ceil(bFrac * srcHeight).toInt().coerceIn(top, srcHeight)

        val width = right - left
        val height = bottom - top
        if (width < MIN_CROP_SIDE_PX || height < MIN_CROP_SIDE_PX) return null

        return PixelCropRect(left = left, top = top, width = width, height = height)
    }

    /**
     * Hitung ukuran target upscale ROI dengan pembatasan sisi terpanjang ke [maxUpscaledSide]
     * (default 960px agar DBNet tidak membuang kerja upscale lalu men-downscale ulang).
     */
    fun computeScaledRoiInfo(
        srcWidth: Int,
        srcHeight: Int,
        roi: OcrRoiSpec,
        maxUpscaledSide: Int = DEFAULT_MAX_UPSCALED_SIDE
    ): ScaledRoiInfo? {
        val crop = computePixelCropRect(srcWidth, srcHeight, roi) ?: return null
        val requestedScale = roi.scaleFactor.coerceIn(1.0f, 4.0f)
        val maxCropSide = max(crop.width, crop.height).toFloat()
        val maxScaleBySide = if (maxUpscaledSide > 0) {
            max(1.0f, maxUpscaledSide.toFloat() / maxCropSide)
        } else {
            requestedScale
        }
        val effectiveScale = min(requestedScale, maxScaleBySide)

        val scaledWidth = (crop.width * effectiveScale).roundToInt().coerceAtLeast(crop.width)
        val scaledHeight = (crop.height * effectiveScale).roundToInt().coerceAtLeast(crop.height)

        return ScaledRoiInfo(
            cropRect = crop,
            scaledWidth = scaledWidth,
            scaledHeight = scaledHeight,
            scaleX = scaledWidth.toFloat() / crop.width.toFloat(),
            scaleY = scaledHeight.toFloat() / crop.height.toFloat()
        )
    }

    /** Petakan satu titik `(xInScaled, yInScaled)` pada bitmap ROI ter-upscale balik ke koordinat layar penuh. */
    fun mapPointToFullScreen(
        xInScaled: Float,
        yInScaled: Float,
        info: ScaledRoiInfo,
        srcWidth: Int,
        srcHeight: Int
    ): Pair<Float, Float> {
        val fullX = (xInScaled / info.scaleX + info.cropRect.left).coerceIn(0f, srcWidth.toFloat())
        val fullY = (yInScaled / info.scaleY + info.cropRect.top).coerceIn(0f, srcHeight.toFloat())
        return fullX to fullY
    }

    /** Petakan seluruh [TextBox] dan [CharacterBox] pada [result] balik ke ruang piksel layar penuh. */
    fun remapOcrResultToFullScreen(
        result: OcrResult,
        info: ScaledRoiInfo,
        srcWidth: Int,
        srcHeight: Int
    ): OcrResult {
        if (result.boxes.isEmpty()) return result

        val remappedBoxes = result.boxes.map { box ->
            TextBox(
                points = box.points.map { pt ->
                    val (fx, fy) = mapPointToFullScreen(pt.x, pt.y, info, srcWidth, srcHeight)
                    PointF(fx, fy)
                }
            )
        }
        val remappedChars = result.characters.map { charList ->
            charList.map { cb ->
                CharacterBox(
                    text = cb.text,
                    confidence = cb.confidence,
                    points = cb.points.map { pt ->
                        val (fx, fy) = mapPointToFullScreen(pt.x, pt.y, info, srcWidth, srcHeight)
                        PointF(fx, fy)
                    }
                )
            }
        }
        return OcrResult(
            boxes = remappedBoxes,
            texts = result.texts,
            scores = result.scores,
            characters = remappedChars
        )
    }

    /** Gabungkan beberapa [OcrResult] dari banyak ROI menjadi satu hasil terpadu. */
    fun mergeOcrResults(results: List<OcrResult>): OcrResult {
        if (results.isEmpty()) return OcrResult(emptyList(), emptyList(), emptyList(), emptyList())
        if (results.size == 1) return results[0]

        val boxes = ArrayList<TextBox>()
        val texts = ArrayList<String>()
        val scores = ArrayList<Float>()
        val characters = ArrayList<List<CharacterBox>>()
        for (res in results) {
            boxes.addAll(res.boxes)
            texts.addAll(res.texts)
            scores.addAll(res.scores)
            characters.addAll(res.characters)
        }
        return OcrResult(
            boxes = boxes,
            texts = texts,
            scores = scores,
            characters = characters
        )
    }
}
