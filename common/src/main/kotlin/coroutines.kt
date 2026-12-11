package top.e404.tavolo.util

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * 单帧预览切片接口，允许 pmap/pmapIndexed 在保持虚拟总帧数语义的同时只计算目标单帧。
 */
interface SingleIndexSlice<out T> : Iterable<T> {
    val singleIndex: Int
    val singleValue: T
}

suspend fun <A, B> Iterable<A>.pmap(block: suspend A.() -> B): MutableList<B> {
    if (this is SingleIndexSlice<A>) {
        return mutableListOf(block(singleValue))
    }
    return coroutineScope {
        map { async { block(it) } }.awaitAll()
    }.toMutableList()
}

suspend fun <A, B> Iterable<A>.pmapIndexed(block: suspend A.(Int) -> B): MutableList<B> {
    if (this is SingleIndexSlice<A>) {
        return mutableListOf(block(singleValue, singleIndex))
    }
    return coroutineScope {
        mapIndexed { index, a -> async { a.block(index) } }.awaitAll()
    }.toMutableList()
}