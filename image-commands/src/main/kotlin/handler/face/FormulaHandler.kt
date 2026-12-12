package top.e404.tavolo.handler.face

import top.e404.tavolo.assets.Assets
import org.jetbrains.skia.Rect
import top.e404.tavolo.annotation.ImageHandler
import top.e404.tavolo.frame.*
import top.e404.tavolo.frame.HandleResult.Companion.result
import top.e404.tavolo.util.*

/**
 * 铁咩
 */
@ImageHandler("formula")
object FormulaHandler : FramesHandler {
    private const val count = 67
    private val bgList by lazy {
        (0..count).map { Assets.image("handlers/formula/assets/formula/$it.png") }
    }

    override val name = "formula"
    override val regex = Regex("(?i)formula|公式")
    override val isAnimated = true
    override val previewFrameIndex = 36

    override suspend fun handleFrames(
        frames: MutableList<Frame>,
        args: MutableMap<String, String>,
    ) = frames.result {
        val r = args.containsKey("r")
        val single = size == 1
        val list = common(args).replenish(count + 1) { limitAsGif(300F) }.handleIndexed { index, image ->
            val cover = bgList[if (r) 67 - index % 68 else index % 68]
            image.newSurface().withCanvas {
                drawImage(image, 0F, 0F)
                // 图片宽高比大于16:9
                if (image.width.toFloat() / image.height > 16F / 9) {
                    val h = image.width * cover.height / cover.width
                    val w = image.width
                    drawImageRectSmooth(
                        image = cover,
                        dst = Rect.makeXYWH(
                            l = (image.width - w) / 2F,
                            t = (image.height - h) / 2F,
                            w = w.toFloat(),
                            h = h.toFloat()
                        ),
                    )
                    return@withCanvas
                }
                val w = image.height * cover.width / cover.height
                val h = image.height
                // 图片宽高比小于16:9
                drawImageRectSmooth(
                    image = cover,
                    dst = Rect.makeXYWH(
                        l = (image.width - w) / 2F,
                        t = (image.height - h) / 2F,
                        w = w.toFloat(),
                        h = h.toFloat()
                    ),
                )
            }
        }
        if (single) list.forEach { it.duration = 60 }
        list
    }
}
