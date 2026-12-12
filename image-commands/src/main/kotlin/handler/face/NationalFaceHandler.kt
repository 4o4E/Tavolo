package top.e404.tavolo.handler.face

import top.e404.tavolo.assets.Assets
import org.jetbrains.skia.Rect
import top.e404.tavolo.util.Colors
import top.e404.tavolo.annotation.ImageHandler
import top.e404.tavolo.frame.*
import top.e404.tavolo.frame.HandleResult.Companion.result
import top.e404.tavolo.util.*

@ImageHandler("national_face")
object NationalFaceHandler : FramesHandler {
    private val range = 0..5
    private val coverList = range.map { Assets.image("handlers/national_face/assets/national/$it.png") }

    override val name = "国庆头像"
    override val regex = Regex("(?i)(国庆|gq)(头像|face|tx)")

    override suspend fun handleFrames(
        frames: MutableList<Frame>,
        args: MutableMap<String, String>,
    ): HandleResult {
        val i = args["text"]?.toIntOrNull() ?: 0
        val cover = coverList[i]
        return frames.result {
            common(args).handle {
                val center = it.subCenter()
                center.newSurface().apply {
                    fill(Colors.WHITE.argb)
                }.withCanvas {
                    val w = center.width.toFloat()
                    val h = center.height.toFloat()
                    drawImage(center, 0F, 0F)
                    drawImageRectSmooth(
                        image = cover,
                        dst = Rect.makeWH(w, h),
                        src = Rect.makeWH(cover.width.toFloat(), cover.height.toFloat()),
                    )
                }
            }
        }
    }
}
