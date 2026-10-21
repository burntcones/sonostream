package com.burntcones.sonostream

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackQueueTest {
    @Test fun skipsConsecutiveDuplicateOfCurrent() {
        // [A,A,B] stopped on A@0 -> skip the duplicate A@1, land on B@2
        assertEquals(2, PlaybackQueue.nextDistinctIndex(listOf("A", "A", "B"), 0))
    }

    @Test fun advancesNormallyWhenNextIsDistinct() {
        assertEquals(1, PlaybackQueue.nextDistinctIndex(listOf("A", "B", "C"), 0))
    }

    @Test fun skipsMultipleConsecutiveDuplicates() {
        assertEquals(3, PlaybackQueue.nextDistinctIndex(listOf("A", "A", "A", "B"), 0))
    }

    @Test fun returnsSizeWhenRestAreAllDuplicates() {
        // nothing distinct left -> size (caller treats as end of queue)
        assertEquals(3, PlaybackQueue.nextDistinctIndex(listOf("A", "A", "A"), 0))
    }

    @Test fun pairedDuplicateQueueProgressesThenEnds() {
        // [A,A,B,B] (the IOI doubled-queue shape): A@0 -> B@2, then B@2 -> end(4)
        assertEquals(2, PlaybackQueue.nextDistinctIndex(listOf("A", "A", "B", "B"), 0))
        assertEquals(4, PlaybackQueue.nextDistinctIndex(listOf("A", "A", "B", "B"), 2))
    }

    @Test fun lastIndexReturnsEnd() {
        assertEquals(2, PlaybackQueue.nextDistinctIndex(listOf("A", "B"), 1))
    }

    @Test fun sameNameInAnotherFolderIsADuplicate() {
        // University Hall 2026-10-21: the tablet holds two copies of the lofi
        // folder, so each mix arrives twice under different paths and played
        // back-to-back — every hour-long mix heard twice in a row.
        val q = listOf("/BC LOFI/BC LOFI/GQ.mp3", "/BC LOFI/BC LOFI/BC LOFI/GQ.mp3", "/BC LOFI/BC LOFI/Half.mp3")
        assertEquals(2, PlaybackQueue.nextDistinctIndex(q, 0))
    }

    @Test fun differentNamesAreDistinctEvenInOneFolder() {
        assertEquals(1, PlaybackQueue.nextDistinctIndex(listOf("/x/T.mp3", "/x/U.mp3"), 0))
    }
}
