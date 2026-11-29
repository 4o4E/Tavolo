package top.e404.tavolo.remix

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import java.nio.file.Files
import java.nio.file.Path

internal data class PreparedImagePair(
    val srcWidthA: Int,
    val srcHeightA: Int,
    val srcWidthB: Int,
    val srcHeightB: Int,
    val canvas: ResolvedCanvas,
    val argbA: IntArray,
    val argbB: IntArray,
)

/**
 * 使用 Skia 解码并预处理两张输入图片，推导统一逻辑画布后执行裁切/留白缩放与不透明底色合成。
 */
internal object ImagePreprocessor {
    private val highQualitySampling: SamplingMode = FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR)

    fun loadAndPreparePair(pathA: Path, pathB: Path, config: RemixConfig): PreparedImagePair {
        return decodeAndPreparePair(Files.readAllBytes(pathA), Files.readAllBytes(pathB), config)
    }

    fun decodeAndPreparePair(bytesA: ByteArray, bytesB: ByteArray, config: RemixConfig): PreparedImagePair {
        val imgA = Image.makeFromEncoded(bytesA)
        try {
            val imgB = Image.makeFromEncoded(bytesB)
            try {
                val canvas = config.resolveCanvas(imgA.width, imgA.height, imgB.width, imgB.height)
                val argbA = resizeToCanvas(imgA, canvas.logicalWidth, canvas.logicalHeight, config.fitMode, config.matteColor)
                val argbB = resizeToCanvas(imgB, canvas.logicalWidth, canvas.logicalHeight, config.fitMode, config.matteColor)
                return PreparedImagePair(
                    srcWidthA = imgA.width,
                    srcHeightA = imgA.height,
                    srcWidthB = imgB.width,
                    srcHeightB = imgB.height,
                    canvas = canvas,
                    argbA = argbA,
                    argbB = argbB,
                )
            } finally {
                imgB.close()
            }
        } finally {
            imgA.close()
        }
    }

    private fun resizeToCanvas(
        image: Image,
        targetW: Int,
        targetH: Int,
        fitMode: FitMode,
        matteColor: Int,
    ): IntArray {
        val srcW = image.width.toFloat()
        val srcH = image.height.toFloat()
        val srcRatio = srcW / srcH
        val dstRatio = targetW.toFloat() / targetH.toFloat()

        val srcRect: Rect
        val dstRect: Rect
        when (fitMode) {
            FitMode.COVER -> {
                srcRect = if (srcRatio > dstRatio) {
                    val cropW = srcH * dstRatio
                    val left = (srcW - cropW) * 0.5f
                    Rect.makeXYWH(left, 0f, cropW, srcH)
                } else {
                    val cropH = srcW / dstRatio
                    val top = (srcH - cropH) * 0.5f
                    Rect.makeXYWH(0f, top, srcW, cropH)
                }
                dstRect = Rect.makeWH(targetW.toFloat(), targetH.toFloat())
            }

            FitMode.CONTAIN -> {
                srcRect = Rect.makeWH(srcW, srcH)
                dstRect = if (srcRatio > dstRatio) {
                    val drawH = targetW.toFloat() / srcRatio
                    val top = (targetH.toFloat() - drawH) * 0.5f
                    Rect.makeXYWH(0f, top, targetW.toFloat(), drawH)
                } else {
                    val drawW = targetH.toFloat() * srcRatio
                    val left = (targetW.toFloat() - drawW) * 0.5f
                    Rect.makeXYWH(left, 0f, drawW, targetH.toFloat())
                }
            }
        }

        val sampling = if (srcW < targetW || srcH < targetH) {
            SamplingMode.MITCHELL
        } else {
            highQualitySampling
        }

        val surface = Surface.makeRaster(
            ImageInfo(targetW, targetH, ColorType.N32, ColorAlphaType.PREMUL)
        )
        try {
            val canvas = surface.canvas
            canvas.clear(matteColor or (0xFF shl 24))
            Paint().use { paint ->
                canvas.drawImageRect(image, srcRect, dstRect, sampling, paint, true)
            }
            val snapshot = surface.makeImageSnapshot()
            try {
                val bitmap = Bitmap()
                try {
                    bitmap.allocPixels(ImageInfo(targetW, targetH, ColorType.N32, ColorAlphaType.UNPREMUL))
                    check(snapshot.readPixels(bitmap, 0, 0)) { "读取预处理缩放后的位图像素失败" }
                    val argb = IntArray(targetW * targetH)
                    for (y in 0 until targetH) {
                        val rowOffset = y * targetW
                        for (x in 0 until targetW) {
                            argb[rowOffset + x] = bitmap.getColor(x, y) or (0xFF shl 24)
                        }
                    }
                    return argb
                } finally {
                    bitmap.close()
                }
            } finally {
                snapshot.close()
            }
        } finally {
            surface.close()
        }
    }
}
