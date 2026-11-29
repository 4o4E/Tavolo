package top.e404.tavolo.gif

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jetbrains.skia.AnimationDisposalMode
import org.jetbrains.skia.IRect
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 已完成调色板索引化的单帧数据。
 *
 * @property indices 行主序调色板索引数组，长度必须等于 `width * height`
 * @property durationMs 帧停留时长（毫秒）
 */
class IndexedGifFrame(
    val indices: IntArray,
    val durationMs: Int,
)

/**
 * 索引帧直出 GIF 编码产物。
 */
class IndexedGifOutput(
    val bytes: ByteArray,
    val totalFrames: Int,
    val usedTransparentDelta: Boolean,
)

/**
 * 面向已量化索引帧的无损增量 GIF89a 编码器。
 *
 * 与 [GIFBuilder] 对每帧位图重新执行抖动不同，本编码器直接复用调用方提供的全局调色板
 * 与索引帧数据，不引入任何新颜色：
 * 1. 当调色板颜色数小于下一个 2 的幂（例如 31、63、127）时，零额外位宽占用最后一个空闲槽位
 *    作为透明增量索引，将与上一帧一致的像素写成透明索引以提升 LZW 压缩率；
 * 2. 第 1 帧及后续帧仅编码最小变更包围盒（dirty rect），并配合 `KEEP` 处置方式像素级无损还原；
 * 3. 首帧始终全画幅不透明写出，保证循环播放回到第 0 帧时完整覆盖画布。
 */
object IndexedGifEncoder {
    suspend fun encode(
        width: Int,
        height: Int,
        paletteArgb: IntArray,
        forwardFrames: List<IndexedGifFrame>,
        pingPong: Boolean = false,
        loopCount: Int = 0,
    ): IndexedGifOutput {
        require(width in 1..0xFFFF && height in 1..0xFFFF) { "GIF 宽高必须在 1..65535 之间: ${width}x${height}" }
        require(paletteArgb.isNotEmpty() && paletteArgb.size <= 256) { "GIF 全局调色板颜色数必须在 1..256 之间: ${paletteArgb.size}" }
        require(forwardFrames.isNotEmpty()) { "GIF 至少需要包含一帧" }
        val expectedPixels = width * height
        for (frame in forwardFrames) {
            require(frame.indices.size == expectedPixels) {
                "索引帧像素长度不匹配，期望 $expectedPixels，实际 ${frame.indices.size}"
            }
        }

        val nextPow2 = nextPowerOfTwo(paletteArgb.size)
        val useTransparentDelta = paletteArgb.size < nextPow2 && paletteArgb.size < 256
        val globalTable = ColorTable.create(
            colors = paletteArgb,
            sort = false,
            hasTransparency = useTransparentDelta,
            background = 0,
        )
        val transparentIndex = if (useTransparentDelta) globalTable.transparency else null

        val timeline = ArrayList<IndexedGifFrame>(
            if (pingPong && forwardFrames.size > 2) forwardFrames.size * 2 - 2 else forwardFrames.size
        )
        timeline.addAll(forwardFrames)
        if (pingPong && forwardFrames.size > 2) {
            for (i in forwardFrames.size - 2 downTo 1) {
                timeline.add(forwardFrames[i])
            }
        }

        val encodedFrames = coroutineScope {
            timeline.mapIndexed { idx, frame ->
                val prev = if (idx == 0) null else timeline[idx - 1]
                async(Dispatchers.Default) {
                    encodeSingleFrame(
                        width = width,
                        height = height,
                        current = frame.indices,
                        previous = prev?.indices,
                        durationMs = frame.durationMs,
                        globalTable = globalTable,
                        transparentIndex = transparentIndex,
                    )
                }
            }.awaitAll()
        }

        var totalSize = GIFBuilder.GIF_HEADER.size +
            7 + globalTable.s() +
            encodedFrames.sumOf { 8 + it.descriptor.position() } +
            GIFBuilder.GIF_TRAILER.size
        if (loopCount >= 0) {
            totalSize += 19
        }

        val out = ByteBuffer.allocate(totalSize)
        out.order(ByteOrder.LITTLE_ENDIAN)

        out.put(GIFBuilder.GIF_HEADER)
        LogicalScreenDescriptor.write(out, width, height, globalTable, 0)
        if (loopCount >= 0) {
            ApplicationExtension.loop(out, loopCount)
        }

        for (encoded in encodedFrames) {
            GraphicControlExtension.write(
                buffer = out,
                disposalMethod = AnimationDisposalMode.KEEP,
                userInput = false,
                transparencyIndex = encoded.frameTransparencyIndex,
                millisecond = encoded.durationMs,
            )
            out.put(encoded.descriptor.array(), 0, encoded.descriptor.position())
        }

        out.put(GIFBuilder.GIF_TRAILER)
        return IndexedGifOutput(
            bytes = out.array().copyOf(out.position()),
            totalFrames = timeline.size,
            usedTransparentDelta = useTransparentDelta,
        )
    }

    private class EncodedFrameBlock(
        val descriptor: ByteBuffer,
        val durationMs: Int,
        val frameTransparencyIndex: Int?,
    )

    private fun encodeSingleFrame(
        width: Int,
        height: Int,
        current: IntArray,
        previous: IntArray?,
        durationMs: Int,
        globalTable: ColorTable,
        transparentIndex: Int?,
    ): EncodedFrameBlock {
        if (previous == null) {
            val rect = IRect.makeXYWH(0, 0, width, height)
            val desc = ImageDescriptor.toBuffer(rect, globalTable, false, current)
            return EncodedFrameBlock(desc, durationMs, null)
        }

        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                val idx = rowOffset + x
                if (current[idx] != previous[idx]) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }

        if (maxX < minX) {
            val rect = IRect.makeXYWH(0, 0, 1, 1)
            val single = intArrayOf(transparentIndex ?: current[0])
            val desc = ImageDescriptor.toBuffer(rect, globalTable, false, single)
            return EncodedFrameBlock(desc, durationMs, transparentIndex)
        }

        val cropW = maxX - minX + 1
        val cropH = maxY - minY + 1
        val rect = IRect.makeXYWH(minX, minY, cropW, cropH)
        val cropped = IntArray(cropW * cropH)
        if (transparentIndex != null) {
            for (dy in 0 until cropH) {
                val srcRow = (minY + dy) * width + minX
                val dstRow = dy * cropW
                for (dx in 0 until cropW) {
                    val c = current[srcRow + dx]
                    cropped[dstRow + dx] = if (c == previous[srcRow + dx]) transparentIndex else c
                }
            }
        } else {
            for (dy in 0 until cropH) {
                val srcRow = (minY + dy) * width + minX
                current.copyInto(
                    destination = cropped,
                    destinationOffset = dy * cropW,
                    startIndex = srcRow,
                    endIndex = srcRow + cropW,
                )
            }
        }

        val desc = ImageDescriptor.toBuffer(rect, globalTable, false, cropped)
        return EncodedFrameBlock(desc, durationMs, transparentIndex)
    }

    private fun nextPowerOfTwo(value: Int): Int {
        var pow = 2
        while (pow < value) {
            pow = pow shl 1
        }
        return pow
    }
}
