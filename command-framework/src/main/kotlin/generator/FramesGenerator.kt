package top.e404.tavolo.generator

import kotlinx.coroutines.CancellationException
import top.e404.tavolo.frame.Frame
import top.e404.tavolo.frame.PreviewResult

fun interface FramesGenerator {
    val isAnimated: Boolean
        get() = false

    suspend fun generate(args: MutableMap<String, String>): MutableList<Frame>

    /**
     * 生成单帧预览图；动图生成器可重写以直接渲染单帧。
     */
    suspend fun generatePreview(args: MutableMap<String, String>): PreviewResult {
        return try {
            val frames = generate(args)
            val first = frames.firstOrNull()
                ?: return PreviewResult(null, isAnimated, "生成器未产出任何帧")
            PreviewResult(
                image = first.image,
                animated = isAnimated || frames.size > 1,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            PreviewResult(null, isAnimated, t.message, t)
        }
    }
}
