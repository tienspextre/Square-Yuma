package dev.lelonio.square.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ExoShuffleControllerTest {

    @Test
    fun setMediaItemsPlacesStartTrackFirstWhenShuffledAndTogglingOffRestoresOrder() {
        repeat(25) { seed ->
            val ctrl = ExoShuffleController()
            val tracks = (0 until 10).map { "track:$it" }.toMutableList()
            val isQueued: (Int) -> Boolean = { false }

            // Start unshuffled at index 4, then toggle shuffle ON.
            val (initPerm, initStart) = ctrl.planSetMediaItems(tracks.size, 4, Random(seed))
            assertEquals((0 until 10).toList(), initPerm)
            assertEquals(4, initStart)

            val toggleOn = ctrl.planToggle(true, initStart, tracks.size, isQueued, Random(seed))
            assertNotNull(toggleOn)
            val (permOn, curOn) = toggleOn!!
            assertEquals(0, curOn)
            assertEquals("track:4", tracks[permOn[curOn]])
            assertEquals((0 until 10).toSet(), permOn.toSet())
            val shuffledTracks = permOn.map { tracks[it] }

            // Toggling OFF puts track:4 back at index 4 in original order.
            val toggleOff = ctrl.planToggle(false, curOn, shuffledTracks.size, isQueued, Random(seed))
            assertNotNull(toggleOff)
            val (permOff, curOff) = toggleOff!!
            val restored = permOff.map { shuffledTracks[it] }
            assertEquals(tracks, restored)
            assertEquals(4, curOff)
            assertEquals("track:4", restored[curOff])
        }
    }

    @Test
    fun aShuffledQueueComesBackInTheOrderItWasPlaying() {
        val before = ExoShuffleController()
        val own = (0 until 12).map { "track:$it" }
        before.planSetMediaItems(own.size, 5)
        var playing = before.planToggle(true, 5, own.size, { false }, Random(3))!!.first.map(own::get)
        // One queued by hand since, right after the song playing.
        before.planAddAfter(1, 1, 0, 13, allQueued = true, isQueuedAt = { false })
        playing = playing.take(1) + "queued" + playing.drop(1)

        // What PlaybackService saves: the queue's own order, and each playing item's place in it.
        val unshuffled = before.unshuffled()!!
        val saved = unshuffled.map(playing::get)
        val order = unshuffled.indices.sortedBy(unshuffled::get)

        // And puts back.
        val after = ExoShuffleController()
        val loaded = order.map(saved::get)
        assertEquals(playing, loaded)
        after.planSetMediaItems(loaded.size, 0)
        after.restore(order)
        assertTrue(after.enabled)
        assertEquals(saved, after.planToggle(false, 0, loaded.size, { false })!!.first.map(loaded::get))
        assertEquals(own.toMutableList().apply { add(6, "queued") }, saved)
    }

    @Test
    fun planSetMediaItemsWhileAlreadyEnabledStartsChosenTrackAtZero() {
        val ctrl = ExoShuffleController()
        assertNotNull(ctrl.planToggle(true, 0, 0, { false }))
        assertTrue(ctrl.enabled)

        val (perm, start) = ctrl.planSetMediaItems(count = 8, startIndex = 5, random = Random(42))
        assertEquals(0, start)
        assertEquals(5, perm.first())
        assertEquals((0 until 8).toSet(), perm.toSet())

        val toggleOff = ctrl.planToggle(false, start, 8, { false })
        assertNotNull(toggleOff)
        val (permOff, curOff) = toggleOff!!
        assertEquals((0 until 8).toList(), permOff.map { perm[it] })
        assertEquals(5, curOff)
    }

    @Test
    fun togglingOnPinsQueuedRunAfterCurrentAndTogglingOffKeepsAddedAnchored() {
        val ctrl = ExoShuffleController()
        // Initial 6 tracks: T0..T5, playing T2, with T3 and T4 queued via Play Next.
        var list = mutableListOf("T0", "T1", "T2", "T3", "T4", "T5")
        val queuedSet = mutableSetOf("T3", "T4")
        ctrl.planSetMediaItems(list.size, 2)

        val on = ctrl.planToggle(true, 2, list.size, { list[it] in queuedSet }, Random(7))!!
        list = on.first.map { list[it] }.toMutableList()
        var cur = on.second
        assertEquals(0, cur)
        assertEquals("T2", list[0])
        assertEquals("T3", list[1])
        assertEquals("T4", list[2])
        assertEquals(setOf("T0", "T1", "T2", "T3", "T4", "T5"), list.toSet())

        // Append two non-queued tracks at the end while shuffled: they scatter after current + queued run (index >= 3).
        val addedAt = list.size
        list.addAll(listOf("T6", "T7"))
        val addPlan = ctrl.planAddAfter(
            at = addedAt,
            addedCount = 2,
            currentIndex = cur,
            totalAfterAdd = list.size,
            allQueued = false,
            isQueuedAt = { list[it] in queuedSet },
            random = Random(9),
        )!!
        list = addPlan.first.map { list[it] }.toMutableList()
        cur = addPlan.second
        assertEquals(0, cur)
        assertEquals(listOf("T2", "T3", "T4"), list.take(3))
        assertTrue(list.indexOf("T6") >= 3 && list.indexOf("T7") >= 3)

        // Move playing cursor to T1, then add Q8 hand-queued right after T1 -> must NOT reorder.
        val t1Idx = list.indexOf("T1")
        list.add(t1Idx + 1, "Q8")
        queuedSet.add("Q8")
        val queuedAdd = ctrl.planAddAfter(
            at = t1Idx + 1,
            addedCount = 1,
            currentIndex = t1Idx,
            totalAfterAdd = list.size,
            allQueued = true,
            isQueuedAt = { list[it] in queuedSet },
        )
        assertNull(queuedAdd)

        // Toggle OFF -> T0..T5 back in relative original order, with Q8 immediately following T1.
        val off = ctrl.planToggle(false, t1Idx, list.size, { list[it] in queuedSet })!!
        val restored = off.first.map { list[it] }
        assertEquals(t1Idx, list.indexOf("T1"))
        assertEquals("T1", restored[off.second])
        val originalIndices = listOf("T0", "T1", "T2", "T3", "T4", "T5").map { restored.indexOf(it) }
        assertEquals(originalIndices.sorted(), originalIndices)
        assertEquals(restored.indexOf("T1") + 1, restored.indexOf("Q8"))
    }

    @Test
    fun duplicateUrisRemainDistinctThroughMoveRemoveAndRestore() {
        val ctrl = ExoShuffleController()
        var list = mutableListOf("A#0", "B", "A#2", "C", "D")
        ctrl.planSetMediaItems(list.size, 0)

        val on = ctrl.planToggle(true, 0, list.size, { false }, Random(13))!!
        list = on.first.map { list[it] }.toMutableList()

        // Remove whichever slot currently holds "B".
        val bIdx = list.indexOf("B")
        list.removeAt(bIdx)
        ctrl.onItemsRemoved(bIdx, bIdx + 1)

        // Move last item to index 1 (as Drag-and-Drop does, with target=1 after removal -> add at 1).
        val lastIdx = list.lastIndex
        val movedItem = list.removeAt(lastIdx)
        list.add(1, movedItem)
        ctrl.onItemsMoved(lastIdx, lastIdx + 1, 1)

        val off = ctrl.planToggle(false, 0, list.size, { false })!!
        val restored = off.first.map { list[it] }
        assertEquals(listOf("A#0", "A#2", "C", "D"), restored)
        assertEquals(restored[off.second], list[0])
    }
}
