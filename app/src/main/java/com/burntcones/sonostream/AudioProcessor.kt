package com.burntcones.sonostream

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.util.Log
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Streaming audio processor: decodes audio, applies parametric EQ,
 * and streams WAV output on the fly. No temp files needed.
 */
object AudioProcessor {

    private const val TAG = "AudioProcessor"
    private const val MAX_LOG_ENTRIES = 200

    /** Visible diagnostics log — shown in debug panel. */
    private val logEntries = mutableListOf<String>()

    fun getLog(): List<String> = synchronized(logEntries) { logEntries.toList() }

    /** Public so other server components (e.g. ApiServer.serveAudio) can
     *  append to the same visible audio log. */
    fun log(msg: String) {
        Log.d(TAG, msg)
        synchronized(logEntries) {
            logEntries.add("[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] $msg")
            while (logEntries.size > MAX_LOG_ENTRIES) logEntries.removeAt(0)
        }
    }

    private fun logErr(msg: String, e: Exception? = null) {
        Log.e(TAG, msg, e)
        synchronized(logEntries) {
            logEntries.add("[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] ERROR: $msg${if (e != null) " — ${e.message}" else ""}")
            while (logEntries.size > MAX_LOG_ENTRIES) logEntries.removeAt(0)
        }
    }

    data class AudioInfo(
        val sampleRate: Int,
        val channels: Int,
        val durationUs: Long,
        val mime: String
    )

    /**
     * Probe an audio file's duration robustly. Tries MediaMetadataRetriever
     * first (authoritative for most formats), falls back to MediaFormat, and
     * finally to 0 if neither has the metadata.
     *
     * Returns microseconds.
     */
    private fun probeDurationUs(inputPath: String, format: MediaFormat): Long {
        // Primary: MediaMetadataRetriever. Returns milliseconds as a String.
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(inputPath)
            val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            if (ms != null && ms > 0) return ms * 1000L
        } catch (e: Exception) {
            Log.w(TAG, "MediaMetadataRetriever failed for $inputPath: ${e.message}")
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
        // Fallback: MediaFormat (may be 0 on some devices)
        return if (format.containsKey(MediaFormat.KEY_DURATION)) {
            format.getLong(MediaFormat.KEY_DURATION)
        } else 0L
    }

    /** Probe an audio file for its format info without decoding. */
    fun probe(inputPath: String): AudioInfo? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(inputPath)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    return AudioInfo(
                        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                        durationUs = probeDurationUs(inputPath, format),
                        mime = mime
                    )
                }
            }
            null
        } catch (e: Exception) {
            Log.e(TAG, "Probe failed: ${e.message}")
            null
        } finally {
            extractor.release()
        }
    }

    /** Estimate WAV file size from audio info. */
    fun estimateWavSize(info: AudioInfo): Long {
        val totalSamples = info.durationUs * info.sampleRate / 1_000_000L
        val dataSize = totalSamples * info.channels * 2  // 16-bit
        return 44 + dataSize  // WAV header + PCM data
    }

    /**
     * Stream-process audio: decode → EQ → WAV, writing directly to an OutputStream.
     * Starts producing output within milliseconds. Runs at 10-50x real-time.
     *
     * The EQ parameters are read LIVE from [liveEq] — changes made by the UI thread
     * are picked up on the next output buffer (~10ms). This means EQ adjustments
     * take effect within 2-5 seconds (Sonos network buffer drain time).
     *
     * @param inputPath   Source audio file
     * @param liveEq      Shared parametric EQ — read live for real-time parameter changes
     * @param output      Output stream (typically piped to HTTP response)
     * @param seekToUs    Seek to this position before processing (for Range requests)
     * @param skipBytes   Skip this many WAV data bytes from the start of output
     *                    (for Range requests — the header is only written if skipBytes == 0)
     */
    fun streamProcess(
        inputPath: String,
        liveEq: ParametricEQ,
        output: OutputStream,
        seekToUs: Long = 0,
        skipBytes: Long = 0
    ) {
        val fileName = java.io.File(inputPath).name
        log("Stream START: $fileName (seek=${seekToUs}us, skip=${skipBytes}b)")
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(inputPath)
            log("Extractor opened: ${extractor.trackCount} tracks")

            var audioTrackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val trackFormat = extractor.getTrackFormat(i)
                val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    format = trackFormat
                    break
                }
            }

            if (audioTrackIndex < 0 || format == null) {
                logErr("No audio track in $fileName")
                return
            }

            extractor.selectTrack(audioTrackIndex)

            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val mime = format.getString(MediaFormat.KEY_MIME)!!

            // Probe duration with MediaMetadataRetriever — more reliable than
            // MediaFormat.KEY_DURATION, which some devices return as 0 even for
            // files that clearly have duration metadata. That caused v2.2.0's
            // truncation to cut playback to zero samples (Bug 3 regression).
            val durationUs = probeDurationUs(inputPath, format)
            log("Format: $mime ${sampleRate}Hz ${channels}ch ${durationUs/1_000_000}s")

            // Informational WAV header dataSize for Sonos duration display.
            // NOT enforced by the write loop — we stream whatever MediaCodec
            // produces. With chunked transfer encoding (see ApiServer) there is
            // no Content-Length mismatch possible, so drift here is cosmetic.
            val totalSamples = durationUs * sampleRate / 1_000_000L
            val estimatedDataBytes = totalSamples * channels * 2L

            // Local EQ with correct sample rate — syncs from liveEq on version changes
            val streamEq = ParametricEQ(sampleRate)
            var lastEqVersion = liveEq.version
            syncEqParams(streamEq, liveEq)
            log("EQ: ${streamEq.getBandCount()} bands, bypass=${streamEq.bypass}")

            // Seek if needed
            if (seekToUs > 0) {
                extractor.seekTo(seekToUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }

            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()
            log("Codec started: $mime")

            // Write WAV header (only for full-file requests, not range sub-requests).
            if (skipBytes == 0L) {
                writeWavHeaderToStream(output, sampleRate, channels, estimatedDataBytes)
            }

            var bytesWritten = 0L        // data bytes written so far (excludes header)
            var bytesToSkip = skipBytes
            var inputDone = false
            var outputDone = false
            val bufInfo = MediaCodec.BufferInfo()

            // Stall detection: some MediaCodec implementations get stuck returning
            // TRY_AGAIN_LATER on both input and output after a bad frame. Bail out
            // rather than spinning forever and starving the HTTP client.
            var stallCount = 0
            val stallLimit = 500  // ~5s at 10ms per dequeue

            while (!outputDone) {
                var madeProgress = false

                // Feed input
                if (!inputDone) {
                    val idx = codec.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        madeProgress = true
                        val buf = codec.getInputBuffer(idx)!!
                        val read = extractor.readSampleData(buf, 0)
                        if (read < 0) {
                            codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(idx, 0, read, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                // Read output
                val outIdx = codec.dequeueOutputBuffer(bufInfo, 10_000)
                if (outIdx >= 0) {
                    madeProgress = true
                    if (bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        outputDone = true
                    }

                    if (bufInfo.size > 0) {
                        // Check for live EQ changes before processing this buffer
                        val currentVersion = liveEq.version
                        if (currentVersion != lastEqVersion) {
                            syncEqParams(streamEq, liveEq)
                            lastEqVersion = currentVersion
                            Log.d(TAG, "Live EQ updated (v$currentVersion) mid-stream")
                        }

                        val outBuf = codec.getOutputBuffer(outIdx)!!
                        outBuf.position(bufInfo.offset)
                        outBuf.limit(bufInfo.offset + bufInfo.size)

                        // Decode PCM16 → float
                        val shortBuf = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val numSamples = shortBuf.remaining()
                        val floats = FloatArray(numSamples)
                        for (i in 0 until numSamples) {
                            floats[i] = shortBuf.get() / 32768f
                        }

                        // Apply EQ
                        streamEq.process(floats, channels)

                        // Float → PCM16 bytes
                        val pcmBytes = ByteArray(numSamples * 2)
                        val pcmBuf = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
                        for (i in 0 until numSamples) {
                            pcmBuf.putShort((floats[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                        }

                        // Handle skip (for Range requests). NOTE: we write every
                        // decoded byte; no size-based truncation. With chunked
                        // HTTP encoding the server doesn't care about the length,
                        // and not truncating avoids the v2.2.0 regression that
                        // cut playback off at zero samples when durationUs was 0.
                        if (bytesToSkip > 0) {
                            if (bytesToSkip >= pcmBytes.size) {
                                bytesToSkip -= pcmBytes.size
                            } else {
                                val offset = bytesToSkip.toInt()
                                output.write(pcmBytes, offset, pcmBytes.size - offset)
                                bytesWritten += pcmBytes.size - offset
                                bytesToSkip = 0
                            }
                        } else {
                            output.write(pcmBytes)
                            bytesWritten += pcmBytes.size
                        }
                    }

                    codec.releaseOutputBuffer(outIdx, false)
                }

                // Stall guard — if nothing happened this iteration, count it and
                // abort if we exceed the limit (decoder got stuck).
                if (!madeProgress) {
                    stallCount++
                    if (stallCount >= stallLimit) {
                        logErr("Decoder stalled after ${stallCount * 10}ms, aborting loop")
                        break
                    }
                } else {
                    stallCount = 0
                }
            }

            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
            output.flush()
            log("Stream DONE: $fileName — ${bytesWritten}b written (est ${estimatedDataBytes}b)")
        } catch (e: IOException) {
            // Client disconnected (Sonos stopped reading) — normal
            log("Stream ended (client disconnected): ${e.message}")
        } catch (e: Exception) {
            logErr("Stream FAILED: $fileName", e)
        } finally {
            extractor.release()
        }
    }

    /**
     * Sync local stream EQ from the shared live EQ.
     * Copies band parameters and recomputes coefficients at the stream's sample rate.
     * Filter delay lines are reset (may cause a tiny click — inaudible in practice).
     */
    fun syncEqParams(streamEq: ParametricEQ, liveEq: ParametricEQ) {
        val params = liveEq.getBandsSnapshot()
        streamEq.bypass = liveEq.bypass
        // Rebuild bands with correct sample rate coefficients
        val currentBands = streamEq.getBands()
        // Update existing bands, add/remove as needed
        for (i in params.indices) {
            if (i < currentBands.size) {
                streamEq.updateBand(i, params[i])
            } else {
                streamEq.addBand(params[i])
            }
        }
        // Remove extra bands
        while (streamEq.getBandCount() > params.size) {
            streamEq.removeBand(streamEq.getBandCount() - 1)
        }
    }

    /**
     * Crossfade mode: play [files] from [startIndex] (the first one from
     * [startOffsetUs]) as ONE continuous WAV stream with the joins blended
     * (Crossfade.kt), the live EQ applied to the mix. Returns how the stream
     * ended, or null when the speaker hung up first (normal on pause/skip).
     *
     * The WAV header claims the largest size the format allows (~6.7 h at
     * 44.1 kHz stereo); the stream is chunked, so the claim only matters if
     * Sonos stops reading there, which the monitor then resumes from.
     */
    fun streamMix(
        files: List<String>,
        startIndex: Int,
        startOffsetUs: Long,
        fadeSec: Double,
        liveEq: ParametricEQ,
        timeline: TrackTimeline,
        keepGoing: () -> Boolean,
        output: OutputStream,
    ): MixEnd? {
        log("Mix START: ${files.getOrNull(startIndex)?.let { File(it).name }} (idx=$startIndex of ${files.size}, from ${startOffsetUs / 1_000_000}s, fade ${fadeSec}s)")
        var streamEq: ParametricEQ? = null
        var lastEqVersion = -1L
        var channels = 2
        var bytesWritten = 0L
        return try {
            val end = runMix(
                files = files, startIndex = startIndex, startOffsetUs = startOffsetUs, fadeSec = fadeSec,
                open = { i, offsetUs ->
                    MediaCodecSource.open(files[i], offsetUs)?.also { log("Mix: streaming ${File(files[i]).name} (idx=$i)") }
                },
                timeline = timeline,
                keepGoing = keepGoing,
                onFormat = { sr, ch ->
                    channels = ch
                    streamEq = ParametricEQ(sr).also { syncEqParams(it, liveEq) }
                    lastEqVersion = liveEq.version
                    writeWavHeaderToStream(output, sr, ch, 0xFFFFFFFFL - 44)
                },
                write = { block ->
                    val eq = streamEq!!
                    if (liveEq.version != lastEqVersion) {
                        syncEqParams(eq, liveEq)
                        lastEqVersion = liveEq.version
                    }
                    eq.process(block, channels)
                    val pcm = ByteArray(block.size * 2)
                    val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
                    for (v in block) buf.putShort((v.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                    output.write(pcm)
                    bytesWritten += pcm.size
                },
            )
            output.flush()
            log("Mix END: $end — ${bytesWritten}b written")
            end
        } catch (e: IOException) {
            log("Mix ended (speaker hung up) after ${bytesWritten}b: ${e.message}")
            null
        } catch (e: Exception) {
            logErr("Mix FAILED after ${bytesWritten}b", e)
            null
        }
    }

    private fun writeWavHeaderToStream(out: OutputStream, sampleRate: Int, channels: Int, dataSize: Long) {
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8

        // WAV size fields are unsigned 32-bit. Writing them as signed Int silently
        // overflows for files >2GB decoded. Clamp to 0xFFFFFFFF so we at least
        // emit a well-formed header (Sonos falls back to reading until EOF).
        val maxUInt32 = 0xFFFFFFFFL
        val riffChunkSize = minOf(36L + dataSize, maxUInt32)
        val dataChunkSize = minOf(dataSize, maxUInt32)

        val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)

        buf.put("RIFF".toByteArray())
        buf.putInt(riffChunkSize.toInt())  // bit pattern is correct for unsigned read
        buf.put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray())
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(byteRate)
        buf.putShort(blockAlign.toShort())
        buf.putShort(bitsPerSample.toShort())
        buf.put("data".toByteArray())
        buf.putInt(dataChunkSize.toInt())

        out.write(buf.array())
    }

    // ── Cache (kept for future background processing) ──────────────────

    fun clearCache(cacheDir: File) {
        val dir = File(cacheDir, "eq-cache")
        if (dir.exists()) {
            dir.listFiles()?.forEach { it.delete() }
        }
    }
}

/**
 * One file decoded with MediaCodec, read block by block as floats — the
 * crossfade stream's [PcmSource]. Same decode loop and stall guard as
 * [AudioProcessor.streamProcess], which is left untouched.
 * ponytail: the loop is duplicated rather than shared, to keep the proven EQ
 * path byte-for-byte as it was; fold the two together once crossfade has run
 * in the cafes for a while.
 */
class MediaCodecSource private constructor(
    private val extractor: MediaExtractor,
    private val codec: MediaCodec,
    override val sampleRate: Int,
    override val channels: Int,
    private val name: String,
) : PcmSource {
    private var inputDone = false
    private var outputDone = false
    private val info = MediaCodec.BufferInfo()

    override fun read(): FloatArray? {
        var stalls = 0
        while (!outputDone) {
            var progressed = false
            if (!inputDone) {
                val idx = codec.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    progressed = true
                    val read = extractor.readSampleData(codec.getInputBuffer(idx)!!, 0)
                    if (read < 0) {
                        codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(idx, 0, read, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIdx = codec.dequeueOutputBuffer(info, 10_000)
            if (outIdx >= 0) {
                progressed = true
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                var block: FloatArray? = null
                if (info.size > 0) {
                    val out = codec.getOutputBuffer(outIdx)!!
                    out.position(info.offset)
                    out.limit(info.offset + info.size)
                    val shorts = out.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    block = FloatArray(shorts.remaining()) { shorts.get() / 32768f }
                }
                codec.releaseOutputBuffer(outIdx, false)
                if (block != null) return block
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                progressed = true
            }
            if (progressed) stalls = 0
            else if (++stalls >= 500) { // ~5 s of nothing: a stuck decoder
                AudioProcessor.log("Mix: decoder stalled in $name — treating as the end of it")
                outputDone = true
            }
        }
        return null
    }

    override fun close() {
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
        try { extractor.release() } catch (_: Exception) {}
    }

    companion object {
        /** Open [path] from [offsetUs]; null (logged) when it can't be decoded. */
        fun open(path: String, offsetUs: Long): MediaCodecSource? {
            val extractor = MediaExtractor()
            return try {
                extractor.setDataSource(path)
                val track = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: throw IOException("no audio track")
                extractor.selectTrack(track)
                val format = extractor.getTrackFormat(track)
                if (offsetUs > 0) extractor.seekTo(offsetUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
                codec.configure(format, null, null, 0)
                codec.start()
                MediaCodecSource(
                    extractor, codec,
                    format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                    File(path).name,
                )
            } catch (e: Exception) {
                AudioProcessor.log("Mix: cannot open ${File(path).name} — ${e.message}")
                extractor.release()
                null
            }
        }
    }
}
