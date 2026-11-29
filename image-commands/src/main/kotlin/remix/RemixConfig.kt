package top.e404.tavolo.remix

import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 像素重组过渡帧挡位预设，兼顾生成耗时、文件体积与流动顺滑度。
 */
enum class MotionPreset(
    val id: String,
    val displayName: String,
    val transitionFrames: Int,
    val frameDelayMs: Int,
) {
    FAST("fast", "精简", 20, 40),
    NORMAL("normal", "标准", 36, 40),
    SMOOTH("smooth", "流畅", 50, 30),
    ULTRA("ultra", "丝滑", 72, 30);

    companion object {
        fun parse(raw: String): MotionPreset {
            return entries.firstOrNull {
                it.id.equals(raw, ignoreCase = true) || it.displayName == raw
            } ?: throw IllegalArgumentException(
                "不支持的过渡帧挡位: $raw（可选: ${entries.joinToString("/") { "${it.id}/${it.displayName}" }}）"
            )
        }
    }
}

/**
 * 画布宽高比适配策略。
 */
enum class AspectMode(val id: String) {
    /** 自动取两张图宽高比的几何平均值（钳制在 0.5..2.0），两边裁切最均衡 */
    AUTO("auto"),

    /** 跟随图 A 的宽高比（钳制在 0.5..2.0），图 B 适配 A */
    FOLLOW_A("follow-a"),

    /** 强制输出正方形 */
    SQUARE("square");

    companion object {
        fun parse(raw: String): AspectMode {
            return entries.firstOrNull { it.id.equals(raw, ignoreCase = true) }
                ?: throw IllegalArgumentException("不支持的宽高比模式: $raw（可选: auto/follow-a/square）")
        }
    }
}

/**
 * 单张输入图放入统一画布时的缩放裁剪方式。
 */
enum class FitMode(val id: String) {
    /** 居中裁切铺满画布（无留白、画面最饱满） */
    COVER("cover"),

    /** 等比缩放完整保留原图，空白处以铺底色填充 */
    CONTAIN("contain");

    companion object {
        fun parse(raw: String): FitMode {
            return entries.firstOrNull { it.id.equals(raw, ignoreCase = true) }
                ?: throw IllegalArgumentException("不支持的适配方式: $raw（可选: cover/contain）")
        }
    }
}

/**
 * remix（像素重组）变形动画的运行参数配置。
 *
 * 默认配置：
 * - 逻辑像素预算 `256 * 256 = 65536`（方图直出 256×256、宽屏自动保持横构图、竖图自动保持竖构图）；
 * - 共享全局调色板默认 63 色（与 1 个透明增量槽位正好组成 6-bit 64 色全局表）；
 * - 过渡帧默认 [MotionPreset.NORMAL]（36 帧），支持切换挡位或通过 [transitionFramesOverride] 精确指定帧数。
 */
data class RemixConfig(
    val fixedWidth: Int? = null,
    val fixedHeight: Int? = null,
    val targetPixels: Int = 256 * 256,
    val aspectMode: AspectMode = AspectMode.AUTO,
    val fitMode: FitMode = FitMode.COVER,
    val paletteSize: Int = 63,
    val motionPreset: MotionPreset = MotionPreset.NORMAL,
    val transitionFramesOverride: Int? = null,
    val frameDelayOverrideMs: Int? = null,
    val startHoldMs: Int = 800,
    val endHoldMs: Int = 1000,
    val pingPong: Boolean = false,
    val outputScale: Int = 1,
    val matteColor: Int = 0xFFFFFFFF.toInt(),
    val swapRounds: Int = 18,
    val seed: Long = 42L,
) {
    init {
        fixedWidth?.let { require(it in 16..640) { "指定宽度必须在 16..640 之间: $it" } }
        fixedHeight?.let { require(it in 16..640) { "指定高度必须在 16..640 之间: $it" } }
        require(targetPixels in (64 * 64)..(400 * 400)) { "目标像素预算必须在 4096..160000 之间: $targetPixels" }
        require(paletteSize in 16..127) { "调色板颜色数必须在 16..127 之间: $paletteSize" }
        transitionFramesOverride?.let { require(it in 8..150) { "自定义过渡帧数必须在 8..150 之间: $it" } }
        frameDelayOverrideMs?.let { require(it >= 20) { "单帧时长不能小于 20ms: $it" } }
        require(startHoldMs >= 0 && endHoldMs >= 0) { "首末停留时长不能为负数" }
        require(outputScale in 1..4) { "输出放大倍率必须在 1..4 之间: $outputScale" }
        require(swapRounds in 0..64) { "2-opt 精修轮次必须在 0..64 之间: $swapRounds" }
    }

    val effectiveTransitionFrames: Int
        get() = transitionFramesOverride ?: motionPreset.transitionFrames

    val effectiveFrameDelayMs: Int
        get() = frameDelayOverrideMs ?: motionPreset.frameDelayMs

    /**
     * 根据两张输入图的原始尺寸推导统一逻辑画布与输出放大倍率。
     * 两张输入图均为极小图时自动保清并采用 2 倍近邻导出，避免过度模糊。
     */
    fun resolveCanvas(srcWidthA: Int, srcHeightA: Int, srcWidthB: Int, srcHeightB: Int): ResolvedCanvas {
        if (fixedWidth != null && fixedHeight != null) {
            return ResolvedCanvas(fixedWidth, fixedHeight, outputScale)
        }
        val ratioA = srcWidthA.toDouble() / srcHeightA.toDouble()
        val ratioB = srcWidthB.toDouble() / srcHeightB.toDouble()
        val targetRatio = when (aspectMode) {
            AspectMode.AUTO -> sqrt(ratioA * ratioB).coerceIn(0.5, 2.0)
            AspectMode.FOLLOW_A -> ratioA.coerceIn(0.5, 2.0)
            AspectMode.SQUARE -> 1.0
        }

        val maxSrcPixels = maxOf(srcWidthA.toLong() * srcHeightA.toLong(), srcWidthB.toLong() * srcHeightB.toLong())
        val effectiveBudget: Int
        val resolvedScale: Int
        if (maxSrcPixels < 128L * 128L && outputScale == 1) {
            effectiveBudget = minOf(targetPixels, 128 * 128)
            resolvedScale = 2
        } else {
            effectiveBudget = targetPixels
            resolvedScale = outputScale
        }

        val rawW = sqrt(effectiveBudget.toDouble() * targetRatio)
        val rawH = effectiveBudget.toDouble() / rawW
        val w = (rawW.roundToInt() and 1.inv()).coerceIn(32, 512)
        val h = (rawH.roundToInt() and 1.inv()).coerceIn(32, 512)
        return ResolvedCanvas(w, h, resolvedScale)
    }
}

data class ResolvedCanvas(
    val logicalWidth: Int,
    val logicalHeight: Int,
    val outputScale: Int,
) {
    val pixelCount: Int
        get() = logicalWidth * logicalHeight

    val outputWidth: Int
        get() = logicalWidth * outputScale

    val outputHeight: Int
        get() = logicalHeight * outputScale
}
