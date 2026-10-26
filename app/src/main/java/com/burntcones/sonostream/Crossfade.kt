package com.burntcones.sonostream

import java.io.Closeable
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Crossfade, done by Aux itself (v2.3.25). Sonos can only crossfade inside its
 * own queue, and Aux hands it one URI at a time, so in crossfade mode Aux
 * decodes the queue and streams one continuous WAV with the joins blended.
 * Everything here is pure (no MediaCodec), so it runs in JVM unit tests;
 * AudioProcessor supplies the decoder ([PcmSource]) and the output.
 *
 * Why at all: three of the cafe mixes end mid-song at exactly 60:00 (cut that
 * way at the source), and the hard switch to the next mix sounded like a skip.
 */

/** Decoded audio, read block by block: interleaved float samples in -1..1. */
interface PcmSource : Closeable {
    val sampleRate: Int
    val channels: Int
    /** The next block, or null at the end. */
    fun read(): FloatArray?
}

/**
 * Blends consecutive tracks with an equal-power crossfade of [fadeFrames].
 *
 * The newest [fadeFrames] of output are held back: when a track ends, that
 * held stretch becomes the tail the next track fades in over. Each join
 * therefore shortens the stream by one fade. Output goes to [emit] in blocks
 * whose sizes don't matter; the result is independent of input block sizes.
 */
class Crossfader(fadeFrames: Int, private val channels: Int, private val emit: (FloatArray) -> Unit) {
    private val cap = fadeFrames.coerceAtLeast(1) * channels
    private val ring = FloatArray(cap)
    private var ringStart = 0
    private var ringCount = 0
    private var tail: FloatArray? = null
    private var tailPos = 0

    /** Output frames handed to [emit] so far. */
    var emittedFrames = 0L
        private set

    fun write(block: FloatArray) {
        if (block.isEmpty()) return
        val x = block.copyOf()
        val t = tail
        if (t != null) {
            val tailFrames = t.size / channels
            val n = minOf(x.size, t.size - tailPos)
            for (i in 0 until n) {
                val a = ((tailPos + i) / channels + 0.5) / tailFrames * PI / 2
                x[i] = (x[i] * sin(a) + t[tailPos + i] * cos(a)).toFloat()
            }
            tailPos += n
            if (tailPos >= t.size) tail = null
        }
        push(x)
    }

    /** The current track has ended. Returns the output frame at which the next
     *  track begins: where the fade starts. */
    fun endTrack(): Long {
        flushTail()
        tail = drain().takeIf { it.isNotEmpty() }
        tailPos = 0
        return emittedFrames
    }

    /** No more tracks: let the held audio out as it is. */
    fun finish() {
        flushTail()
        val rest = drain()
        if (rest.isNotEmpty()) {
            emit(rest)
            emittedFrames += rest.size / channels
        }
    }

    /** A track shorter than the fade ended while the one before was still
     *  fading out: that tail carries on, still fading, after it. */
    private fun flushTail() {
        val t = tail ?: return
        tail = null
        if (tailPos >= t.size) return
        val tailFrames = t.size / channels
        val rest = FloatArray(t.size - tailPos) { i ->
            val a = ((tailPos + i) / channels + 0.5) / tailFrames * PI / 2
            (t[tailPos + i] * cos(a)).toFloat()
        }
        push(rest)
    }

    private fun push(x: FloatArray) {
        val overflow = ringCount + x.size - cap
        if (overflow <= 0) {
            for (v in x) append(v)
            return
        }
        val out = FloatArray(overflow)
        val fromRing = minOf(overflow, ringCount)
        for (i in 0 until fromRing) out[i] = ring[(ringStart + i) % cap]
        ringStart = (ringStart + fromRing) % cap
        ringCount -= fromRing
        val fromX = overflow - fromRing
        System.arraycopy(x, 0, out, fromRing, fromX)
        for (i in fromX until x.size) append(x[i])
        emit(out)
        emittedFrames += out.size / channels
    }

    private fun append(v: Float) {
        ring[(ringStart + ringCount) % cap] = v
        ringCount++
    }

    private fun drain(): FloatArray {
        val out = FloatArray(ringCount) { ring[(ringStart + it) % cap] }
        ringStart = 0
        ringCount = 0
        return out
    }
}

/**
 * Where each track sits in one continuous mix stream, so Sonos's position
 * (seconds since the stream began) can be turned back into "which track, how
 * far in" for the screen and for resuming. Recorded by the stream generator;
 * several connections may replay the same stream, so a join is kept only the
 * first time, and only in order.
 */
class TrackTimeline {
    private data class Entry(val queueIndex: Int, val startSec: Double, val offsetSec: Double)

    private val entries = ArrayList<Entry>()

    fun record(ordinal: Int, queueIndex: Int, startSec: Double, offsetSec: Double) = synchronized(this) {
        if (ordinal == entries.size) entries.add(Entry(queueIndex, startSec, offsetSec))
    }

    /** (queue index, seconds into that track) at [streamSec], or null when nothing has played yet. */
    fun locate(streamSec: Double): Pair<Int, Double>? = synchronized(this) {
        val e = entries.lastOrNull { it.startSec <= streamSec } ?: entries.firstOrNull() ?: return null
        e.queueIndex to (maxOf(0.0, streamSec - e.startSec) + e.offsetSec)
    }
}

/** How a mix stream ended. */
sealed class MixEnd {
    object EndOfQueue : MixEnd() { override fun toString() = "EndOfQueue" }
    /** The track at [index] has a different sample rate or channel count. */
    data class FormatChange(val index: Int) : MixEnd()
    /** Crossfade was switched off; [index] is the track that would have come next. */
    data class Disabled(val index: Int) : MixEnd()
    /** The track at [index] could not be opened. */
    data class OpenFailed(val index: Int) : MixEnd()
}

/**
 * Play [files] from [startIndex] (the first one from [startOffsetUs]) as one
 * stream, crossfading [fadeSec] at every join and skipping consecutive copies
 * of the same file (PlaybackQueue.nextDistinctIndex). [onFormat] fires once,
 * before the first [write]. A write failure (the speaker hung up) propagates.
 */
fun runMix(
    files: List<String>,
    startIndex: Int,
    startOffsetUs: Long,
    fadeSec: Double,
    open: (index: Int, offsetUs: Long) -> PcmSource?,
    timeline: TrackTimeline,
    keepGoing: () -> Boolean,
    onFormat: (sampleRate: Int, channels: Int) -> Unit,
    write: (FloatArray) -> Unit,
): MixEnd {
    var index = startIndex
    var ordinal = 0
    var startFrame = 0L
    var format: Pair<Int, Int>? = null
    var fader: Crossfader? = null
    while (index in files.indices) {
        val src = open(index, if (ordinal == 0) startOffsetUs else 0L)
            ?: return MixEnd.OpenFailed(index).also { fader?.finish() }
        try {
            val f = format
            if (f == null) {
                format = src.sampleRate to src.channels
                onFormat(src.sampleRate, src.channels)
                fader = Crossfader((fadeSec * src.sampleRate).toInt(), src.channels, write)
            } else if (f != src.sampleRate to src.channels) {
                fader?.finish()
                return MixEnd.FormatChange(index)
            }
            val sr = src.sampleRate.toDouble()
            timeline.record(ordinal, index, startFrame / sr, if (ordinal == 0) startOffsetUs / 1e6 else 0.0)
            while (true) fader!!.write(src.read() ?: break)
        } finally {
            src.close()
        }
        startFrame = fader!!.endTrack()
        val next = PlaybackQueue.nextDistinctIndex(files, index)
        if (next >= files.size) break
        if (!keepGoing()) {
            fader.finish()
            return MixEnd.Disabled(next)
        }
        index = next
        ordinal++
    }
    fader?.finish()
    return MixEnd.EndOfQueue
}
