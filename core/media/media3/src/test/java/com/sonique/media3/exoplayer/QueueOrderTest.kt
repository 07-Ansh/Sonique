package com.sonique.media3.exoplayer

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class QueueOrderTest {
    private fun queue(): QueueOrder<String> = QueueOrder<String>(Random(7)).apply {
        set("a"); add("b"); add("c"); add("d")
    }

    @Test fun emptyQueueNeverNavigatesEvenWithRepeat() {
        val queue = QueueOrder<String>()
        for (repeat in 0..2) {
            queue.repeatMode = repeat
            assertFalse(queue.hasNext()); assertFalse(queue.hasPrevious())
            assertEquals(-1, queue.nextIndex()); assertEquals(-1, queue.previousIndex())
        }
    }

    @Test fun singleTrackAndRepeatModes() {
        val queue = QueueOrder<String>().apply { set("a") }
        assertFalse(queue.hasNext()); assertFalse(queue.hasPrevious())
        for (repeat in 1..2) {
            queue.repeatMode = repeat
            assertTrue(queue.hasNext()); assertTrue(queue.hasPrevious())
            assertEquals(0, queue.nextIndex()); assertEquals(0, queue.previousIndex())
        }
        assertTrue(queue.upcomingIndices(3).isEmpty())
    }

    @Test fun boundariesAndRepeatNavigation() {
        val queue = queue()
        assertFalse(queue.hasPrevious()); assertEquals(1, queue.nextIndex())
        queue.currentIndex = 3
        assertFalse(queue.hasNext()); assertEquals(2, queue.previousIndex())
        queue.repeatMode = 2
        assertEquals(0, queue.nextIndex())
        queue.currentIndex = 0
        assertEquals(3, queue.previousIndex())
        queue.repeatMode = 1
        assertEquals(0, queue.nextIndex()); assertEquals(0, queue.previousIndex())
    }

    @Test fun shuffleKeepsCurrentFirstAndUsesShuffledBoundaries() {
        val queue = queue().apply { currentIndex = 2; shuffleEnabled = true }
        val sameSeed = queue().apply { currentIndex = 2; shuffleEnabled = true }
        assertEquals(sameSeed.timeline(), queue.timeline())
        assertEquals("c", queue.timeline().first())
        assertFalse(queue.hasPrevious())
        assertEquals(queue.originalIndex(1), queue.nextIndex())
        queue.currentIndex = queue.originalIndex(3)
        assertFalse(queue.hasNext())
        queue.repeatMode = 2
        assertEquals(queue.originalIndex(0), queue.nextIndex())
        queue.shuffleEnabled = false
        assertEquals(listOf("a", "b", "c", "d"), queue.timeline())
    }

    @Test fun playNextInsertionPreservesShuffleMapping() {
        val queue = queue().apply { currentIndex = 1; shuffleEnabled = true }
        val before = queue.timeline()
        queue.insert(2, "new")
        assertEquals(listOf("b", "new") + before.drop(1), queue.timeline())
        assertEquals("new", queue.items[queue.nextIndex()])
        assertEquals(queue.items.toSet(), queue.timeline().toSet())
    }

    @Test fun insertRemoveAndMoveKeepCurrentTrackAndPermutation() {
        val queue = queue().apply { currentIndex = 2; shuffleEnabled = true }
        queue.insert(0, "first")
        assertEquals("c", queue.items[queue.currentIndex])
        queue.move(3, 1)
        assertEquals("c", queue.items[queue.currentIndex])
        queue.remove(0)
        assertEquals("c", queue.items[queue.currentIndex])
        assertEquals(queue.items.toSet(), queue.timeline().toSet())
        assertEquals(queue.items.size, queue.timeline().size)
        queue.remove(queue.currentIndex)
        assertTrue(queue.currentIndex in queue.items.indices)
        queue.clear()
        assertEquals(-1, queue.currentIndex); assertTrue(queue.timeline().isEmpty())
    }

    @Test fun precacheFollowsShuffleAndWrapsOnlyWithRepeatAll() {
        val queue = queue().apply { currentIndex = 1; shuffleEnabled = true }
        assertEquals((1..3).map(queue::originalIndex), queue.upcomingIndices(10))
        queue.currentIndex = queue.originalIndex(3)
        assertTrue(queue.upcomingIndices(10).isEmpty())
        queue.repeatMode = 2
        assertEquals((0..2).map(queue::originalIndex), queue.upcomingIndices(10))
    }

    @Test fun manualSkipBypassesRepeatOne() {
        val queue = queue().apply { currentIndex = 1; repeatMode = 1 }
        // Default repeat one returns currentIndex
        assertEquals(1, queue.nextIndex())
        assertEquals(1, queue.previousIndex())
        // Explicit manual skip advances past repeat one
        assertEquals(2, queue.nextIndex(ignoreRepeatOne = true))
        assertEquals(0, queue.previousIndex(ignoreRepeatOne = true))
    }

    @Test fun addPreservesExistingShuffleOrder() {
        val queue = queue().apply { currentIndex = 1; shuffleEnabled = true }
        val before = queue.timeline()
        queue.add("appended")
        assertEquals(before, queue.timeline().filter { it != "appended" })
        assertTrue(queue.timeline().indexOf("appended") > 0)
    }

    @Test fun addKeepsPlayNextAndPinnedTracksAheadInShuffleOrder() {
        val queue = queue().apply { currentIndex = 1; shuffleEnabled = true }
        queue.insert(2, "playNext")
        repeat(20) { i ->
            queue.add("extra$i")
            assertEquals("playNext", queue.items[queue.nextIndex()])
        }
    }

    @Test fun removePreservesRemainingShuffleOrderAndRangeTrimWorks() {
        val queue = queue().apply { currentIndex = 2; shuffleEnabled = true }
        val expectedRemaining = queue.timeline().filter { it != "a" }
        queue.remove(0)
        assertEquals(expectedRemaining, queue.timeline())

        val linear = queue().apply { currentIndex = 3 }
        assertTrue(linear.removeRange(0, 4).isEmpty())
        val removed = linear.removeRange(0, 2)
        assertEquals(listOf("a", "b"), removed)
        assertEquals(listOf("c", "d"), linear.items)
        assertEquals(1, linear.currentIndex)
    }

    @Test fun moveShuffledReordersTimelineOnly() {
        val queue = queue().apply { currentIndex = 0; shuffleEnabled = true }
        val originalItems = queue.items.toList()
        val before = queue.timeline()
        assertTrue(queue.moveShuffled(3, 1))
        assertEquals(originalItems, queue.items)
        assertEquals(before[3], queue.timeline()[1])
        assertEquals(before[3], queue.items[queue.nextIndex()])
    }
}
