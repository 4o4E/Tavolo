package top.e404.tavolo

import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.RRect
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.Test
import top.e404.tavolo.assets.Assets
import top.e404.tavolo.frame.decodeToFrames
import top.e404.tavolo.registry.CommandRegistry
import top.e404.tavolo.remix.RemixConfig
import top.e404.tavolo.remix.RemixEngine
import top.e404.tavolo.util.FontManager
import top.e404.tavolo.util.bytes
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * 为全部 Tavolo 指令与 remix 离线预生成静态预览图，并同步写入 handler.yml / generator.yml 的 animated 与 preview 元数据。
 */
class GenerateCommandPreviewsManualTest {
    private val handlerPreviewArgs: Map<String, Map<String, String>> = mapOf(
        "bw" to mapOf("text" to "今天也要开心", "s" to "今日も楽しく"),
        "national_face" to mapOf("text" to "0"),
        "not_responding" to mapOf("text" to "Tavolo.exe"),
        "write" to mapOf("text" to "示例文字"),
        "ygo" to mapOf("name" to "白猫战士", "desc" to "这张卡在召唤成功时萌翻全场。"),
        "blur" to mapOf("text" to "8"),
        "clip" to mapOf("x" to "15%", "y" to "15%", "w" to "70%", "h" to "70%"),
        "percent0" to mapOf("command_name" to "50%"),
        "resize" to mapOf("w" to "320", "h" to "200"),
        "rotate" to mapOf("text" to "30"),
    )

    private val generatorPreviewArgs: Map<String, Map<String, String>> = mapOf(
        "blue_archive" to mapOf("l" to "Sensei", "r" to "Archive", "b" to "Tavolo"),
        "card" to mapOf("b" to "大字标题", "s" to "小字说明"),
        "code" to mapOf("text" to "2026"),
        "dot_matrix_char_image" to mapOf("text" to "HELLO"),
        "good_news" to mapOf("text" to "放假啦"),
        "graduation_record" to mapOf("text" to "本科\n上海\n猫猫大学\n在读\n2026年"),
        "pornhub" to mapOf("s1" to "Neko", "s2" to "Bot"),
        "shake_text" to mapOf("text" to "抖起来"),
        "whisper" to mapOf("text" to "悄悄告诉你"),
    )

    @Test
    fun generateAllPreviews() {
        runBlocking {
            registerPreviewFonts()
            val assetsRoot = Assets.config.rootDir
            val sample1Bytes = Assets.bytes("preview/sample1.png")
            val sample2Bytes = Assets.bytes("preview/sample2.png")
            val registry = CommandRegistry.load()

            var handlerCount = 0
            for (registered in registry.handlers) {
                val id = registered.descriptor.id
                val handler = registered.handler
                val args = handlerPreviewArgs[id].orEmpty().toMutableMap()
                val preview = handler.handlePreviewBytes(sample1Bytes, args)
                require(preview.success) { "handler $id 预览生成失败: ${preview.failMsg}" }
                val png = resizeForPreview(preview.getOrThrow()).bytes(EncodedImageFormat.PNG)
                val targetDir = assetsRoot.resolve("handlers").resolve(id)
                Files.write(targetDir.resolve("preview.png"), png)
                updateYamlMetadata(targetDir.resolve("handler.yml"), preview.animated, "preview.png")
                handlerCount++
            }

            var generatorCount = 0
            for (registered in registry.generators) {
                val id = registered.descriptor.id
                val generator = registered.generator
                val args = generatorPreviewArgs[id].orEmpty().toMutableMap()
                val preview = generator.generatePreview(args)
                require(preview.success) { "generator $id 预览生成失败: ${preview.failMsg}" }
                val png = resizeForPreview(preview.getOrThrow()).bytes(EncodedImageFormat.PNG)
                val targetDir = assetsRoot.resolve("generators").resolve(id)
                Files.write(targetDir.resolve("preview.png"), png)
                updateYamlMetadata(targetDir.resolve("generator.yml"), preview.animated, "preview.png")
                generatorCount++
            }

            // 生成 remix 5 帧横向拼接预览序列图
            val remixResult = RemixEngine.generate(
                sample1Bytes,
                sample2Bytes,
                RemixConfig(
                    fixedWidth = 96,
                    fixedHeight = 96,
                    outputScale = 2,
                    transitionFramesOverride = 12,
                    startHoldMs = 0,
                    endHoldMs = 0,
                ),
            )
            val remixFrames = remixResult.gifBytes.decodeToFrames()
            val stripIndices = listOf(
                0,
                remixFrames.size / 4,
                remixFrames.size / 2,
                remixFrames.size * 3 / 4,
                remixFrames.lastIndex,
            )
            val remixStrip = buildRemixFilmstrip(stripIndices.map { remixFrames[it].image })
            Files.write(assetsRoot.resolve("preview").resolve("remix.png"), remixStrip.bytes(EncodedImageFormat.PNG))

            println("Generated previews: handlers=$handlerCount, generators=$generatorCount, remix=1")
        }
    }

    private fun registerPreviewFonts() {
        TavoloFonts.fontDir = "font"
        BdfType.dir = "bdf"
        TavoloFonts.registerAll()
        FontManager.defaultFamily = TavoloFonts.MI
    }

    private fun resizeForPreview(image: Image, maxSide: Int = 360): Image {
        val maxDim = maxOf(image.width, image.height)
        if (maxDim <= maxSide) return image
        val scale = maxSide.toFloat() / maxDim.toFloat()
        val w = (image.width * scale).toInt().coerceAtLeast(1)
        val h = (image.height * scale).toInt().coerceAtLeast(1)
        val surface = Surface.makeRasterN32Premul(w, h)
        surface.canvas.drawImageRect(image, Rect.makeWH(w.toFloat(), h.toFloat()))
        return surface.makeImageSnapshot()
    }

    private fun buildRemixFilmstrip(frames: List<Image>): Image {
        val gap = 10
        val pad = 12
        val cellH = 160
        val widths = frames.map { (it.width.toFloat() * cellH / it.height.toFloat()).toInt().coerceAtLeast(1) }
        val totalW = pad * 2 + widths.sum() + gap * (frames.size - 1)
        val totalH = pad * 2 + cellH
        val surface = Surface.makeRasterN32Premul(totalW, totalH)
        surface.canvas.apply {
            clear(0xFFE9EFF3.toInt())
            var x = pad.toFloat()
            frames.forEachIndexed { idx, img ->
                val w = widths[idx].toFloat()
                val rect = Rect.makeXYWH(x, pad.toFloat(), w, cellH.toFloat())
                save()
                clipRRect(RRect.makeXYWH(rect.left, rect.top, rect.width, rect.height, 10F), antiAlias = true)
                drawImageRect(img, rect)
                restore()
                x += w + gap
            }
        }
        return surface.makeImageSnapshot()
    }

    private fun updateYamlMetadata(yamlFile: Path, animated: Boolean, previewFile: String) {
        val lines = Files.readAllLines(yamlFile)
            .filterNot { line ->
                val trimmed = line.trim()
                trimmed.startsWith("animated:") || trimmed.startsWith("preview:")
            }
            .toMutableList()
        lines.add("animated: $animated")
        lines.add("preview: $previewFile")
        Files.writeString(yamlFile, lines.joinToString("\n") + "\n")
    }
}
