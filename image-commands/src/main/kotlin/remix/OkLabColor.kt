package top.e404.tavolo.remix

import kotlin.math.cbrt
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * sRGB 与 OKLab 感知色彩空间之间的无装箱批量转换，
 * 供联合调色板聚类与误差扩散抖动计算更贴合人眼的感知色差。
 */
internal object OkLabColor {
    private val srgbToLinearLut = FloatArray(256) { channel ->
        val normalized = channel / 255.0
        val linear = if (normalized <= 0.04045) {
            normalized / 12.92
        } else {
            ((normalized + 0.055) / 1.055).pow(2.4)
        }
        linear.toFloat()
    }

    fun convertArgbBatch(argb: IntArray): OkLabBuffer {
        val count = argb.size
        val lArr = FloatArray(count)
        val aArr = FloatArray(count)
        val bArr = FloatArray(count)
        for (i in 0 until count) {
            val color = argb[i]
            val r = srgbToLinearLut[(color ushr 16) and 0xFF]
            val g = srgbToLinearLut[(color ushr 8) and 0xFF]
            val b = srgbToLinearLut[color and 0xFF]

            val l = cbrt(0.4122214708f * r + 0.5363325363f * g + 0.0514459929f * b)
            val m = cbrt(0.2119034982f * r + 0.6806995451f * g + 0.1073969566f * b)
            val s = cbrt(0.0883024619f * r + 0.2817188376f * g + 0.6299787005f * b)

            lArr[i] = 0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s
            aArr[i] = 1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s
            bArr[i] = 0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s
        }
        return OkLabBuffer(lArr, aArr, bArr)
    }

    fun toArgb(okL: Float, okA: Float, okB: Float): Int {
        val lPrime = okL + 0.3963377774f * okA + 0.2158037573f * okB
        val mPrime = okL - 0.1055613458f * okA - 0.0638541728f * okB
        val sPrime = okL - 0.0894841775f * okA - 1.2914855480f * okB

        val l = lPrime * lPrime * lPrime
        val m = mPrime * mPrime * mPrime
        val s = sPrime * sPrime * sPrime

        val linR = +4.0767416621f * l - 3.3077115913f * m + 0.2309699292f * s
        val linG = -1.2684380046f * l + 2.6097574011f * m - 0.3413193965f * s
        val linB = -0.0041960863f * l - 0.7034186147f * m + 1.7076147010f * s

        val r = linearToSrgbByte(linR)
        val g = linearToSrgbByte(linG)
        val b = linearToSrgbByte(linB)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun linearToSrgbByte(linear: Float): Int {
        val clamped = linear.coerceIn(0f, 1f).toDouble()
        val encoded = if (clamped <= 0.0031308) {
            12.92 * clamped
        } else {
            1.055 * clamped.pow(1.0 / 2.4) - 0.055
        }
        return (encoded * 255.0).roundToInt().coerceIn(0, 255)
    }
}

internal class OkLabBuffer(
    val l: FloatArray,
    val a: FloatArray,
    val b: FloatArray,
) {
    val size: Int
        get() = l.size
}
