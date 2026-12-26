package com.saten.app.anki

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.RectF
import com.saten.app.ocr.Box
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

object SentenceScreenshot {

    private const val SCRIM_ALPHA = 90
    private const val PORTRAIT_ASPECT_HEIGHT_RATIO = 0.75f
    private const val MIN_VERTICAL_PADDING_PX = 48

    fun computeCropRect(width: Int, height: Int, sentenceBoxes: List<Box>): Box {
        if (width <= 0 || height <= 0) {
            return Box(0, 0, width.coerceAtLeast(0), height.coerceAtLeast(0))
        }
        if (width >= height || sentenceBoxes.isEmpty()) {
            return Box(0, 0, width, height)
        }
        val clamped = sentenceBoxes.mapNotNull { box ->
            val l = box.left.coerceIn(0, width)
            val t = box.top.coerceIn(0, height)
            val r = box.right.coerceIn(0, width)
            val b = box.bottom.coerceIn(0, height)
            if (r > l && b > t) Box(l, t, r, b) else null
        }
        if (clamped.isEmpty()) {
            return Box(0, 0, width, height)
        }
        val union = Box(
            clamped.minOf { it.left },
            clamped.minOf { it.top },
            clamped.maxOf { it.right },
            clamped.maxOf { it.bottom }
        )
        val padding = maxOf(
            MIN_VERTICAL_PADDING_PX,
            (union.height * 0.5f).roundToInt(),
            (width * 0.08f).roundToInt()
        )
        val targetHeight = (width * PORTRAIT_ASPECT_HEIGHT_RATIO).roundToInt()
        val cropHeight = maxOf(targetHeight, union.height + padding * 2).coerceAtMost(height)
        val top = (union.centreY - cropHeight / 2).coerceIn(0, (height - cropHeight).coerceAtLeast(0))
        val bottom = (top + cropHeight).coerceAtMost(height)
        return Box(0, top, width, bottom)
    }

    data class CutoutRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val radius: Float
    )

    data class RenderPlan(
        val crop: Box,
        val outWidth: Int,
        val outHeight: Int,
        val scale: Float,
        val applySpotlight: Boolean,
        val cutouts: List<CutoutRect>
    )

    fun computeRenderPlan(
        width: Int,
        height: Int,
        sentenceBoxes: List<Box>,
        spotlight: Boolean,
        maxDimension: Int = 1080,
        cropToSentence: Boolean = true
    ): RenderPlan {
        val crop = if (cropToSentence) {
            computeCropRect(width, height, sentenceBoxes)
        } else {
            Box(0, 0, width.coerceAtLeast(0), height.coerceAtLeast(0))
        }
        val longEdge = maxOf(crop.width, crop.height)
        val scale = if (maxDimension > 0 && longEdge > maxDimension) {
            maxDimension.toFloat() / longEdge.toFloat()
        } else {
            1f
        }
        val outW = (crop.width * scale).roundToInt().coerceAtLeast(1)
        val outH = (crop.height * scale).roundToInt().coerceAtLeast(1)
        val cutouts = if (spotlight && sentenceBoxes.isNotEmpty()) {
            sentenceBoxes.mapNotNull { box ->
                val pad = maxOf(6f, minOf(box.width, box.height) * scale * 0.18f)
                val left = ((box.left - crop.left) * scale - pad).coerceIn(0f, outW.toFloat())
                val top = ((box.top - crop.top) * scale - pad).coerceIn(0f, outH.toFloat())
                val right = ((box.right - crop.left) * scale + pad).coerceIn(0f, outW.toFloat())
                val bottom = ((box.bottom - crop.top) * scale + pad).coerceIn(0f, outH.toFloat())
                if (right > left && bottom > top) {
                    val radius = minOf(12f, (right - left) * 0.25f, (bottom - top) * 0.25f)
                    CutoutRect(left, top, right, bottom, radius)
                } else {
                    null
                }
            }
        } else {
            emptyList()
        }
        return RenderPlan(
            crop = crop,
            outWidth = outW,
            outHeight = outH,
            scale = scale,
            applySpotlight = cutouts.isNotEmpty(),
            cutouts = cutouts
        )
    }

    fun render(
        screenshot: Bitmap,
        sentenceBoxes: List<Box>,
        spotlight: Boolean,
        maxDimension: Int = 1080,
        cropToSentence: Boolean = true
    ): Bitmap {
        val plan = computeRenderPlan(
            width = screenshot.width,
            height = screenshot.height,
            sentenceBoxes = sentenceBoxes,
            spotlight = spotlight,
            maxDimension = maxDimension,
            cropToSentence = cropToSentence
        )
        val crop = plan.crop
        val cropped = if (crop.left == 0 && crop.top == 0 &&
            crop.width == screenshot.width && crop.height == screenshot.height
        ) {
            screenshot
        } else {
            Bitmap.createBitmap(screenshot, crop.left, crop.top, crop.width, crop.height)
        }

        val scaled = if (plan.outWidth != cropped.width || plan.outHeight != cropped.height) {
            Bitmap.createScaledBitmap(cropped, plan.outWidth, plan.outHeight, true).also {
                if (cropped !== screenshot) cropped.recycle()
            }
        } else {
            cropped
        }

        val output = if (plan.applySpotlight) {
            if (scaled.isMutable && scaled.config == Bitmap.Config.ARGB_8888) {
                scaled
            } else {
                scaled.copy(Bitmap.Config.ARGB_8888, true).also {
                    if (scaled !== screenshot) scaled.recycle()
                }
            }
        } else if (scaled === screenshot) {
            scaled.copy(scaled.config ?: Bitmap.Config.ARGB_8888, false)
        } else {
            scaled
        }

        if (plan.applySpotlight) {
            val cutoutPath = Path()
            for (cutout in plan.cutouts) {
                cutoutPath.addRoundRect(
                    RectF(cutout.left, cutout.top, cutout.right, cutout.bottom),
                    cutout.radius,
                    cutout.radius,
                    Path.Direction.CW
                )
            }
            if (!cutoutPath.isEmpty) {
                val canvas = Canvas(output)
                canvas.save()
                canvas.clipOutPath(cutoutPath)
                canvas.drawColor(Color.argb(SCRIM_ALPHA, 0, 0, 0))
                canvas.restore()
            }
        }

        return output
    }

    fun compressJpeg(bitmap: Bitmap, quality: Int = 82): ByteArray {
        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), stream)
        return stream.toByteArray()
    }
}
