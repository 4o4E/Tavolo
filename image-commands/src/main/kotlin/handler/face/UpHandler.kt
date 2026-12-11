package top.e404.tavolo.handler.face

import top.e404.tavolo.assets.Assets
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import top.e404.tavolo.annotation.ImageHandler
import top.e404.tavolo.frame.Frame
import top.e404.tavolo.frame.FramesHandler
import top.e404.tavolo.frame.HandleResult.Companion.result
import top.e404.tavolo.frame.common
import top.e404.tavolo.frame.replenish
import top.e404.tavolo.handler.DrawData
import top.e404.tavolo.util.pmapIndexed
import top.e404.tavolo.util.withCanvas

/**
 * 顶
 */
@ImageHandler("up")
object UpHandler : FramesHandler {
    private const val w = 480
    private const val h = 400
    private const val count = 9
    private val range = 0..count
    private val bgList = range.map { Assets.image("handlers/up/assets/up/$it.png") }
    private val ddList = DrawData.loadFromAssets("handlers/up/assets/up/up.yml")

    override val name = "up"
    override val regex = Regex("(?i)up")
    override val isAnimated = true

    override suspend fun handleFrames(
        frames: MutableList<Frame>,
        args: MutableMap<String, String>,
    ) = frames.common(args).replenish(count + 1).result {
        pmapIndexed { index ->
            duration = 80
            handleImage {
                val src = Rect.makeWH(it.width.toFloat(), it.height.toFloat())
                Surface.makeRasterN32Premul(w, h).withCanvas {
                    ddList.getOrNull(index % 10)?.draw(this, image, src)
                    drawImage(bgList[index % 10], 0F, 0F)
                }
            }
        }
    }
}
