package com.sonique.media3.exoplayer

import java.util.Collections
import java.util.IdentityHashMap
import kotlin.random.Random

/** Queue indices and navigation, independent of players, dispatchers, and audio focus. */
internal class QueueOrder<T>(private val random: Random = Random.Default) {
    private val entries = mutableListOf<T>()
    val items: List<T> get() = entries
    var currentIndex = -1
    var repeatMode = 0
    var shuffleEnabled = false
        set(value) {
            if (field == value) return
            field = value
            rebuildShuffle()
        }
    private val order = mutableListOf<Int>()
    private val positions = mutableListOf<Int>()

    /**
     * Tracks pinned right after the current item when appending under shuffle (e.g. Play Next or an
     * in-flight crossfade target), tracked by object identity so duplicate song IDs stay distinct.
     */
    private val pinnedNextItems: MutableSet<T> =
        Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<T, Boolean>()))

    fun pinNext(item: T) {
        pinnedNextItems.add(item)
    }

    fun unpinCurrent() {
        entries.getOrNull(currentIndex)?.let { pinnedNextItems.remove(it) }
    }

    fun pointAtFirstItemIfUnset() {
        if (currentIndex < 0 && entries.isNotEmpty()) currentIndex = 0
    }

    fun set(item: T) {
        entries.clear()
        entries += item
        currentIndex = 0
        rebuildShuffle()
    }

    fun add(item: T) {
        val newIndex = entries.size
        entries += item
        pointAtFirstItemIfUnset()
        if (shuffleEnabled) {
            insertAppendedIntoOrder(newIndex)
        }
    }

    fun insert(index: Int, item: T) {
        if (index !in 0..entries.size) return
        val previousIndex = currentIndex
        val previousPosition = positions.getOrNull(previousIndex) ?: 0
        entries.add(index, item)
        if (previousIndex >= 0 && index <= previousIndex) currentIndex++
        pointAtFirstItemIfUnset()
        if (shuffleEnabled && previousIndex >= 0 && index == previousIndex + 1) {
            for (i in order.indices) if (order[i] >= index) order[i]++
            order.add((previousPosition + 1).coerceIn(0, order.size), index)
            pinnedNextItems.add(item)
            rebuildPositions()
        } else {
            rebuildShuffle()
        }
    }

    fun remove(index: Int): T {
        val shuffledPos = if (shuffleEnabled) positions.getOrNull(index) ?: -1 else -1
        val item = entries.removeAt(index)
        pinnedNextItems.remove(item)
        if (shuffleEnabled) {
            removeIndexFromOrder(index)
        }
        when {
            index < currentIndex -> currentIndex--
            index == currentIndex -> {
                if (shuffleEnabled && order.isNotEmpty()) {
                    currentIndex = order[shuffledPos.coerceIn(0, order.lastIndex)]
                } else {
                    currentIndex = currentIndex.coerceAtMost(entries.lastIndex)
                }
                unpinCurrent()
            }
        }
        return item
    }

    fun removeRange(fromIndex: Int, toIndex: Int): List<T> {
        if (fromIndex < 0 || toIndex <= fromIndex || toIndex > entries.size || toIndex > currentIndex) {
            return emptyList()
        }
        val removed = entries.subList(fromIndex, toIndex).toList()
        entries.subList(fromIndex, toIndex).clear()
        removed.forEach { pinnedNextItems.remove(it) }
        currentIndex -= removed.size
        if (shuffleEnabled) {
            val filtered =
                order.mapNotNull { orig ->
                    when {
                        orig in fromIndex until toIndex -> null
                        orig >= toIndex -> orig - removed.size
                        else -> orig
                    }
                }
            order.clear()
            order.addAll(filtered)
            rebuildPositions()
            if (!orderCovers(entries.size)) rebuildShuffle()
        }
        return removed
    }

    fun move(from: Int, to: Int) {
        if (from !in entries.indices || to !in entries.indices) return
        entries.add(to, entries.removeAt(from))
        currentIndex =
            when {
                currentIndex == from -> to
                from < currentIndex && to >= currentIndex -> currentIndex - 1
                from > currentIndex && to <= currentIndex -> currentIndex + 1
                else -> currentIndex
            }
        rebuildShuffle()
    }

    fun moveShuffled(fromPos: Int, toPos: Int): Boolean {
        if (!shuffleEnabled || fromPos !in order.indices || toPos !in order.indices) return false
        order.add(toPos, order.removeAt(fromPos))
        rebuildPositions()
        entries.getOrNull(order[toPos])?.let { moved ->
            val currentPos = positions.getOrNull(currentIndex) ?: -1
            if (toPos == currentPos + 1) pinnedNextItems.add(moved) else pinnedNextItems.remove(moved)
        }
        return true
    }

    fun replace(index: Int, item: T) {
        entries[index] = item
    }

    fun clear() {
        entries.clear()
        currentIndex = -1
        rebuildShuffle()
    }

    fun timeline(): List<T> = if (shuffleEnabled) order.map { entries[it] } else entries.toList()

    fun originalIndex(position: Int): Int =
        if (shuffleEnabled) order.getOrNull(position) ?: -1 else position.takeIf { it in entries.indices } ?: -1

    private fun position(): Int = if (shuffleEnabled) positions.getOrNull(currentIndex) ?: -1 else currentIndex

    fun hasNext(ignoreRepeatOne: Boolean = false): Boolean =
        currentIndex in entries.indices && (repeatMode == 2 || (repeatMode == 1 && !ignoreRepeatOne) || position() < entries.lastIndex)

    fun hasPrevious(ignoreRepeatOne: Boolean = false): Boolean =
        currentIndex in entries.indices && (repeatMode == 2 || (repeatMode == 1 && !ignoreRepeatOne) || position() > 0)

    fun nextIndex(ignoreRepeatOne: Boolean = false): Int = adjacent(1, ignoreRepeatOne)

    fun previousIndex(ignoreRepeatOne: Boolean = false): Int = adjacent(-1, ignoreRepeatOne)

    private fun adjacent(step: Int, ignoreRepeatOne: Boolean = false): Int {
        if (currentIndex !in entries.indices) return -1
        if (repeatMode == 1 && !ignoreRepeatOne) return currentIndex
        var next = position() + step
        if (repeatMode == 2) next = (next + entries.size) % entries.size
        if (next !in entries.indices) return currentIndex
        return originalIndex(next)
    }

    fun upcomingIndices(count: Int): List<Int> {
        if (currentIndex !in entries.indices || count <= 0) return emptyList()
        return (1..minOf(count, entries.size - 1)).mapNotNull { offset ->
            val position = position() + offset
            val next = if (repeatMode == 2) position % entries.size else position
            originalIndex(next).takeIf { it >= 0 && it != currentIndex }
        }
    }

    private fun orderCovers(expectedSize: Int): Boolean {
        if (order.size != expectedSize || positions.size != expectedSize) return false
        val seen = BooleanArray(expectedSize)
        for (i in 0 until expectedSize) {
            val orig = order.getOrNull(i) ?: return false
            if (orig !in 0 until expectedSize || seen[orig]) return false
            seen[orig] = true
        }
        return true
    }

    private fun insertAppendedIntoOrder(appendedIndex: Int) {
        val previousSize = entries.size - 1
        if (!orderCovers(previousSize)) {
            rebuildShuffle()
            return
        }
        val orderSize = order.size
        val currentPos = (positions.getOrNull(currentIndex) ?: -1).coerceIn(-1, orderSize - 1)
        var firstOpenPos = currentPos + 1
        while (firstOpenPos < orderSize) {
            val item = entries.getOrNull(order[firstOpenPos]) ?: break
            if (item !in pinnedNextItems) break
            firstOpenPos++
        }
        val insertAt = if (firstOpenPos <= orderSize) random.nextInt(firstOpenPos, orderSize + 1) else orderSize
        order.add(insertAt, appendedIndex)
        rebuildPositions()
    }

    private fun removeIndexFromOrder(removedOriginalIndex: Int) {
        order.remove(removedOriginalIndex)
        for (i in order.indices) {
            if (order[i] > removedOriginalIndex) {
                order[i]--
            }
        }
        rebuildPositions()
        if (!orderCovers(entries.size)) rebuildShuffle()
    }

    private fun rebuildShuffle() {
        pinnedNextItems.clear()
        order.clear()
        positions.clear()
        if (!shuffleEnabled) return
        val rest = entries.indices.filter { it != currentIndex }.shuffled(random)
        if (currentIndex in entries.indices) order += currentIndex
        order += rest
        rebuildPositions()
    }

    private fun rebuildPositions() {
        positions.clear()
        positions.addAll(List(entries.size) { 0 })
        order.forEachIndexed { position, original ->
            if (original in positions.indices) positions[original] = position
        }
    }
}
