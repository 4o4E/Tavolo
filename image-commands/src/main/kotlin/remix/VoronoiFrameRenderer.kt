package top.e404.tavolo.remix

import kotlin.math.roundToInt

/**
 * 中间帧插值与精确二维欧氏 Voronoi 填充渲染器。
 *
 * 1. 轨迹插值采用缓入缓出曲线 s = 3t^2 - 2t^3；
 * 2. 多粒子落入同一格时保留距格心最近的粒子，避免遍历顺序导致的闪烁；
 * 3. 空洞通过 Felzenszwalb-Huttenlocher 线性时间 O(W*H) 精确二维欧氏距离变换传播最近粒子色号，
 *    确保每一帧饱满无空洞且严格不引入调色板外新颜色。
 */
internal object VoronoiFrameRenderer {
    private const val INF = 1e18f

    fun smoothstep(t: Float): Float {
        val clamped = t.coerceIn(0f, 1f)
        return clamped * clamped * (3f - 2f * clamped)
    }

    fun renderIntermediateFrame(
        matching: PixelMatching,
        width: Int,
        height: Int,
        t: Float,
    ): IntArray {
        val total = width * height
        val s = smoothstep(t)
        val oneMinusS = 1f - s

        val seedDist = FloatArray(total) { INF }
        val seedColor = IntArray(total) { -1 }

        val colors = matching.colorIndex
        val srcX = matching.srcX
        val srcY = matching.srcY
        val dstX = matching.dstX
        val dstY = matching.dstY

        val maxX = width - 1
        val maxY = height - 1

        for (i in 0 until total) {
            val px = srcX[i].toFloat() * oneMinusS + dstX[i].toFloat() * s
            val py = srcY[i].toFloat() * oneMinusS + dstY[i].toFloat() * s
            val gx = px.roundToInt().coerceIn(0, maxX)
            val gy = py.roundToInt().coerceIn(0, maxY)
            val dx = px - gx.toFloat()
            val dy = py - gy.toFloat()
            val subDistSq = dx * dx + dy * dy
            val cell = gy * width + gx
            if (subDistSq < seedDist[cell]) {
                seedDist[cell] = subDistSq
                seedColor[cell] = colors[i]
            }
        }

        return exact2dVoronoiFill(seedDist, seedColor, width, height)
    }

    fun upscaleNearest(indices: IntArray, width: Int, height: Int, scale: Int): IntArray {
        if (scale == 1) return indices
        val outW = width * scale
        val out = IntArray(outW * height * scale)
        for (y in 0 until height) {
            val srcRow = y * width
            val baseOutY = y * scale
            for (x in 0 until width) {
                val colorIdx = indices[srcRow + x]
                val baseOutX = x * scale
                for (sy in 0 until scale) {
                    val dstRow = (baseOutY + sy) * outW + baseOutX
                    for (sx in 0 until scale) {
                        out[dstRow + sx] = colorIdx
                    }
                }
            }
        }
        return out
    }

    private fun exact2dVoronoiFill(
        seedDist: FloatArray,
        seedColor: IntArray,
        width: Int,
        height: Int,
    ): IntArray {
        val total = width * height
        val colDist = FloatArray(total)
        val colColor = IntArray(total)

        val maxDim = maxOf(width, height)
        val v = IntArray(maxDim)
        val z = FloatArray(maxDim + 1)
        val inF = FloatArray(maxDim)
        val inC = IntArray(maxDim)
        val outD = FloatArray(maxDim)
        val outC = IntArray(maxDim)

        for (x in 0 until width) {
            for (y in 0 until height) {
                val idx = y * width + x
                inF[y] = seedDist[idx]
                inC[y] = seedColor[idx]
            }
            transform1d(inF, inC, height, v, z, outD, outC)
            for (y in 0 until height) {
                val idx = y * width + x
                colDist[idx] = outD[y]
                colColor[idx] = outC[y]
            }
        }

        val result = IntArray(total)
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                inF[x] = colDist[rowOffset + x]
                inC[x] = colColor[rowOffset + x]
            }
            transform1d(inF, inC, width, v, z, outD, outC)
            for (x in 0 until width) {
                val c = outC[x]
                check(c >= 0) { "Voronoi 填充出现未着色空洞: ($x, $y)" }
                result[rowOffset + x] = c
            }
        }
        return result
    }

    private fun transform1d(
        f: FloatArray,
        seedVal: IntArray,
        n: Int,
        v: IntArray,
        z: FloatArray,
        outDist: FloatArray,
        outVal: IntArray,
    ) {
        var k = -1
        for (q in 0 until n) {
            val fq = f[q]
            if (fq >= INF) continue
            if (k < 0) {
                k = 0
                v[0] = q
                z[0] = Float.NEGATIVE_INFINITY
                z[1] = Float.POSITIVE_INFINITY
                continue
            }
            val qTerm = fq + (q * q).toFloat()
            while (true) {
                val vk = v[k]
                val vkTerm = f[vk] + (vk * vk).toFloat()
                val s = (qTerm - vkTerm) / (2f * (q - vk).toFloat())
                if (s <= z[k]) {
                    k--
                    if (k < 0) {
                        k = 0
                        v[0] = q
                        z[0] = Float.NEGATIVE_INFINITY
                        z[1] = Float.POSITIVE_INFINITY
                        break
                    }
                } else {
                    k++
                    v[k] = q
                    z[k] = s
                    z[k + 1] = Float.POSITIVE_INFINITY
                    break
                }
            }
        }

        if (k < 0) {
            for (q in 0 until n) {
                outDist[q] = INF
                outVal[q] = -1
            }
            return
        }

        var envIdx = 0
        for (q in 0 until n) {
            val qf = q.toFloat()
            while (z[envIdx + 1] < qf) {
                envIdx++
            }
            val p = v[envIdx]
            val dq = (q - p).toFloat()
            outDist[q] = f[p] + dq * dq
            outVal[q] = seedVal[p]
        }
    }
}
