package top.e404.tavolo.remix

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import top.e404.tavolo.gif.IndexedGifEncoder
import top.e404.tavolo.gif.IndexedGifFrame
import java.nio.file.Path

/**
 * 单次像素重组生成的耗时与质量指标。
 */
data class RemixStats(
    val srcWidthA: Int,
    val srcHeightA: Int,
    val srcWidthB: Int,
    val srcHeightB: Int,
    val logicalWidth: Int,
    val logicalHeight: Int,
    val outputWidth: Int,
    val outputHeight: Int,
    val outputScale: Int,
    val paletteColors: Int,
    val transitionFrames: Int,
    val frameDelayMs: Int,
    val totalGifFrames: Int,
    val gifBytesSize: Int,
    val usedTransparentDelta: Boolean,
    val initialHistogramMismatch: Int,
    val postBiasMismatchA: Int,
    val postBiasMismatchB: Int,
    val matchingCostBeforeRefine: Long,
    val matchingCostAfterRefine: Long,
    val preprocessMs: Long,
    val quantizeMs: Long,
    val ditherAlignMs: Long,
    val matchMs: Long,
    val renderMs: Long,
    val encodeMs: Long,
    val totalMs: Long,
) {
    val costReductionPercent: Double
        get() = if (matchingCostBeforeRefine <= 0L) {
            0.0
        } else {
            (matchingCostBeforeRefine - matchingCostAfterRefine) * 100.0 / matchingCostBeforeRefine
        }
}

/**
 * remix（像素重组）生成结果。
 */
class RemixResult(
    val gifBytes: ByteArray,
    val paletteArgb: IntArray,
    val alignedIndicesA: IntArray,
    val alignedIndicesB: IntArray,
    val stats: RemixStats,
)

/**
 * remix（像素重组）图片变形 GIF 生成引擎。
 *
 * 将输入图 A 的所有像素在保持颜色与数量严格守恒的前提下，通过共享 OKLab 调色板、
 * 偏置误差扩散对齐、按同色桶二维空间最短路径匹配与精确 Voronoi 填洞平滑重组为目标图 B，
 * 并通过 [IndexedGifEncoder] 零二次抖动导出 GIF89a 动画。
 */
object RemixEngine {
    suspend fun generate(
        imageAPath: Path,
        imageBPath: Path,
        config: RemixConfig = RemixConfig(),
    ): RemixResult {
        val totalStart = System.nanoTime()
        val t0 = System.nanoTime()
        val prepared = withContext(Dispatchers.IO) {
            ImagePreprocessor.loadAndPreparePair(imageAPath, imageBPath, config)
        }
        return generateFromPrepared(prepared, config, totalStart, t0)
    }

    suspend fun generate(
        imageABytes: ByteArray,
        imageBBytes: ByteArray,
        config: RemixConfig = RemixConfig(),
    ): RemixResult {
        val totalStart = System.nanoTime()
        val t0 = System.nanoTime()
        val prepared = withContext(Dispatchers.Default) {
            ImagePreprocessor.decodeAndPreparePair(imageABytes, imageBBytes, config)
        }
        return generateFromPrepared(prepared, config, totalStart, t0)
    }

    private suspend fun generateFromPrepared(
        prepared: PreparedImagePair,
        config: RemixConfig,
        totalStart: Long,
        preprocessStart: Long,
    ): RemixResult {
        val canvas = prepared.canvas
        val (labA, labB) = coroutineScope {
            val jobA = async(Dispatchers.Default) { OkLabColor.convertArgbBatch(prepared.argbA) }
            val jobB = async(Dispatchers.Default) { OkLabColor.convertArgbBatch(prepared.argbB) }
            jobA.await() to jobB.await()
        }
        val preprocessMs = elapsedMs(preprocessStart)

        val t1 = System.nanoTime()
        val palette = JointPaletteQuantizer.extract(labA, labB, config.paletteSize, config.seed)
        val quantizeMs = elapsedMs(t1)

        val t2 = System.nanoTime()
        val dithered = HistogramAlignedDitherer.ditherAndAlign(
            labA = labA,
            labB = labB,
            width = canvas.logicalWidth,
            height = canvas.logicalHeight,
            palette = palette,
        )
        val ditherAlignMs = elapsedMs(t2)

        val t3 = System.nanoTime()
        val matching = SpatialBucketMatcher.matchAllBuckets(
            indicesA = dithered.indicesA,
            indicesB = dithered.indicesB,
            width = canvas.logicalWidth,
            height = canvas.logicalHeight,
            paletteSize = palette.size,
            swapRounds = config.swapRounds,
            seed = config.seed,
        )
        val matchMs = elapsedMs(t3)

        val t4 = System.nanoTime()
        val logicalFrames = renderAllLogicalFrames(dithered.indicesA, dithered.indicesB, matching, canvas, config)
        val scaledFrames = scaleFramesForGif(logicalFrames, canvas, config)
        val renderMs = elapsedMs(t4)

        val t5 = System.nanoTime()
        val encoded = IndexedGifEncoder.encode(
            width = canvas.outputWidth,
            height = canvas.outputHeight,
            paletteArgb = palette.argb,
            forwardFrames = scaledFrames,
            pingPong = config.pingPong,
            loopCount = 0,
        )
        val encodeMs = elapsedMs(t5)
        val totalMs = elapsedMs(totalStart)

        return RemixResult(
            gifBytes = encoded.bytes,
            paletteArgb = palette.argb,
            alignedIndicesA = dithered.indicesA,
            alignedIndicesB = dithered.indicesB,
            stats = RemixStats(
                srcWidthA = prepared.srcWidthA,
                srcHeightA = prepared.srcHeightA,
                srcWidthB = prepared.srcWidthB,
                srcHeightB = prepared.srcHeightB,
                logicalWidth = canvas.logicalWidth,
                logicalHeight = canvas.logicalHeight,
                outputWidth = canvas.outputWidth,
                outputHeight = canvas.outputHeight,
                outputScale = canvas.outputScale,
                paletteColors = palette.size,
                transitionFrames = config.effectiveTransitionFrames,
                frameDelayMs = config.effectiveFrameDelayMs,
                totalGifFrames = encoded.totalFrames,
                gifBytesSize = encoded.bytes.size,
                usedTransparentDelta = encoded.usedTransparentDelta,
                initialHistogramMismatch = dithered.initialMismatchPixels,
                postBiasMismatchA = dithered.postBiasMismatchA,
                postBiasMismatchB = dithered.postBiasMismatchB,
                matchingCostBeforeRefine = matching.costBeforeRefine,
                matchingCostAfterRefine = matching.costAfterRefine,
                preprocessMs = preprocessMs,
                quantizeMs = quantizeMs,
                ditherAlignMs = ditherAlignMs,
                matchMs = matchMs,
                renderMs = renderMs,
                encodeMs = encodeMs,
                totalMs = totalMs,
            ),
        )
    }

    private suspend fun renderAllLogicalFrames(
        indicesA: IntArray,
        indicesB: IntArray,
        matching: PixelMatching,
        canvas: ResolvedCanvas,
        config: RemixConfig,
    ): List<IntArray> {
        val intermediateCount = config.effectiveTransitionFrames
        val intermediates = coroutineScope {
            (1..intermediateCount).map { step ->
                val t = step.toFloat() / (intermediateCount + 1).toFloat()
                async(Dispatchers.Default) {
                    VoronoiFrameRenderer.renderIntermediateFrame(
                        matching = matching,
                        width = canvas.logicalWidth,
                        height = canvas.logicalHeight,
                        t = t,
                    )
                }
            }.awaitAll()
        }
        val all = ArrayList<IntArray>(intermediateCount + 2)
        all.add(indicesA)
        all.addAll(intermediates)
        all.add(indicesB)
        return all
    }

    private suspend fun scaleFramesForGif(
        logicalFrames: List<IntArray>,
        canvas: ResolvedCanvas,
        config: RemixConfig,
    ): List<IndexedGifFrame> {
        val delayMs = config.effectiveFrameDelayMs
        return coroutineScope {
            logicalFrames.mapIndexed { idx, frame ->
                val duration = when (idx) {
                    0 -> maxOf(config.startHoldMs, delayMs)
                    logicalFrames.lastIndex -> maxOf(config.endHoldMs, delayMs)
                    else -> delayMs
                }
                async(Dispatchers.Default) {
                    val scaled = VoronoiFrameRenderer.upscaleNearest(
                        indices = frame,
                        width = canvas.logicalWidth,
                        height = canvas.logicalHeight,
                        scale = canvas.outputScale,
                    )
                    IndexedGifFrame(scaled, duration)
                }
            }.awaitAll()
        }
    }

    private fun elapsedMs(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000L
}
