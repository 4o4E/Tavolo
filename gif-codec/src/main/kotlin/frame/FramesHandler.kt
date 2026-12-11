package top.e404.tavolo.frame

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * 图片处理器
 */
interface FramesHandler {
    /**
     * 处理器名字
     */
    val name: String

    /**
     * 处理器名字匹配正则
     */
    val regex: Regex

    /**
     * 默认处理静态图输入时是否产出多帧动图（GIF）。
     */
    val isAnimated: Boolean
        get() = false

    /**
     * 单帧预览时采用的代表帧下标；默认第 0 帧，渐进式动图可覆盖为更有辨识度的单帧下标。
     */
    val previewFrameIndex: Int
        get() = 0

    /**
     * 处理Frames
     *
     * @param frames Frames
     * @param args 参数
     * @return 处理结果
     */
    suspend fun handleFrames(
        frames: MutableList<Frame>,
        args: MutableMap<String, String>,
    ): HandleResult

    /**
     * 仅渲染单帧代表预览图，跳过多帧补齐与 GIF 编码开销。
     */
    suspend fun handlePreview(
        frame: Frame,
        args: MutableMap<String, String> = mutableMapOf(),
    ): PreviewResult {
        return try {
            val result = withContext(SingleFramePreviewContext(previewFrameIndex)) {
                handleFrames(mutableListOf(frame), args)
            }
            val frames = result.result
            if (frames.isNullOrEmpty()) {
                PreviewResult(
                    image = null,
                    animated = isAnimated,
                    failMsg = result.failMsg ?: "单帧预览未生成任何帧",
                    throwable = result.throwable,
                )
            } else {
                val chosen = if (frames.size == 1) frames[0] else frames[previewFrameIndex.coerceIn(0, frames.lastIndex)]
                PreviewResult(
                    image = chosen.image,
                    animated = isAnimated || frames.size > 1,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            PreviewResult(
                image = null,
                animated = isAnimated,
                failMsg = t.message,
                throwable = t,
            )
        }
    }

    @Suppress("UNUSED")
    suspend fun handlePreviewBytes(
        bytes: ByteArray,
        args: MutableMap<String, String> = mutableMapOf(),
    ): PreviewResult {
        return try {
            val first = bytes.decodeToFrames().firstOrNull()
                ?: return PreviewResult(null, isAnimated, "输入图片为空")
            handlePreview(first, args)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            PreviewResult(null, isAnimated, t.message, t)
        }
    }

    @Suppress("UNUSED")
    suspend fun handleBytes(
        bytes: ByteArray,
        args: MutableMap<String, String>
    ) = try {
        handleFrames(
            bytes.decodeToFrames(),
            args
        )
    } catch (t: Throwable) {
        HandleResult(null, t.message, t)
    }
}