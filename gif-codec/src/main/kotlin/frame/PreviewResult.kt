package top.e404.tavolo.frame

import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import top.e404.tavolo.util.SingleIndexSlice
import top.e404.tavolo.util.bytes
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * 单帧预览结果，不触发多帧补齐和 GIF 编码。
 */
data class PreviewResult(
    val image: Image?,
    val animated: Boolean,
    val failMsg: String? = null,
    val throwable: Throwable? = null,
) {
    val success: Boolean get() = image != null

    fun getOrThrow(): Image {
        if (throwable != null) throw throwable
        if (image == null) throw IllegalStateException(failMsg ?: "单帧预览生成失败")
        return image
    }

    fun encodePngBytes(): ByteArray = getOrThrow().bytes(EncodedImageFormat.PNG)
}

/**
 * 标记当前协程处于单帧预览模式，指示 replenish/pmap 仅计算目标代表帧。
 */
internal class SingleFramePreviewContext(
    val targetIndex: Int,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SingleFramePreviewContext>
}

/**
 * 保留虚拟帧数 [virtualSize] 语义的单帧列表，避免克隆多份位图并只计算 [singleIndex] 对应帧。
 */
internal class PreviewFrameList(
    frame: Frame,
    private val virtualSize: Int,
    override val singleIndex: Int,
) : AbstractMutableList<Frame>(), SingleIndexSlice<Frame> {
    override var singleValue: Frame = frame
        private set

    override val size: Int get() = virtualSize

    override fun get(index: Int): Frame {
        if (index !in 0 until virtualSize) {
            throw IndexOutOfBoundsException("Index $index out of bounds for length $virtualSize")
        }
        return singleValue
    }

    override fun add(index: Int, element: Frame) {
        singleValue = element
    }

    override fun removeAt(index: Int): Frame = singleValue

    override fun set(index: Int, element: Frame): Frame {
        val prev = singleValue
        singleValue = element
        return prev
    }
}
