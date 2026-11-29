package top.e404.tavolo.remix

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.random.Random

/**
 * 像素运动匹配表：第 i 个粒子携带颜色 colorIndex[i]，
 * 从图 A' 的 (srcX[i], srcY[i]) 平滑移动至图 B' 的 (dstX[i], dstY[i])。
 */
internal class PixelMatching(
    val colorIndex: IntArray,
    val srcX: ShortArray,
    val srcY: ShortArray,
    val dstX: ShortArray,
    val dstY: ShortArray,
    val costBeforeRefine: Long,
    val costAfterRefine: Long,
) {
    val size: Int
        get() = colorIndex.size
}

/**
 * 全桶统一二维空间近似最优传输（按色桶并行，无 O(n^2) 距离矩阵内存分配）。
 *
 * 每个同色桶独立执行：
 * 1. 二维坐标递归二分（Recursive Coordinate Bisection）：O(m log m) 建立无大范围折返的初始匹配；
 * 2. 多尺度 2-opt 交换精修：利用 (a1 - a2)·(b1 - b2) < 0 等价于交换后总距离平方严格减小，
 *    小桶全对精修，中大桶结合跨距、随机长程探针与斐波那契多半径二维空间网格邻域扫描消除交叉。
 */
internal object SpatialBucketMatcher {
    private const val SMALL_BUCKET_ALL_PAIRS_LIMIT = 320
    private val neighborRings = intArrayOf(1, 2, 3, 5, 8, 13, 21, 34)

    suspend fun matchAllBuckets(
        indicesA: IntArray,
        indicesB: IntArray,
        width: Int,
        height: Int,
        paletteSize: Int,
        swapRounds: Int,
        seed: Long,
    ): PixelMatching {
        val total = width * height
        val countA = IntArray(paletteSize)
        val countB = IntArray(paletteSize)
        for (i in 0 until total) {
            countA[indicesA[i]]++
            countB[indicesB[i]]++
        }
        check(countA.contentEquals(countB)) { "分桶匹配前置校验失败：图 A' 与图 B' 直方图不一致" }

        val bucketOffsets = IntArray(paletteSize + 1)
        for (c in 0 until paletteSize) {
            bucketOffsets[c + 1] = bucketOffsets[c] + countA[c]
        }

        val colorIndex = IntArray(total)
        val srcX = ShortArray(total)
        val srcY = ShortArray(total)
        val dstX = ShortArray(total)
        val dstY = ShortArray(total)

        val writeA = bucketOffsets.copyOf(paletteSize)
        val writeB = bucketOffsets.copyOf(paletteSize)
        for (y in 0 until height) {
            val rowOffset = y * width
            val sy = y.toShort()
            for (x in 0 until width) {
                val sx = x.toShort()
                val idx = rowOffset + x
                val cA = indicesA[idx]
                val posA = writeA[cA]++
                colorIndex[posA] = cA
                srcX[posA] = sx
                srcY[posA] = sy

                val cB = indicesB[idx]
                val posB = writeB[cB]++
                dstX[posB] = sx
                dstY[posB] = sy
            }
        }

        val bucketCosts = coroutineScope {
            (0 until paletteSize).map { c ->
                val start = bucketOffsets[c]
                val end = bucketOffsets[c + 1]
                async(Dispatchers.Default) {
                    solveBucket(
                        srcX = srcX,
                        srcY = srcY,
                        dstX = dstX,
                        dstY = dstY,
                        start = start,
                        end = end,
                        width = width,
                        height = height,
                        swapRounds = swapRounds,
                        seed = seed + c * 31_337L,
                    )
                }
            }.awaitAll()
        }

        var costBefore = 0L
        var costAfter = 0L
        for ((before, after) in bucketCosts) {
            costBefore += before
            costAfter += after
        }

        return PixelMatching(
            colorIndex = colorIndex,
            srcX = srcX,
            srcY = srcY,
            dstX = dstX,
            dstY = dstY,
            costBeforeRefine = costBefore,
            costAfterRefine = costAfter,
        )
    }

    private fun solveBucket(
        srcX: ShortArray,
        srcY: ShortArray,
        dstX: ShortArray,
        dstY: ShortArray,
        start: Int,
        end: Int,
        width: Int,
        height: Int,
        swapRounds: Int,
        seed: Long,
    ): Pair<Long, Long> {
        val m = end - start
        if (m <= 1) {
            val d = if (m == 1) distSq(srcX[start], srcY[start], dstX[start], dstY[start]) else 0L
            return d to d
        }

        recursiveBisect(srcX, srcY, dstX, dstY, start, end)
        val before = bucketCost(srcX, srcY, dstX, dstY, start, end)

        if (swapRounds > 0) {
            if (m <= SMALL_BUCKET_ALL_PAIRS_LIMIT) {
                refineSmallBucketAllPairs(srcX, srcY, dstX, dstY, start, end, swapRounds)
            } else {
                refineLargeBucketSpatial(
                    srcX = srcX,
                    srcY = srcY,
                    dstX = dstX,
                    dstY = dstY,
                    start = start,
                    end = end,
                    width = width,
                    height = height,
                    rounds = swapRounds,
                    random = Random(seed),
                )
            }
        }
        val after = bucketCost(srcX, srcY, dstX, dstY, start, end)
        return before to after
    }

    private fun recursiveBisect(
        ax: ShortArray,
        ay: ShortArray,
        bx: ShortArray,
        by: ShortArray,
        start: Int,
        end: Int,
    ) {
        if (end - start <= 1) return

        var minAx = Int.MAX_VALUE
        var maxAx = Int.MIN_VALUE
        var minAy = Int.MAX_VALUE
        var maxAy = Int.MIN_VALUE
        var minBx = Int.MAX_VALUE
        var maxBx = Int.MIN_VALUE
        var minBy = Int.MAX_VALUE
        var maxBy = Int.MIN_VALUE

        for (i in start until end) {
            val x1 = ax[i].toInt()
            val y1 = ay[i].toInt()
            if (x1 < minAx) minAx = x1
            if (x1 > maxAx) maxAx = x1
            if (y1 < minAy) minAy = y1
            if (y1 > maxAy) maxAy = y1

            val x2 = bx[i].toInt()
            val y2 = by[i].toInt()
            if (x2 < minBx) minBx = x2
            if (x2 > maxBx) maxBx = x2
            if (y2 < minBy) minBy = y2
            if (y2 > maxBy) maxBy = y2
        }

        val splitX = (maxAx - minAx) + (maxBx - minBx) >= (maxAy - minAy) + (maxBy - minBy)
        val mid = (start + end) ushr 1
        nthElement(ax, ay, start, end - 1, mid, splitX)
        nthElement(bx, by, start, end - 1, mid, splitX)

        recursiveBisect(ax, ay, bx, by, start, mid)
        recursiveBisect(ax, ay, bx, by, mid, end)
    }

    private fun nthElement(
        xs: ShortArray,
        ys: ShortArray,
        leftInit: Int,
        rightInit: Int,
        target: Int,
        byX: Boolean,
    ) {
        var left = leftInit
        var right = rightInit
        while (left < right) {
            val pivotIdx = (left + right) ushr 1
            val pivotKey = coordKey(xs[pivotIdx], ys[pivotIdx], byX)
            swapPoint(xs, ys, pivotIdx, right)
            var store = left
            for (i in left until right) {
                if (coordKey(xs[i], ys[i], byX) < pivotKey) {
                    swapPoint(xs, ys, store, i)
                    store++
                }
            }
            swapPoint(xs, ys, store, right)
            when {
                store == target -> return
                store < target -> left = store + 1
                else -> right = store - 1
            }
        }
    }

    private fun coordKey(x: Short, y: Short, byX: Boolean): Int {
        return if (byX) {
            (x.toInt() shl 16) or (y.toInt() and 0xFFFF)
        } else {
            (y.toInt() shl 16) or (x.toInt() and 0xFFFF)
        }
    }

    private fun refineSmallBucketAllPairs(
        ax: ShortArray,
        ay: ShortArray,
        bx: ShortArray,
        by: ShortArray,
        start: Int,
        end: Int,
        rounds: Int,
    ) {
        for (round in 0 until rounds) {
            var swaps = 0
            for (i in start until end - 1) {
                var bxi = bx[i].toInt()
                var byi = by[i].toInt()
                val axi = ax[i].toInt()
                val ayi = ay[i].toInt()
                for (j in i + 1 until end) {
                    val dax = axi - ax[j].toInt()
                    val day = ayi - ay[j].toInt()
                    val dbx = bxi - bx[j].toInt()
                    val dby = byi - by[j].toInt()
                    if (dax * dbx + day * dby < 0) {
                        val tmpX = bx[i]
                        val tmpY = by[i]
                        bx[i] = bx[j]
                        by[i] = by[j]
                        bx[j] = tmpX
                        by[j] = tmpY
                        bxi = bx[i].toInt()
                        byi = by[i].toInt()
                        swaps++
                    }
                }
            }
            if (swaps == 0) break
        }
    }

    private fun refineLargeBucketSpatial(
        srcX: ShortArray,
        srcY: ShortArray,
        dstX: ShortArray,
        dstY: ShortArray,
        start: Int,
        end: Int,
        width: Int,
        height: Int,
        rounds: Int,
        random: Random,
    ) {
        val m = end - start
        val total = width * height
        val gridA = IntArray(total) { -1 }
        val gridB = IntArray(total) { -1 }
        for (i in start until end) {
            gridA[srcY[i].toInt() * width + srcX[i].toInt()] = i
            gridB[dstY[i].toInt() * width + dstX[i].toInt()] = i
        }

        fun trySwap(i: Int, j: Int): Boolean {
            if (i == j) return false
            val dax = srcX[i].toInt() - srcX[j].toInt()
            val day = srcY[i].toInt() - srcY[j].toInt()
            val dbx = dstX[i].toInt() - dstX[j].toInt()
            val dby = dstY[i].toInt() - dstY[j].toInt()
            if (dax * dbx + day * dby < 0) {
                val biCell = dstY[i].toInt() * width + dstX[i].toInt()
                val bjCell = dstY[j].toInt() * width + dstX[j].toInt()
                val tmpX = dstX[i]
                val tmpY = dstY[i]
                dstX[i] = dstX[j]
                dstY[i] = dstY[j]
                dstX[j] = tmpX
                dstY[j] = tmpY
                gridB[biCell] = j
                gridB[bjCell] = i
                return true
            }
            return false
        }

        for (round in 0 until rounds) {
            var swaps = 0

            var stride = 1
            while (stride < m) {
                for (i in start until end - stride) {
                    if (trySwap(i, i + stride)) swaps++
                }
                stride = stride shl 1
            }

            val randomProbes = if (round < 5) 8 else 3
            for (i in start until end) {
                repeat(randomProbes) {
                    val j = start + random.nextInt(m)
                    if (trySwap(i, j)) swaps++
                }
            }

            for (radius in neighborRings) {
                if (radius >= maxOf(width, height)) break
                for (i in start until end) {
                    val ax = srcX[i].toInt()
                    val ay = srcY[i].toInt()
                    swaps += probeGridNeighbors(i, ax, ay, radius, width, height, gridA, ::trySwap)

                    val bx = dstX[i].toInt()
                    val by = dstY[i].toInt()
                    swaps += probeGridNeighbors(i, bx, by, radius, width, height, gridB, ::trySwap)
                }
            }

            if (swaps == 0 || (round >= 4 && swaps * 1500 < m)) {
                break
            }
        }
    }

    private fun probeGridNeighbors(
        i: Int,
        cx: Int,
        cy: Int,
        radius: Int,
        width: Int,
        height: Int,
        grid: IntArray,
        trySwap: (Int, Int) -> Boolean,
    ): Int {
        var swaps = 0
        val rightX = cx + radius
        if (rightX < width) {
            val j = grid[cy * width + rightX]
            if (j >= 0 && trySwap(i, j)) swaps++
        }
        val downY = cy + radius
        if (downY < height) {
            val row = downY * width
            val jDown = grid[row + cx]
            if (jDown >= 0 && trySwap(i, jDown)) swaps++
            if (rightX < width) {
                val jDiagR = grid[row + rightX]
                if (jDiagR >= 0 && trySwap(i, jDiagR)) swaps++
            }
            val leftX = cx - radius
            if (leftX >= 0) {
                val jDiagL = grid[row + leftX]
                if (jDiagL >= 0 && trySwap(i, jDiagL)) swaps++
            }
        }
        return swaps
    }

    private fun swapPoint(xs: ShortArray, ys: ShortArray, i: Int, j: Int) {
        val tx = xs[i]
        val ty = ys[i]
        xs[i] = xs[j]
        ys[i] = ys[j]
        xs[j] = tx
        ys[j] = ty
    }

    private fun distSq(x1: Short, y1: Short, x2: Short, y2: Short): Long {
        val dx = (x1.toInt() - x2.toInt()).toLong()
        val dy = (y1.toInt() - y2.toInt()).toLong()
        return dx * dx + dy * dy
    }

    private fun bucketCost(
        ax: ShortArray,
        ay: ShortArray,
        bx: ShortArray,
        by: ShortArray,
        start: Int,
        end: Int,
    ): Long {
        var sum = 0L
        for (i in start until end) {
            sum += distSq(ax[i], ay[i], bx[i], by[i])
        }
        return sum
    }
}
