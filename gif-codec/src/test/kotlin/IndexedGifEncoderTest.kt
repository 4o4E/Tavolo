package top.e404.tavolo.gif

import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Color
import org.jetbrains.skia.Data
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IndexedGifEncoderTest {
    @Test
    fun losslessDeltaAndPingPongDecodeExactPixels() = runBlocking {
        // 3 色 < 4，自动利用第 4 槽作为零额外位宽的透明增量索引
        val palette = intArrayOf(Color.RED, Color.GREEN, Color.BLUE)
        val f0 = IntArray(16) { 0 }
        val f1 = IntArray(16) { if (it in 5..10) 1 else 0 }
        val f2 = IntArray(16) { if (it in 5..10) 2 else if (it == 15) 1 else 0 }

        val output = IndexedGifEncoder.encode(
            width = 4,
            height = 4,
            paletteArgb = palette,
            forwardFrames = listOf(
                IndexedGifFrame(f0, 100),
                IndexedGifFrame(f1, 40),
                IndexedGifFrame(f2, 120),
            ),
            pingPong = true,
            loopCount = 0,
        )

        assertTrue(output.usedTransparentDelta)
        assertEquals(4, output.totalFrames)

        val expectedTimeline = listOf(f0, f1, f2, f1)
        val data = Data.makeFromBytes(output.bytes)
        try {
            val codec = Codec.makeFromData(data)
            try {
                assertEquals(4, codec.frameCount)
                val bitmap = Bitmap()
                try {
                    bitmap.allocPixels(codec.imageInfo)
                    for (frame in expectedTimeline.indices) {
                        val prior = if (frame == 0) -1 else frame - 1
                        codec.readPixels(bitmap, frame, prior)
                        val expected = expectedTimeline[frame]
                        for (y in 0 until 4) {
                            for (x in 0 until 4) {
                                val actual = bitmap.getColor(x, y) or (0xFF shl 24)
                                assertEquals(palette[expected[y * 4 + x]], actual, "帧 $frame @ ($x,$y)")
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
            data.close()
        }
    }

    @Test
    fun powerOfTwoPaletteDisablesTransparentDeltaToAvoidBitWidthExpansion() = runBlocking {
        val palette = intArrayOf(Color.BLACK, Color.WHITE, Color.RED, Color.BLUE)
        val output = IndexedGifEncoder.encode(
            width = 2,
            height = 2,
            paletteArgb = palette,
            forwardFrames = listOf(
                IndexedGifFrame(intArrayOf(0, 1, 2, 3), 50),
                IndexedGifFrame(intArrayOf(3, 2, 1, 0), 50),
            ),
            pingPong = false,
        )

        assertFalse(output.usedTransparentDelta)
        assertEquals(2, output.totalFrames)
    }
}
