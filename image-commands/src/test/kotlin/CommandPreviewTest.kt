package top.e404.tavolo

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import top.e404.tavolo.assets.Assets
import top.e404.tavolo.generator.list.ShakeTextGenerator
import top.e404.tavolo.handler.face.FormulaHandler
import top.e404.tavolo.handler.face.RuaHandler
import top.e404.tavolo.handler.list.DRaiseHandler
import top.e404.tavolo.handler.list.DpxHandler
import top.e404.tavolo.handler.list.RgbHandler
import top.e404.tavolo.handler.list.TurnHandler
import top.e404.tavolo.registry.CommandRegistry
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CommandPreviewTest {
    @Test
    fun `动图处理器单帧预览只渲染目标代表帧且渐进特效有明显变化`() {
        runBlocking {
            val sampleBytes = Assets.bytes("preview/sample1.png")

            for (handler in listOf(RuaHandler, FormulaHandler, DpxHandler, DRaiseHandler, TurnHandler, RgbHandler)) {
                val result = handler.handlePreviewBytes(sampleBytes)
                assertTrue(result.success, "${handler.name} 单帧预览应成功: ${result.failMsg}")
                assertTrue(result.animated, "${handler.name} 应标记为动图")
                val png = result.encodePngBytes()
                assertTrue(png.isNotEmpty(), "${handler.name} 预览 PNG 不能为空")
                assertFalse(png.contentEquals(sampleBytes), "${handler.name} 预览图不应与原图完全相同")
            }

            assertTrue(ShakeTextGenerator.isAnimated)
            val prevFontDir = TavoloFonts.fontDir
            try {
                val fontDir = java.io.File("font")
                if (fontDir.isDirectory) {
                    TavoloFonts.fontDir = fontDir.path
                }
                if (TavoloFonts.file(TavoloFonts.YAHEI).isFile) {
                    val shakePreview = ShakeTextGenerator.generatePreview(mutableMapOf("text" to "测试"))
                    assertTrue(shakePreview.success)
                    assertTrue(shakePreview.animated)
                    assertTrue(shakePreview.encodePngBytes().isNotEmpty())
                }
            } finally {
                TavoloFonts.fontDir = prevFontDir
            }
        }
    }

    @Test
    fun `所有注册指令都声明并包含有效预览图`() {
        val registry = CommandRegistry.load()
        assertTrue(registry.handlers.isNotEmpty())
        assertTrue(registry.generators.isNotEmpty())
        assertTrue(Assets.exists("preview/sample1.png"))
        assertTrue(Assets.exists("preview/sample2.png"))
        assertTrue(Assets.exists("preview/remix.png"))

        for (descriptor in registry.descriptors) {
            val previewPath = assertNotNull(descriptor.previewPath, "${descriptor.id} 应声明 preview 路径")
            assertTrue(Assets.exists(previewPath), "${descriptor.id} 的预览图不存在: $previewPath")
            val image = Assets.image(previewPath)
            assertTrue(image.width > 0 && image.height > 0, "${descriptor.id} 预览图尺寸无效")
        }
    }
}
