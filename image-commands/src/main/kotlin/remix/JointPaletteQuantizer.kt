package top.e404.tavolo.remix

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.random.Random

/**
 * 共享全局调色板，同时保存不透明 ARGB 值与对应的 OKLab 感知坐标。
 */
internal class SharedPalette(
    val argb: IntArray,
    val okLab: OkLabBuffer,
) {
    val size: Int
        get() = argb.size
}

/**
 * 联合调色板提取器：合并图 A 与图 B 的像素，在 OKLab 感知空间中并行执行多起点 K-Means++ 聚类，
 * 择优选取最低量化总误差的聚类中心，并去重后按亮度排序。
 */
internal object JointPaletteQuantizer {
    private const val MAX_SAMPLE_COUNT = 44_000
    private const val MAX_ITERATIONS = 28
    private const val RESTART_COUNT = 2

    suspend fun extract(labA: OkLabBuffer, labB: OkLabBuffer, k: Int, seed: Long): SharedPalette {
        val samples = buildJointSamples(labA, labB)
        val candidates = coroutineScope {
            (0 until RESTART_COUNT).map { restart ->
                async(Dispatchers.Default) {
                    runSingleKMeans(samples, k, seed + restart * 1_000_003L)
                }
            }.awaitAll()
        }
        val best = candidates.minBy { it.sse }

        val uniqueColors = LinkedHashSet<Int>(k)
        for (c in 0 until k) {
            uniqueColors.add(OkLabColor.toArgb(best.cL[c], best.cA[c], best.cB[c]))
        }
        if (uniqueColors.size < 2) {
            uniqueColors.add(0xFF000000.toInt())
            uniqueColors.add(0xFFFFFFFF.toInt())
        }

        val rawArgb = uniqueColors.toIntArray()
        val rawLab = OkLabColor.convertArgbBatch(rawArgb)
        val order = rawArgb.indices.sortedBy { rawLab.l[it] }
        val sortedArgb = IntArray(order.size) { rawArgb[order[it]] }
        val sortedLab = OkLabColor.convertArgbBatch(sortedArgb)
        return SharedPalette(sortedArgb, sortedLab)
    }

    private class ClusterRun(
        val cL: FloatArray,
        val cA: FloatArray,
        val cB: FloatArray,
        val sse: Double,
    )

    private fun runSingleKMeans(samples: OkLabBuffer, k: Int, seed: Long): ClusterRun {
        val n = samples.size
        val random = Random(seed)

        val cL = FloatArray(k)
        val cA = FloatArray(k)
        val cB = FloatArray(k)

        val first = random.nextInt(n)
        cL[0] = samples.l[first]
        cA[0] = samples.a[first]
        cB[0] = samples.b[first]

        val minDistSq = FloatArray(n) { Float.MAX_VALUE }
        for (cluster in 1 until k) {
            val prevL = cL[cluster - 1]
            val prevA = cA[cluster - 1]
            val prevB = cB[cluster - 1]
            var distSum = 0.0
            for (i in 0 until n) {
                val dL = samples.l[i] - prevL
                val dA = samples.a[i] - prevA
                val dB = samples.b[i] - prevB
                val d = dL * dL + dA * dA + dB * dB
                if (d < minDistSq[i]) {
                    minDistSq[i] = d
                }
                distSum += minDistSq[i]
            }
            val chosen = if (distSum <= 1e-12) {
                random.nextInt(n)
            } else {
                var threshold = random.nextDouble() * distSum
                var idx = n - 1
                for (i in 0 until n) {
                    threshold -= minDistSq[i]
                    if (threshold <= 0.0) {
                        idx = i
                        break
                    }
                }
                idx
            }
            cL[cluster] = samples.l[chosen]
            cA[cluster] = samples.a[chosen]
            cB[cluster] = samples.b[chosen]
        }

        val assignments = IntArray(n) { -1 }
        val sumL = DoubleArray(k)
        val sumA = DoubleArray(k)
        val sumB = DoubleArray(k)
        val counts = IntArray(k)
        var lastSse = Double.MAX_VALUE

        for (iter in 0 until MAX_ITERATIONS) {
            sumL.fill(0.0)
            sumA.fill(0.0)
            sumB.fill(0.0)
            counts.fill(0)
            var changed = 0
            var worstSample = 0
            var worstDist = -1f
            var sse = 0.0

            for (i in 0 until n) {
                val pl = samples.l[i]
                val pa = samples.a[i]
                val pb = samples.b[i]
                var bestC = 0
                var bestDist = Float.MAX_VALUE
                for (c in 0 until k) {
                    val dL = pl - cL[c]
                    val dA = pa - cA[c]
                    val dB = pb - cB[c]
                    val d = dL * dL + dA * dA + dB * dB
                    if (d < bestDist) {
                        bestDist = d
                        bestC = c
                    }
                }
                sse += bestDist
                if (assignments[i] != bestC) {
                    assignments[i] = bestC
                    changed++
                }
                if (bestDist > worstDist) {
                    worstDist = bestDist
                    worstSample = i
                }
                sumL[bestC] += pl
                sumA[bestC] += pa
                sumB[bestC] += pb
                counts[bestC]++
            }
            lastSse = sse

            for (c in 0 until k) {
                val cnt = counts[c]
                if (cnt > 0) {
                    cL[c] = (sumL[c] / cnt).toFloat()
                    cA[c] = (sumA[c] / cnt).toFloat()
                    cB[c] = (sumB[c] / cnt).toFloat()
                } else {
                    cL[c] = samples.l[worstSample]
                    cA[c] = samples.a[worstSample]
                    cB[c] = samples.b[worstSample]
                    worstSample = (worstSample + 997) % n
                }
            }
            if (changed == 0 || changed * 2000 < n) {
                break
            }
        }
        return ClusterRun(cL, cA, cB, lastSse)
    }

    private fun buildJointSamples(labA: OkLabBuffer, labB: OkLabBuffer): OkLabBuffer {
        val totalPerImage = labA.size
        val total = totalPerImage * 2
        if (total <= MAX_SAMPLE_COUNT) {
            val l = FloatArray(total)
            val a = FloatArray(total)
            val b = FloatArray(total)
            labA.l.copyInto(l, 0)
            labA.a.copyInto(a, 0)
            labA.b.copyInto(b, 0)
            labB.l.copyInto(l, totalPerImage)
            labB.a.copyInto(a, totalPerImage)
            labB.b.copyInto(b, totalPerImage)
            return OkLabBuffer(l, a, b)
        }
        val halfSamples = MAX_SAMPLE_COUNT / 2
        val l = FloatArray(halfSamples * 2)
        val a = FloatArray(halfSamples * 2)
        val b = FloatArray(halfSamples * 2)
        val step = totalPerImage.toDouble() / halfSamples.toDouble()
        for (i in 0 until halfSamples) {
            val src = (i * step).toInt().coerceIn(0, totalPerImage - 1)
            l[i] = labA.l[src]
            a[i] = labA.a[src]
            b[i] = labA.b[src]
            val dstB = halfSamples + i
            l[dstB] = labB.l[src]
            a[dstB] = labB.a[src]
            b[dstB] = labB.b[src]
        }
        return OkLabBuffer(l, a, b)
    }
}
