package top.e404.tavolo.remix

import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RemixEngineTest {
    @Test
    fun strictHistogramConservationAndExactGifDecoding() = runBlocking {
        val imgA = createSyntheticGradientPng(120, 80, warm = false)
        val imgB = createSyntheticGradientPng(120, 80, warm = true)

        val config = RemixConfig(
            targetPixels = 96 * 96,
            paletteSize = 31,
            motionPreset = MotionPreset.FAST,
            transitionFramesOverride = 12,
            startHoldMs = 800,
            endHoldMs = 1000,
            pingPong = true,
            outputScale = 1,
            swapRounds = 10,
            seed = 7L,
        )

        val result = RemixEngine.generate(imgA, imgB, config)
        val stats = result.stats
        assertTrue(stats.usedTransparentDelta)
        assertTrue(stats.logicalWidth > stats.logicalHeight)

        val histA = IntArray(result.paletteArgb.size)
        val histB = IntArray(result.paletteArgb.size)
        result.alignedIndicesA.forEach { histA[it]++ }
        result.alignedIndicesB.forEach { histB[it]++ }
        assertContentEquals(histA, histB)
        assertEquals(stats.logicalWidth * stats.logicalHeight, histA.sum())
        assertTrue(
            stats.postBiasMismatchA * 3 < stats.initialHistogramMismatch &&
                stats.postBiasMismatchB * 3 < stats.initialHistogramMismatch
        )
        assertTrue(stats.matchingCostAfterRefine <= stats.matchingCostBeforeRefine)

        val gifData = Data.makeFromBytes(result.gifBytes)
        try {
            val codec = Codec.makeFromData(gifData)
            try {
                assertEquals(stats.outputWidth, codec.width)
                assertEquals(stats.outputHeight, codec.height)
                assertEquals(26, codec.frameCount)

                val paletteSet = result.paletteArgb.toHashSet()
                val bitmap = Bitmap()
                try {
                    bitmap.allocPixels(codec.imageInfo)
                    for (frame in 0 until codec.frameCount) {
                        val prior = if (frame == 0) -1 else frame - 1
                        codec.readPixels(bitmap, frame, prior)
                        when (frame) {
                            0 -> verifyFrameExact(
                                bitmap = bitmap,
                                expectedLogicalIndices = result.alignedIndicesA,
                                paletteArgb = result.paletteArgb,
                                logicalWidth = stats.logicalWidth,
                                logicalHeight = stats.logicalHeight,
                                scale = stats.outputScale,
                            )

                            13 -> verifyFrameExact(
                                bitmap = bitmap,
                                expectedLogicalIndices = result.alignedIndicesB,
                                paletteArgb = result.paletteArgb,
                                logicalWidth = stats.logicalWidth,
                                logicalHeight = stats.logicalHeight,
                                scale = stats.outputScale,
                            )

                            else -> {
                                for (y in 0 until codec.height step 4) {
                                    for (x in 0 until codec.width step 4) {
                                        val pixel = bitmap.getColor(x, y) or (0xFF shl 24)
                                        assertTrue(pixel in paletteSet)
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    bitmap.close()
                }
            } finally {
                codec.close()
            }
        } finally {
            gifData.close()
        }
    }

    @Test
    fun adaptiveCanvasResolvesAllAspectRatios() {
        val cfg = RemixConfig(targetPixels = 256 * 256)

        val square = cfg.resolveCanvas(500, 500, 800, 800)
        assertEquals(256, square.logicalWidth)
        assertEquals(256, square.logicalHeight)
        assertEquals(1, square.outputScale)

        val wide = cfg.resolveCanvas(1920, 1080, 1280, 720)
        assertTrue(wide.logicalWidth > wide.logicalHeight && wide.logicalWidth in 330..350)

        val portrait = cfg.resolveCanvas(1080, 1440, 1200, 1600)
        assertTrue(portrait.logicalHeight > portrait.logicalWidth && portrait.logicalHeight in 285..305)

        val ultraTall = cfg.resolveCanvas(400, 2000, 400, 2000)
        val tallRatio = ultraTall.logicalWidth.toDouble() / ultraTall.logicalHeight.toDouble()
        assertTrue(tallRatio in 0.48..0.52)

        val tiny = cfg.resolveCanvas(64, 64, 64, 64)
        assertEquals(128, tiny.logicalWidth)
        assertEquals(2, tiny.outputScale)
    }

    @Test
    fun motionPresetsAndOverridesResolveExpectedValues() {
        assertEquals(20, MotionPreset.parse("fast").transitionFrames)
        assertEquals(36, MotionPreset.parse("标准").transitionFrames)
        assertEquals(50, MotionPreset.parse("smooth").transitionFrames)
        assertEquals(72, MotionPreset.parse("丝滑").transitionFrames)

        val custom = RemixConfig(motionPreset = MotionPreset.SMOOTH, transitionFramesOverride = 42)
        assertEquals(42, custom.effectiveTransitionFrames)
        assertEquals(30, custom.effectiveFrameDelayMs)
    }

    private fun verifyFrameExact(
        bitmap: Bitmap,
        expectedLogicalIndices: IntArray,
        paletteArgb: IntArray,
        logicalWidth: Int,
        logicalHeight: Int,
        scale: Int,
    ) {
        val outW = logicalWidth * scale
        val outH = logicalHeight * scale
        for (y in 0 until outH) {
            val ly = y / scale
            val row = ly * logicalWidth
            for (x in 0 until outW) {
                val lx = x / scale
                val actual = bitmap.getColor(x, y) or (0xFF shl 24)
                val expected = paletteArgb[expectedLogicalIndices[row + lx]] or (0xFF shl 24)
                assertEquals(expected, actual, "帧解码像素不一致 @ ($x, $y)")
            }
        }
    }

    private fun createSyntheticGradientPng(width: Int, height: Int, warm: Boolean): ByteArray {
        val surface = Surface.makeRaster(ImageInfo(width, height, ColorType.N32, ColorAlphaType.OPAQUE))
        try {
            val canvas = surface.canvas
            val paint = Paint()
            try {
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        val u = x * 255 / (width - 1)
                        val v = y * 255 / (height - 1)
                        val color = if (warm) {
                            (0xFF shl 24) or (240 shl 16) or (u shl 8) or (v / 2)
                        } else {
                            (0xFF shl 24) or ((u / 2) shl 16) or (v shl 8) or 230
                        }
                        paint.color = color
                        canvas.drawRect(Rect.makeXYWH(x.toFloat(), y.toFloat(), 1f, 1f), paint)
                    }
                }
            } finally {
                paint.close()
            }
            val img: Image = surface.makeImageSnapshot()
            try {
                val encoded = img.encodeToData() ?: error("生成测试 PNG 失败")
                try {
                    return encoded.bytes
                } finally {
                    encoded.close()
                }
            } finally {
                img.close()
            }
        } finally {
            surface.close()
        }
    }
}
