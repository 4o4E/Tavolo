package top.e404.tavolo.handler.list

import top.e404.tavolo.annotation.ImageHandler
import top.e404.tavolo.frame.*
import top.e404.tavolo.frame.HandleResult.Companion.result
import top.e404.tavolo.util.pmapIndexed
import top.e404.tavolo.util.resize

@ImageHandler("dpx")
object DpxHandler : FramesHandler {
    override val name = "动态像素画"
    override val regex = Regex("(?i)dpx|dPixel")
    override val isAnimated = true
    override val previewFrameIndex = 7

    override suspend fun handleFrames(
        frames: MutableList<Frame>,
        args: MutableMap<String, String>,
    ): HandleResult {
        val count = args["text"]?.toIntOrNull() ?: 10
        if (args.containsKey("r")) return frames.onEach {
            it.limitAsGif()
        }.result {
            val replenish = common(args).replenish(count * 2 - 1, Frame::limitAsGif)
            val size = replenish.size
            replenish.pmapIndexed { index ->
                val by = if (index < size / 2) 1 + index else size - index
                handleImage {
                    it.resize(
                        it.width / by,
                        it.height / by,
                        true
                    ).resize(
                        it.width,
                        it.height,
                        true
                    )
                }
            }
        }
        return frames.onEach {
            it.limitAsGif()
        }.result {
            common(args).replenish(count).pmapIndexed { index ->
                handleImage {
                    it.resize(
                        it.width / (1 + index),
                        it.height / (1 + index),
                        true
                    ).resize(
                        it.width,
                        it.height,
                        true
                    )
                }
            }
        }
    }
}