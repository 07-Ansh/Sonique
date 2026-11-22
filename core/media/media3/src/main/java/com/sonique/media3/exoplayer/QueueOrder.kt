package com.sonique.media3.exoplayer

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

    fun set(item: T) {
        entries.clear()
        entries += item
        currentIndex = 0
        rebuildShuffle()
    }

    fun add(item: T) {
        val newIndex = entries.size
        entries += item
        if (currentIndex < 0) {
            currentIndex = 0
        }
        if (shuffleEnabled) {
            order.add(newIndex)
            rebuildPositions()
        }
    }

    fun insert(index: Int, item: T) {
        if (index !in 0..entries.size) return
        val previousIndex = currentIndex
        val previousPosition = positions.getOrNull(previousIndex) ?: 0
        entries.add(index, item)
        if (index <= currentIndex) currentIndex++
        if (shuffleEnabled && previousIndex >= 0 && index == previousIndex + 1) {
            for (i in order.indices) if (order[i] >= index) order[i]++
            order.add((previousPosition + 1).coerceIn(0, order.size), index)
            rebuildPositions()
        } else rebuildShuffle()
    }

    fun remove(index: Int): T {
        val item = entries.removeAt(index)
        if (index < currentIndex) currentIndex--
        else if (index == currentIndex) currentIndex = currentIndex.coerceAtMost(entries.lastIndex)
        rebuildShuffle()
        return item
    }

    fun move(from: Int, to: Int) {
        if (from !in entries.indices || to !in entries.indices) return
        entries.add(to, entries.removeAt(from))
        currentIndex = when {
            currentIndex == from -> to
            from < currentIndex && to >= currentIndex -> currentIndex - 1
            from > currentIndex && to <= currentIndex -> currentIndex + 1
            else -> currentIndex
        }
        rebuildShuffle()
    }

    fun replace(index: Int, item: T) { entries[index] = item }
    fun clear() {
        entries.clear()
        currentIndex = -1
        rebuildShuffle()
    }

    fun timeline(): List<T> = if (shuffleEnabled) order.map { entries[it] } else entries.toList()
    fun originalIndex(position: Int): Int = if (shuffleEnabled) order.getOrNull(position) ?: -1 else position.takeIf { it in entries.indices } ?: -1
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

    private fun rebuildShuffle() {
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
        order.forEachIndexed { position, original -> positions[original] = position }
    }
}
