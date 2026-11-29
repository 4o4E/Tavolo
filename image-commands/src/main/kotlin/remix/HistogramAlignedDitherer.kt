package top.e404.tavolo.remix

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.floor

internal data class AlignedDitherResult(
    val indicesA: IntArray,
    val indicesB: IntArray,
    val targetHistogram: IntArray,
    val initialMismatchPixels: Int,
    val postBiasMismatchA: Int,
    val postBiasMismatchB: Int,
)

/**
 * 抖动与严格直方图守恒模块：
 * 1. 先在 OKLab 空间对图 A、B 分别做蛇形扫描 Floyd-Steinberg 误差扩散抖动，得到各自自然直方图；
 * 2. 取两者均值作为目标配额 Target(i)，并修正舍入漂移确保总和严格等于 W * H；
 * 3. 通过逐色号自适应弹性步长（Rprop 对偶上升）迭代重抖动，将大部分配额缺口以细腻网点自然分散到整幅画面；
 * 4. 对剩余差额像素按“换色代价增量 + 8x8 Bayer 空间打散”升序精准收口，
 *    确保 Count_A'(i) == Count_B'(i) == Target(i) 对所有色号严格成立。
 */
internal object HistogramAlignedDitherer {
    private const val BIAS_ITERATIONS = 64
    private const val ERROR_LIMIT_L = 0.65f
    private const val ERROR_LIMIT_CHROMA = 0.45f
    private const val ERROR_DAMPING = 0.92f

    private val bayer8x8 = floatArrayOf(
        0f, 32f, 8f, 40f, 2f, 34f, 10f, 42f,
        48f, 16f, 56f, 24f, 50f, 18f, 58f, 26f,
        12f, 44f, 4f, 36f, 14f, 46f, 6f, 38f,
        60f, 28f, 52f, 20f, 62f, 30f, 54f, 22f,
        3f, 35f, 11f, 43f, 1f, 33f, 9f, 41f,
        51f, 19f, 59f, 27f, 49f, 17f, 57f, 25f,
        15f, 47f, 7f, 39f, 13f, 45f, 5f, 37f,
        63f, 31f, 55f, 23f, 61f, 29f, 53f, 21f,
    ).map { (it + 0.5f) / 64f - 0.5f }.toFloatArray()

    suspend fun ditherAndAlign(
        labA: OkLabBuffer,
        labB: OkLabBuffer,
        width: Int,
        height: Int,
        palette: SharedPalette,
    ): AlignedDitherResult {
        val k = palette.size
        val zeroBias = FloatArray(k)

        val (initA, initB) = coroutineScope {
            val jobA = async(Dispatchers.Default) { serpentineFloydSteinberg(labA, width, height, palette, zeroBias) }
            val jobB = async(Dispatchers.Default) { serpentineFloydSteinberg(labB, width, height, palette, zeroBias) }
            jobA.await() to jobB.await()
        }
        val initHistA = histogram(initA, k)
        val initHistB = histogram(initB, k)
        val target = computeTargetHistogram(initHistA, initHistB, width * height)

        var initialMismatch = 0
        for (c in 0 until k) {
            initialMismatch += abs(initHistA[c] - initHistB[c])
        }
        initialMismatch /= 2

        val (resA, resB) = coroutineScope {
            val jobA = async(Dispatchers.Default) {
                biasIterateDither(labA, width, height, palette, target, initA)
            }
            val jobB = async(Dispatchers.Default) {
                biasIterateDither(labB, width, height, palette, target, initB)
            }
            jobA.await() to jobB.await()
        }
        val (biasedA, mismatchA) = resA
        val (biasedB, mismatchB) = resB

        val (alignedA, alignedB) = coroutineScope {
            val jobA = async(Dispatchers.Default) { exactMinDeltaAlign(biasedA, labA, width, palette, target) }
            val jobB = async(Dispatchers.Default) { exactMinDeltaAlign(biasedB, labB, width, palette, target) }
            jobA.await() to jobB.await()
        }

        val finalHistA = histogram(alignedA, k)
        val finalHistB = histogram(alignedB, k)
        check(finalHistA.contentEquals(target) && finalHistB.contentEquals(target)) {
            "直方图守恒校验失败：重绘后的图 A' 与图 B' 色号计数不一致"
        }

        return AlignedDitherResult(
            indicesA = alignedA,
            indicesB = alignedB,
            targetHistogram = target,
            initialMismatchPixels = initialMismatch,
            postBiasMismatchA = mismatchA,
            postBiasMismatchB = mismatchB,
        )
    }

    private fun serpentineFloydSteinberg(
        source: OkLabBuffer,
        width: Int,
        height: Int,
        palette: SharedPalette,
        bias: FloatArray,
    ): IntArray {
        val k = palette.size
        val palL = palette.okLab.l
        val palA = palette.okLab.a
        val palB = palette.okLab.b

        val indices = IntArray(width * height)
        var curErrL = FloatArray(width)
        var curErrA = FloatArray(width)
        var curErrB = FloatArray(width)
        var nxtErrL = FloatArray(width)
        var nxtErrA = FloatArray(width)
        var nxtErrB = FloatArray(width)

        for (y in 0 until height) {
            val rowOffset = y * width
            val leftToRight = (y and 1) == 0
            val startX = if (leftToRight) 0 else width - 1
            val endX = if (leftToRight) width else -1
            val step = if (leftToRight) 1 else -1

            var x = startX
            while (x != endX) {
                val idx = rowOffset + x
                val targetL = source.l[idx] + curErrL[x].coerceIn(-ERROR_LIMIT_L, ERROR_LIMIT_L)
                val targetA = source.a[idx] + curErrA[x].coerceIn(-ERROR_LIMIT_CHROMA, ERROR_LIMIT_CHROMA)
                val targetB = source.b[idx] + curErrB[x].coerceIn(-ERROR_LIMIT_CHROMA, ERROR_LIMIT_CHROMA)

                var bestC = 0
                var bestScore = Float.MAX_VALUE
                for (c in 0 until k) {
                    val dL = targetL - palL[c]
                    val dA = targetA - palA[c]
                    val dB = targetB - palB[c]
                    val score = dL * dL + dA * dA + dB * dB + bias[c]
                    if (score < bestScore) {
                        bestScore = score
                        bestC = c
                    }
                }
                indices[idx] = bestC

                val errL = (targetL - palL[bestC]) * ERROR_DAMPING
                val errA = (targetA - palA[bestC]) * ERROR_DAMPING
                val errB = (targetB - palB[bestC]) * ERROR_DAMPING

                val nx1 = x + step
                if (nx1 in 0 until width) {
                    curErrL[nx1] += errL * (7f / 16f)
                    curErrA[nx1] += errA * (7f / 16f)
                    curErrB[nx1] += errB * (7f / 16f)
                }
                if (y + 1 < height) {
                    val backX = x - step
                    if (backX in 0 until width) {
                        nxtErrL[backX] += errL * (3f / 16f)
                        nxtErrA[backX] += errA * (3f / 16f)
                        nxtErrB[backX] += errB * (3f / 16f)
                    }
                    nxtErrL[x] += errL * (5f / 16f)
                    nxtErrA[x] += errA * (5f / 16f)
                    nxtErrB[x] += errB * (5f / 16f)
                    if (nx1 in 0 until width) {
                        nxtErrL[nx1] += errL * (1f / 16f)
                        nxtErrA[nx1] += errA * (1f / 16f)
                        nxtErrB[nx1] += errB * (1f / 16f)
                    }
                }
                x += step
            }

            val tmpL = curErrL
            val tmpA = curErrA
            val tmpB = curErrB
            curErrL = nxtErrL
            curErrA = nxtErrA
            curErrB = nxtErrB
            nxtErrL = tmpL
            nxtErrA = tmpA
            nxtErrB = tmpB
            nxtErrL.fill(0f)
            nxtErrA.fill(0f)
            nxtErrB.fill(0f)
        }

        return indices
    }

    private fun biasIterateDither(
        source: OkLabBuffer,
        width: Int,
        height: Int,
        palette: SharedPalette,
        target: IntArray,
        initialIndices: IntArray,
    ): Pair<IntArray, Int> {
        val k = palette.size
        val bias = FloatArray(k)
        val lr = FloatArray(k) { 0.004f }
        val prevDiff = IntArray(k)
        val totalPixels = width * height
        val stopThreshold = maxOf(8, totalPixels / 200)

        var bestIndices = initialIndices
        var bestMismatch = excessPixels(histogram(initialIndices, k), target)
        if (bestMismatch <= stopThreshold) {
            return bestIndices to bestMismatch
        }

        var currentHist = histogram(initialIndices, k)
        for (iter in 0 until BIAS_ITERATIONS) {
            for (c in 0 until k) {
                if (target[c] == 0) {
                    bias[c] = 100f
                    continue
                }
                val diff = currentHist[c] - target[c]
                if (diff == 0) {
                    lr[c] = maxOf(lr[c] * 0.7f, 0.0001f)
                } else {
                    val prev = prevDiff[c]
                    if (prev != 0) {
                        val sameSign = (diff > 0 && prev > 0) || (diff < 0 && prev < 0)
                        lr[c] = if (sameSign) {
                            minOf(lr[c] * 1.25f, 0.10f)
                        } else {
                            maxOf(lr[c] * 0.45f, 0.0001f)
                        }
                    }
                    val scale = (abs(diff).toFloat() / maxOf(12f, target[c] * 0.15f)).coerceIn(0.15f, 1.0f)
                    val delta = lr[c] * scale
                    bias[c] = (bias[c] + if (diff > 0) delta else -delta).coerceIn(-1.5f, 1.5f)
                }
                prevDiff[c] = diff
            }

            var activeSum = 0f
            var activeCount = 0
            for (c in 0 until k) {
                if (target[c] > 0) {
                    activeSum += bias[c]
                    activeCount++
                }
            }
            if (activeCount > 0) {
                val mean = activeSum / activeCount
                for (c in 0 until k) {
                    if (target[c] > 0) {
                        bias[c] -= mean
                    }
                }
            }

            val candidate = serpentineFloydSteinberg(source, width, height, palette, bias)
            currentHist = histogram(candidate, k)
            val mismatch = excessPixels(currentHist, target)
            if (mismatch < bestMismatch) {
                bestMismatch = mismatch
                bestIndices = candidate
                if (bestMismatch <= stopThreshold) {
                    break
                }
            }
        }
        return bestIndices to bestMismatch
    }

    private fun exactMinDeltaAlign(
        initial: IntArray,
        source: OkLabBuffer,
        width: Int,
        palette: SharedPalette,
        target: IntArray,
    ): IntArray {
        val result = initial.copyOf()
        val k = palette.size
        val counts = histogram(result, k)
        var remainingExcess = excessPixels(counts, target)
        if (remainingExcess == 0) {
            return result
        }

        val palL = palette.okLab.l
        val palA = palette.okLab.a
        val palB = palette.okLab.b

        class Candidate(val pixelIndex: Int, val targetColor: Int, val score: Float) : Comparable<Candidate> {
            override fun compareTo(other: Candidate): Int = score.compareTo(other.score)
        }

        fun findBestDeficitCandidate(pixelIndex: Int, currentColor: Int): Candidate {
            val pl = source.l[pixelIndex]
            val pa = source.a[pixelIndex]
            val pb = source.b[pixelIndex]
            val oldL = pl - palL[currentColor]
            val oldA = pa - palA[currentColor]
            val oldB = pb - palB[currentColor]
            val oldDist = oldL * oldL + oldA * oldA + oldB * oldB

            var bestColor = -1
            var bestDist = Float.MAX_VALUE
            for (c in 0 until k) {
                if (counts[c] < target[c]) {
                    val dL = pl - palL[c]
                    val dA = pa - palA[c]
                    val dB = pb - palB[c]
                    val d = dL * dL + dA * dA + dB * dB
                    if (d < bestDist) {
                        bestDist = d
                        bestColor = c
                    }
                }
            }
            check(bestColor >= 0) { "配额对齐时未能找到尚有空余配额的颜色桶" }
            val x = pixelIndex % width
            val y = pixelIndex / width
            val spatialJitter = bayer8x8[((y and 7) shl 3) or (x and 7)] * 0.02f
            return Candidate(pixelIndex, bestColor, (bestDist - oldDist) + spatialJitter)
        }

        val heap = PriorityQueue<Candidate>(maxOf(16, remainingExcess * 2))
        for (i in result.indices) {
            val c = result[i]
            if (counts[c] > target[c]) {
                heap.add(findBestDeficitCandidate(i, c))
            }
        }

        while (remainingExcess > 0) {
            val top = heap.poll() ?: error("配额对齐堆提前耗尽，剩余差额: $remainingExcess")
            val curColor = result[top.pixelIndex]
            if (counts[curColor] <= target[curColor]) {
                continue
            }
            val dstColor = top.targetColor
            if (counts[dstColor] < target[dstColor]) {
                result[top.pixelIndex] = dstColor
                counts[curColor]--
                counts[dstColor]++
                remainingExcess--
            } else {
                heap.add(findBestDeficitCandidate(top.pixelIndex, curColor))
            }
        }

        return result
    }

    private fun computeTargetHistogram(histA: IntArray, histB: IntArray, totalPixels: Int): IntArray {
        val k = histA.size
        val target = IntArray(k)
        val remainders = DoubleArray(k)
        var sum = 0
        for (c in 0 until k) {
            val avg = (histA[c] + histB[c]) * 0.5
            val floored = floor(avg).toInt()
            target[c] = floored
            remainders[c] = avg - floored
            sum += floored
        }
        var diff = totalPixels - sum
        if (diff > 0) {
            val order = (0 until k).sortedByDescending { remainders[it] }
            for (idx in 0 until diff) {
                target[order[idx % k]]++
            }
        } else if (diff < 0) {
            val order = (0 until k).sortedBy { remainders[it] }
            var cursor = 0
            while (diff < 0) {
                val c = order[cursor % k]
                if (target[c] > 0) {
                    target[c]--
                    diff++
                }
                cursor++
            }
        }
        return target
    }

    private fun histogram(indices: IntArray, k: Int): IntArray {
        val counts = IntArray(k)
        for (c in indices) {
            counts[c]++
        }
        return counts
    }

    private fun excessPixels(counts: IntArray, target: IntArray): Int {
        var excess = 0
        for (c in counts.indices) {
            if (counts[c] > target[c]) {
                excess += counts[c] - target[c]
            }
        }
        return excess
    }
}
