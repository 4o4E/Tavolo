package top.e404.tavolo.handler.face

import top.e404.tavolo.assets.Assets
import com.charleskorn.kaml.Yaml
import kotlinx.serialization.decodeFromString
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import top.e404.tavolo.annotation.ImageHandler
import top.e404.tavolo.frame.*
import top.e404.tavolo.frame.HandleResult.Companion.result
import top.e404.tavolo.handler.DrawData
import top.e404.tavolo.util.*

/**
 * reo
 */
@ImageHandler("reo")
object ReoHandler : FramesHandler {
    private const val w = 480
    private const val h = 270
    private const val count = 36
    private val range = 0..count
    private val bgList by lazy { range.map { Assets.image("handlers/reo/assets/reo/$it.png") } }
    private val ddList by lazy { Yaml.default.decodeFromString<List<List<DrawData>>>(Assets.text("handlers/reo/assets/reo/reo.yml")) }

    override val name = "Reo"
    override val regex = Regex("(?i)reo")
    override val isAnimated = true

    override suspend fun handleFrames(
        frames: MutableList<Frame>,
        args: MutableMap<String, String>,
    ) = frames.handle { it.round(27) }.common(args).replenish(count + 1).result {
        pmapIndexed { index ->
            duration = 80
            handleImage {
                val src = Rect.makeWH(it.width.toFloat(), it.height.toFloat())
                Surface.makeRasterN32Premul(w, h).withCanvas {
                    drawImage(bgList[index], 0F, 0F)
                    ddList[index].forEach { it.draw(this, image, src) }
                }
            }
        }
    }
}
