package com.burntcones.sonostream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class CrossfadeTest {
    private fun run(fadeFrames: Int, channels: Int, tracks: List<FloatArray>, blockSize: Int = Int.MAX_VALUE): Pair<FloatArray, List<Long>> {
        val out = ArrayList<Float>()
        val starts = ArrayList<Long>()
        val cf = Crossfader(fadeFrames, channels) { block -> block.forEach { out.add(it) } }
        for ((i, t) in tracks.withIndex()) {
            var k = 0
            while (k < t.size) {
                val n = minOf(blockSize, t.size - k)
                cf.write(t.copyOfRange(k, k + n))
                k += n
            }
            if (i < tracks.size - 1) starts.add(cf.endTrack())
        }
        cf.finish()
        return out.toFloatArray() to starts
    }

    private fun ones(n: Int, v: Float) = FloatArray(n) { v }

    @Test fun outgoingFadesOutWhileIncomingFadesIn_equalPower() {
        val (out, starts) = run(fadeFrames = 4, channels = 1, tracks = listOf(ones(8, 1f), ones(6, 2f)))
        assertEquals(8 + 6 - 4, out.size)
        for (k in 0 until 4) assertEquals(1f, out[k], 0f) // A alone
        for (k in 0 until 4) { // the overlap
            val a = (k + 0.5) / 4 * PI / 2
            assertEquals((1 * cos(a) + 2 * sin(a)).toFloat(), out[4 + k], 1e-6f)
        }
        for (k in 8 until 10) assertEquals(2f, out[k], 0f) // B alone
        assertEquals(listOf(4L), starts) // B begins where the fade begins
    }

    @Test fun stereoFramesFadeTogether() {
        // L and R of the same frame get the same gain
        val a = floatArrayOf(1f, -1f, 1f, -1f, 1f, -1f)
        val b = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f)
        val (out, _) = run(fadeFrames = 2, channels = 2, tracks = listOf(a, b))
        assertEquals(6 + 6 - 4, out.size)
        assertEquals(out[2], -out[3], 1e-6f)
        assertEquals(out[4], -out[5], 1e-6f)
    }

    @Test fun lengthLosesOneFadePerJoin() {
        val tracks = listOf(ones(50, 1f), ones(40, 1f), ones(30, 1f))
        val (out, starts) = run(fadeFrames = 5, channels = 1, tracks = tracks)
        assertEquals(50 + 40 + 30 - 5 * 2, out.size)
        assertEquals(listOf(45L, 80L), starts)
    }

    @Test fun blockSizeDoesNotChangeTheResult() {
        val a = FloatArray(37) { (it % 7) / 7f }
        val b = FloatArray(29) { -(it % 5) / 5f }
        val whole = run(6, 1, listOf(a, b)).first
        val small = run(6, 1, listOf(a, b), blockSize = 3).first
        assertArrayEquals(whole, small, 1e-6f)
    }

    @Test fun aTrackShorterThanTheFadeIsSurvived() {
        // A's tail is still fading when B (2 frames) ends; the rest of A's tail
        // carries on, and C fades in over what remains.
        val (out, _) = run(fadeFrames = 4, channels = 1, tracks = listOf(ones(8, 1f), ones(2, 1f), ones(8, 1f)))
        assertEquals(12, out.size)
    }

    @Test fun nothingWrittenEmitsNothing() {
        assertEquals(0, run(4, 1, listOf(FloatArray(0))).first.size)
    }
}

class TrackTimelineTest {
    @Test fun locatesTheTrackAndThePositionInsideIt() {
        val t = TrackTimeline()
        t.record(0, queueIndex = 5, startSec = 0.0, offsetSec = 120.0) // resumed 2 min into track 5
        t.record(1, queueIndex = 7, startSec = 3480.0, offsetSec = 0.0)
        assertEquals(5 to 130.0, t.locate(10.0))
        assertEquals(7 to 20.0, t.locate(3500.0))
        assertEquals(5 to 120.0, t.locate(-3.0))
    }

    @Test fun recordingTheSameJoinTwiceOrOutOfOrderIsIgnored() {
        val t = TrackTimeline()
        t.record(0, 1, 0.0, 0.0)
        t.record(0, 9, 0.0, 0.0) // a second connection replaying the same stream
        t.record(2, 9, 99.0, 0.0) // skipped one
        t.record(1, 2, 50.0, 0.0)
        assertEquals(1 to 10.0, t.locate(10.0))
        assertEquals(2 to 10.0, t.locate(60.0))
    }

    @Test fun emptyTimelineLocatesNothing() {
        assertNull(TrackTimeline().locate(5.0))
    }
}

class MixRunnerTest {
    private class FakeSource(override val sampleRate: Int, override val channels: Int, frames: Int, v: Float) : PcmSource {
        private var left: FloatArray? = FloatArray(frames * channels) { v }
        var closed = false
        override fun read(): FloatArray? = left.also { left = null }
        override fun close() { closed = true }
    }

    private fun mix(
        files: List<String>,
        open: (Int, Long) -> PcmSource?,
        keepGoing: () -> Boolean = { true },
        startIndex: Int = 0,
        startOffsetUs: Long = 0,
    ): Triple<MixEnd, Int, TrackTimeline> {
        val timeline = TrackTimeline()
        var frames = 0
        val end = runMix(
            files = files, startIndex = startIndex, startOffsetUs = startOffsetUs, fadeSec = 0.5,
            open = open, timeline = timeline, keepGoing = keepGoing,
            onFormat = { _, _ -> }, write = { frames += it.size },
        )
        return Triple(end, frames, timeline)
    }

    @Test fun playsTheQueueThroughToTheEnd_skippingSameNamedCopies() {
        val files = listOf("/a/X.mp3", "/a/b/X.mp3", "/a/Y.mp3")
        val opened = ArrayList<Int>()
        val (end, frames, timeline) = mix(files, { i, _ -> opened.add(i); FakeSource(10, 1, 100, 1f) })
        assertEquals(MixEnd.EndOfQueue, end)
        assertEquals(listOf(0, 2), opened) // the second copy of X is skipped
        assertEquals(100 + 100 - 5, frames) // 0.5 s fade at 10 Hz = 5 frames
        assertEquals(2 to 0.5, timeline.locate(10.0)) // Y starts at 9.5 s
    }

    @Test fun onlyTheFirstTrackStartsPartWay() {
        val offsets = ArrayList<Long>()
        val (_, _, timeline) = mix(listOf("/X.mp3", "/Y.mp3"), { _, off -> offsets.add(off); FakeSource(10, 1, 50, 1f) }, startOffsetUs = 30_000_000)
        assertEquals(listOf(30_000_000L, 0L), offsets)
        assertEquals(0 to 32.0, timeline.locate(2.0))
    }

    @Test fun aDifferentSampleRateEndsTheStreamAtThatTrack() {
        val (end, frames, _) = mix(listOf("/X.mp3", "/Y.mp3"), { i, _ -> FakeSource(if (i == 0) 10 else 20, 1, 50, 1f) })
        assertEquals(MixEnd.FormatChange(1), end)
        assertEquals(50, frames) // X plays out whole
    }

    @Test fun switchingCrossfadeOffEndsTheStreamAtTheNextJoin() {
        val (end, frames, _) = mix(listOf("/X.mp3", "/Y.mp3"), { _, _ -> FakeSource(10, 1, 50, 1f) }, keepGoing = { false })
        assertEquals(MixEnd.Disabled(1), end)
        assertEquals(50, frames)
    }

    @Test fun anUnreadableFileEndsTheStreamThere() {
        val (end, _, _) = mix(listOf("/X.mp3", "/Y.mp3"), { i, _ -> if (i == 0) FakeSource(10, 1, 50, 1f) else null })
        assertEquals(MixEnd.OpenFailed(1), end)
    }

    @Test fun everySourceIsClosed() {
        val made = ArrayList<FakeSource>()
        mix(listOf("/X.mp3", "/Y.mp3"), { _, _ -> FakeSource(10, 1, 50, 1f).also { made.add(it) } })
        assertEquals(listOf(true, true), made.map { it.closed })
    }
}
