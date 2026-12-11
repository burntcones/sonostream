package com.burntcones.sonostream

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Environment
import android.provider.MediaStore
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.*

class ApiServer(
    private val context: Context,
    port: Int
) : NanoHTTPD("0.0.0.0", port) {

    private val audioExtensions = setOf("mp3", "flac", "wav", "ogg", "m4a", "aac", "wma", "aiff")

    /** Shared parametric EQ instance — applies to all audio output. */
    val eq = ParametricEQ()

    /** Track which file is currently being processed (for UI feedback). */
    @Volatile var processingFile: String? = null
        private set

    // ── Server-side playback queue + auto-advance monitor ───────────────
    // Rationale: the WebView's JS polling loop (which previously drove auto-
    // advance) is paused/throttled by Android when the screen is off or the
    // app is backgrounded — causing long stretches of silence between tracks
    // (CLAUDE.md bug "stops randomly"). By tracking the queue and monitoring
    // Sonos transport state from Kotlin, auto-advance runs under the service's
    // wake lock regardless of UI state.
    @Volatile private var queueFiles: List<String> = emptyList()
    @Volatile private var queueIndex: Int = 0
    @Volatile private var queueSpeakerName: String = ""
    @Volatile private var queueSpeakerUuid: String = ""

    /** The queue's speaker, found by UUID so a group rename can't lose it. */
    private fun queueSpeaker(): SonosSpeaker? =
        SpeakerGroups.find(SonosManager.speakers, queueSpeakerUuid, queueSpeakerName)
    @Volatile private var lastMonitoredState: String = ""
    // Last state that wasn't UNKNOWN — outage polls return UNKNOWN and must not
    // erase what the speaker was doing before it went dark (auto-resume gate).
    @Volatile private var lastRealTransportState: String = ""
    @Volatile private var foreignSessionActive: Boolean = false

    // ── Crossfade mode (v2.3.25) ─────────────────────────────────────────
    // Off: Sonos gets one /audio/ URI per track, as always. On: Sonos gets one
    // continuous /mix/ stream Aux decodes and blends itself (Crossfade.kt);
    // the queue position comes from mapping Sonos's stream position back onto
    // the tracks (TrackTimeline). Every recovery restarts the stream at the
    // track and second the speaker had reached — never "advance", which in a
    // continuous stream would skip ahead mid-track.
    private val settings = context.getSharedPreferences("aux_settings", Context.MODE_PRIVATE)
    // On unless staff switched it off on this tablet (owner's call, 2026-10-26: all outlets at once).
    @Volatile private var crossfadeOn: Boolean = settings.getBoolean("crossfade", true)
    private val CROSSFADE_SEC = 8.0

    private class MixSession(val token: String, val files: List<String>, val startIndex: Int, val startOffsetSec: Int) {
        val timeline = TrackTimeline()
        /** How the stream ended, once a connection's generator ran to its end
         *  (a speaker hanging up leaves it null). */
        @Volatile var end: MixEnd? = null
    }
    @Volatile private var mix: MixSession? = null
    /** Last (queue index, seconds in) the speaker was heard at in the mix. */
    @Volatile private var mixPlayhead: Pair<Int, Int>? = null
    private val durationSecCache = java.util.concurrent.ConcurrentHashMap<String, Int>()
    @Volatile private var monitorRunning: Boolean = true
    private var monitorThread: Thread? = null

    // Audio-activity tracking for zombie-PLAYING detection on tracks where
    // Sonos's GetPositionInfo returns position=0 (common for the long lofi
    // mixes — the v2.3.7 position-stagnation check is gated on pos>0 and
    // therefore never fires for these). Tracks bytes-flowing-to-Sonos and
    // the type of the last /audio close, so the monitor can distinguish
    // "Sonos is normally buffer-draining a COMPLETE track" from "Sonos
    // dropped the connection and is now zombied in PLAYING state".
    @Volatile private var lastAudioActivityMs: Long = 0L
    @Volatile private var lastPrematureCloseMs: Long = 0L
    @Volatile private var lastCompleteCloseMs: Long = 0L
    @Volatile private var zombieAdvanceFiredForCloseMs: Long = 0L
    // v2.3.12 diagnostics: when the most recent /audio GET started. If this is
    // newer than every close, at least one audio stream is open. Combined with
    // lastAudioActivityMs (last byte read) this lets the monitor heartbeat
    // distinguish "Sonos holding an idle TCP stream open while PLAYING"
    // (suspected silent-zombie — falls through all 3 recovery paths because no
    // close/STOPPED/pos>0 fires) from a healthy stream still pulling bytes.
    @Volatile private var lastAudioGetMs: Long = 0L
    @Volatile private var lastHeartbeatMs: Long = 0L
    // v2.3.16: persist a "process alive" timestamp every ~10s so a relaunched
    // process can log how long it was gone (the silence gap from an OS kill).
    @Volatile private var lastAliveWriteMs: Long = 0L
    @Volatile private var lastNetCheckMs: Long = 0L
    private val NET_CHECK_INTERVAL_MS = 15_000L   // cheap check; don't scan-storm on a flapping AP
    @Volatile private var lastEmptyRescanMs: Long = 0L
    private val EMPTY_RESCAN_INTERVAL_MS = 120_000L
    @Volatile private var lastUnreachableRescanMs: Long = 0L
    private val UNREACHABLE_RESCAN_INTERVAL_MS = 120_000L

    init {
        LocalPlayer.init(context)
        LocalPlayer.liveEq = eq
        eq.load(context)
        startPlaybackMonitor()
    }

    private fun startPlaybackMonitor() {
        if (monitorThread?.isAlive == true) return
        monitorRunning = true
        monitorThread = Thread({
            while (monitorRunning && !Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(3000)
                    recordAlive()
                    checkNetworkChanged()
                    checkNoUsableSpeakers()
                    checkSpeakerUnreachable()
                    checkGroupIntact()
                    checkPlaybackForAutoAdvance()
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    android.util.Log.w("PlaybackMonitor", "loop error: ${e.message}")
                }
            }
        }, "PlaybackMonitor").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Re-discover when the tablet's WiFi address stops matching the one
     * discovery ran on.
     *
     * Discovery previously only ran on app launch or a manual Rescan, so a
     * tablet that moved networks stayed pointed at unreachable speaker IPs
     * forever — BC Paragon sat that way for 10.4 h with every control dead
     * while audio (from another source) kept playing. Runs BEFORE the
     * queue guard in the monitor loop so it also recovers while idle.
     */
    private fun checkNetworkChanged() {
        val now = System.currentTimeMillis()
        if (now - lastNetCheckMs < NET_CHECK_INTERVAL_MS) return
        lastNetCheckMs = now
        val currentIp = try { getLocalIp() } catch (_: Exception) { return }
        val discoveryIp = SonosManager.lastDiscoveryIp
        if (!Diagnostics.shouldRediscover(currentIp, discoveryIp)) return
        AudioProcessor.log("Network changed: tablet is now $currentIp but speakers were discovered on $discoveryIp — re-discovering")
        try {
            SonosManager.discover(context)
            AudioProcessor.log("Network changed: re-discovery found ${SonosManager.speakers.size} speaker(s)")
            // The audio URL Sonos is holding embeds the OLD tablet IP — its
            // stream is dead or dying even though discovery is fixed. Restart
            // the current track so the fix actually produces music (2026-08-03:
            // the watcher healed discovery in 7 s, yet Paragon stayed silent
            // for an hour because nothing re-issued playback).
            autoResumeCurrentTrack("network change")
        } catch (e: Exception) {
            AudioProcessor.log("Network changed: re-discovery failed — ${e.message}")
        }
    }

    /**
     * Detect a speaker whose cached IP has gone stale while the tablet's own
     * address stayed put — the [checkNetworkChanged] blind spot. BC Paragon
     * 2026-08-03: the venue's DHCP re-addressed the SPEAKER (.115 → .114)
     * minutes after the tablet; every SOAP call failed for 2.4 h and staff
     * taps died with "Failed to connect" until an app restart re-discovered.
     * Sustained failure while a queue is active IS the re-discovery signal.
     */
    private fun checkSpeakerUnreachable() {
        val files = queueFiles
        val speakerName = queueSpeakerName
        if (files.isEmpty() || speakerName.isEmpty()) return
        val sp = queueSpeaker() ?: return
        if (!Diagnostics.speakerUnreachableTooLong(SonosManager.lastOkAgeMs(sp.uuid), queueActive = true)) return
        val now = System.currentTimeMillis()
        if (now - lastUnreachableRescanMs < UNREACHABLE_RESCAN_INTERVAL_MS) return
        lastUnreachableRescanMs = now
        AudioProcessor.log("Monitor: ${sp.name} unanswering at ${sp.ip} for 90s+ — re-discovering (speaker may have a new IP)")
        try {
            SonosManager.discover(context)
            val fresh = queueSpeaker()
            AudioProcessor.log("Monitor: unreachable re-discovery found ${SonosManager.speakers.size} speaker(s)" +
                (fresh?.let { " — ${it.name} now at ${it.ip}" } ?: ""))
            autoResumeCurrentTrack("speaker unreachable")
        } catch (e: Exception) {
            AudioProcessor.log("Monitor: unreachable re-discovery failed — ${e.message}")
        }
    }

    /** The speakers the current queue should be playing on together (set at
     *  play time). Empty or one speaker = nothing to keep together. */
    @Volatile private var wantedGroup: List<SonosSpeaker> = emptyList()
    @Volatile private var lastGroupCheckMs: Long = 0L
    private val GROUP_CHECK_INTERVAL_MS = 60_000L
    private val GROUP_JOIN_RETRY_MS = 5 * 60_000L
    private val groupGoneLogged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val groupJoinRetryAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Put a speaker that fell out of the group back in, without anyone touching
     * the tablet. IOI, 2026-12-11: a power cut dropped "IOI 2" out of its
     * group; it came back as a separate room and stayed silent until someone
     * noticed. Once a minute while music is queued, read the coordinator's
     * group and re-join any wanted speaker that's missing and answering again.
     */
    private fun checkGroupIntact() {
        val wanted = wantedGroup
        if (wanted.size < 2 || queueFiles.isEmpty() || foreignSessionActive) return
        val now = System.currentTimeMillis()
        if (now - lastGroupCheckMs < GROUP_CHECK_INTERVAL_MS) return
        lastGroupCheckMs = now
        val coord = queueSpeaker() ?: return
        val current = SonosManager.currentGroupMembers(coord) ?: return
        for (member in SpeakerGroups.missing(wanted, current)) {
            // ponytail: retries the IP from the last discovery; a member that
            // comes back on a NEW IP rejoins on the next play (which regroups).
            if (!SonosManager.isReachable(member)) {
                if (groupGoneLogged.add(member.uuid)) AudioProcessor.log("Monitor: ${member.name} left the group — will re-join it when it's back")
                continue
            }
            if (now < (groupJoinRetryAt[member.uuid] ?: 0L)) continue
            if (SonosManager.joinUnit(member, coord)) {
                groupGoneLogged.remove(member.uuid)
                groupJoinRetryAt.remove(member.uuid)
                AudioProcessor.log("Monitor: re-joined ${member.name} to ${coord.name}")
            } else {
                groupJoinRetryAt[member.uuid] = now + GROUP_JOIN_RETRY_MS
            }
        }
    }

    /** After a recovery re-discovery, restart the queue's current track. An
     *  active queue is standing intent to play — the interruption came from
     *  infrastructure, not the user (a user Stop clears the queue). No-op when
     *  the queue's speaker wasn't found by the re-discovery. */
    private fun autoResumeCurrentTrack(reason: String) {
        // Only when the speaker was actually PLAYING before the outage. A
        // queue plus PAUSED/STOPPED is "staff stopped for now" — v2.3.21
        // resumed on queue alone and started music overnight in a closed shop
        // (BC USQ) when DHCP churn fired the recovery path.
        if (!Diagnostics.shouldAutoResume(lastRealTransportState)) {
            AudioProcessor.log("Monitor: skipping auto-resume after $reason — last real state was '$lastRealTransportState', not PLAYING")
            return
        }
        if (foreignSessionActive) return
        val files = queueFiles
        val sp = queueSpeaker() ?: return
        val current = files.getOrNull(queueIndex) ?: return
        val state = SonosManager.getTransportInfo(sp)
        val speakerUri = SonosManager.getPositionInfo(sp).optString("uri", "")
        val m = mix
        if (Diagnostics.alreadyPlaying(state, speakerUri, if (m != null) mixUri(m) else audioUriFor(current))) {
            AudioProcessor.log("Monitor: ${sp.name} still playing ${File(current).name} after $reason — not restarting")
            return
        }
        AudioProcessor.log("Monitor: auto-resume after $reason -> ${File(current).name} on ${sp.name}@${sp.ip}")
        if (m != null) {
            val (idx, sec) = mixPlayhead ?: (queueIndex to 0)
            startMix(sp, idx, sec, "auto-resume after $reason")
        } else {
            playTrackOnSonos(current, sp)
        }
    }

    private fun mixUri(m: MixSession) = "http://${getLocalIp()}:$listeningPort/mix/${m.token}.wav"

    /** Start (or restart) the crossfade stream on [sp] at queue [index], [offsetSec] in. */
    private fun startMix(sp: SonosSpeaker, index: Int, offsetSec: Int, reason: String): Boolean {
        val files = queueFiles
        val file = files.getOrNull(index) ?: return false
        val m = MixSession(java.util.UUID.randomUUID().toString().take(8), files, index, offsetSec)
        mix = m
        queueIndex = index
        mixPlayhead = index to offsetSec
        resetMixWatch()
        AudioProcessor.log("Mix: $reason -> ${File(file).name} from ${offsetSec}s")
        val ok = SonosManager.playUri(sp, mixUri(m), "Aux")
        lastMonitoredState = "TRANSITIONING"
        return ok
    }

    private fun resetMixWatch() {
        lastPositionSec = -1
        lastPositionChangeAtMs = 0L
    }

    /** Display length of a track (MediaStore-style estimate is fine for a progress bar). */
    private fun trackDurationSec(file: String?): Int {
        if (file == null) return 0
        return durationSecCache.getOrPut(file) {
            try {
                val mmr = android.media.MediaMetadataRetriever()
                try {
                    mmr.setDataSource(file)
                    ((mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000).toInt()
                } finally { mmr.release() }
            } catch (_: Exception) { 0 }
        }
    }

    private fun secToTimeStr(sec: Int): String = "%d:%02d:%02d".format(sec / 3600, (sec % 3600) / 60, sec % 60)

    /**
     * Keep re-discovering while the app holds no usable Sonos speaker.
     *
     * Discovery can legitimately end empty: SSDP is a 4 s lottery, and when the
     * only unit that answers is a stereo pair's bonded satellite we now refuse
     * to adopt it (it 1023s every transport command — BC Paragon 2026-08-03).
     * Without this retry, "empty" would stay empty until a human taps Rescan.
     * At a site with no Sonos at all this costs one SSDP scan every ~2 min,
     * which is a few UDP packets — acceptable.
     */
    private fun checkNoUsableSpeakers() {
        if (SonosManager.speakers.isNotEmpty()) return
        val now = System.currentTimeMillis()
        if (now - lastEmptyRescanMs < EMPTY_RESCAN_INTERVAL_MS) return
        lastEmptyRescanMs = now
        try {
            val n = SonosManager.discover(context).size
            if (n > 0) AudioProcessor.log("Monitor: re-discovery after empty speaker list found $n speaker(s)")
        } catch (e: Exception) {
            AudioProcessor.log("Monitor: empty-list re-discovery failed — ${e.message}")
        }
    }

    /** Record that this process is alive (throttled to ~10s). Read back by
     *  StreamerService on the next launch to compute the restart downtime. */
    private fun recordAlive() {
        val now = System.currentTimeMillis()
        if (now - lastAliveWriteMs < 10_000L) return
        lastAliveWriteMs = now
        try {
            context.getSharedPreferences(Diagnostics.PREFS, Context.MODE_PRIVATE)
                .edit().putLong(Diagnostics.KEY_LAST_ALIVE, now).apply()
        } catch (_: Exception) { /* best-effort */ }
    }

    // Position-stagnation tracking: detect "Sonos reports PLAYING but the
    // position is frozen" — zombie-PLAYING state where no UPnP transition
    // fires even though sound has stopped.
    @Volatile private var lastPositionSec: Int = -1
    @Volatile private var lastPositionChangeAtMs: Long = 0L
    private val STAGNATION_THRESHOLD_MS = 30_000L

    private fun checkPlaybackForAutoAdvance() {
        val files = queueFiles
        val speaker = queueSpeakerName
        if (files.isEmpty() || speaker.isEmpty()) return
        val sp = queueSpeaker() ?: return

        val state = SonosManager.getTransportInfo(sp)
        val prev = lastMonitoredState
        lastMonitoredState = state
        if (state != "UNKNOWN") lastRealTransportState = state

        val now = System.currentTimeMillis()
        val pos = SonosManager.getPositionInfo(sp)

        // ── Foreign-session stand-down ────────────────────────────────
        // Sonos is playing something we didn't serve (Spotify Connect, the
        // Sonos app, an alarm). None of the recovery/advance logic below may
        // run — it would yank the speaker away mid-song. Queue stays parked;
        // we resume normal duty when our own stream is back.
        val uri = pos.optString("uri", "")
        if (Diagnostics.isForeignUri(uri)) {
            if (!foreignSessionActive) {
                foreignSessionActive = true
                AudioProcessor.log("Monitor: foreign stream on ${sp.name} (${uri.take(60)}) — standing down")
            }
            lastPositionSec = -1
            lastPositionChangeAtMs = 0L
            return
        }
        if (foreignSessionActive) {
            foreignSessionActive = false
            AudioProcessor.log("Monitor: foreign stream ended — resuming monitor duty")
        }
        val posSec = timeStrToSec(pos.optString("position", "0:00:00"))
        val durSec = timeStrToSec(pos.optString("duration", "0:00:00"))

        val m = mix
        if (m != null && uri.contains("/mix/${m.token}")) {
            checkMix(m, sp, state, prev, posSec, now)
            return
        }

        // ── Health heartbeat (v2.3.12 diagnostic, no recovery) ────────
        // Once per 60s while a queue is active, snapshot the signals that
        // would expose a silent-zombie (Sonos says PLAYING but no sound). The
        // tell is activityAge climbing without bound while state stays PLAYING
        // and a stream is open — none of the 3 recovery paths catch that, so
        // we need it in the dump before deciding whether/how to recover.
        // streamOpen = the last /audio GET is newer than the last close.
        if (now - lastHeartbeatMs >= 60_000L) {
            lastHeartbeatMs = now
            val lastClose = maxOf(lastPrematureCloseMs, lastCompleteCloseMs)
            val streamOpen = lastAudioGetMs > lastClose
            val activityAge = if (lastAudioActivityMs > 0L) "${(now - lastAudioActivityMs) / 1000}s" else "never"
            val closeAge = if (lastClose > 0L) "${(now - lastClose) / 1000}s" else "never"
            val closeType = when {
                lastCompleteCloseMs > lastPrematureCloseMs -> "COMPLETE"
                lastPrematureCloseMs > 0L -> "PREMATURE"
                else -> "none"
            }
            AudioProcessor.log("Monitor heartbeat: state=$state pos=${posSec}s/${durSec}s idx=${queueIndex}/${files.size} streamOpen=$streamOpen activityAge=$activityAge lastClose=$closeType@$closeAge")
        }

        // ── Position-stagnation path ──────────────────────────────────
        // State is PLAYING but position hasn't advanced in >30s → Sonos is
        // stuck (buffer drained, audio pipeline glitch, track finished
        // without a STOPPED transition). Skip the check when position is 0,
        // which Sonos returns for very long tracks where it can't compute
        // position.
        if (state == "PLAYING" && posSec > 0) {
            if (posSec != lastPositionSec) {
                lastPositionSec = posSec
                lastPositionChangeAtMs = now
            } else if (lastPositionChangeAtMs > 0 && (now - lastPositionChangeAtMs) > STAGNATION_THRESHOLD_MS) {
                val currentFile = files.getOrNull(queueIndex)
                if (currentFile != null) {
                    val atEnd = durSec > 0 && posSec >= durSec - 10
                    AudioProcessor.log("Monitor: PLAYING but position frozen at ${posSec}s/${durSec}s for >30s (atEnd=$atEnd) — advancing")
                    lastPositionSec = -1
                    lastPositionChangeAtMs = 0L
                    autoAdvanceToNext(files, sp)
                    return
                }
            }
        } else {
            lastPositionSec = -1
            lastPositionChangeAtMs = 0L
        }

        // ── Post-PREMATURE_CLOSE zombie path ──────────────────────────
        // For tracks where Sonos returns position=0 (long lofi mixes etc),
        // the v2.3.7 position-stagnation check is gated and won't fire.
        // Use audio-data-flow as an alternate signal: if the last /audio
        // close was PREMATURE_CLOSE and Sonos is still claiming PLAYING
        // with no state transition 60+ seconds later, it's the zombie
        // case the staff describes ("playback stopped, opening the app
        // resumes it"). Skip if last close was COMPLETE — long buffer
        // drains are normal there and last for the entire track length.
        //
        // v2.3.11 guard: only a zombie if NO /audio stream has delivered
        // bytes since that PREMATURE_CLOSE. Sonos fires several short
        // PREMATURE_CLOSEs while probing a fresh URI before settling into
        // one long ranged stream that runs for minutes. Without this guard
        // the check fired ~60s into that healthy ranged stream, advanced,
        // which force-closed the stream (logging another PREMATURE_CLOSE)
        // and armed the next false positive — a self-sustaining ~60s
        // cascade that chewed through IOI's whole 30-track queue (the dump
        // showed 46MB delivered in the 62s right before each "zombie"
        // advance, proving the stream was alive). lastAudioActivityMs is
        // bumped on every byte read, so newer-than-close == live stream.
        val streamActiveSinceClose = lastAudioActivityMs > lastPrematureCloseMs
        if (state == "PLAYING" && lastPrematureCloseMs > 0L &&
            lastPrematureCloseMs > lastCompleteCloseMs &&
            lastPrematureCloseMs != zombieAdvanceFiredForCloseMs &&
            !streamActiveSinceClose) {
            val sinceClose = now - lastPrematureCloseMs
            if (sinceClose in 60_000L..180_000L) {
                val currentFile = files.getOrNull(queueIndex)
                if (currentFile != null) {
                    AudioProcessor.log("Monitor: state=PLAYING ${sinceClose / 1000}s after PREMATURE_CLOSE, no stream activity since — treating as zombie, advancing")
                    zombieAdvanceFiredForCloseMs = lastPrematureCloseMs
                    autoAdvanceToNext(files, sp)
                    return
                }
            }
        }

        // ── PLAYING → STOPPED transition path ─────────────────────────
        if (prev != "PLAYING" || state != "STOPPED") return

        val naturalEnd = durSec > 0 && posSec >= durSec - 5
        // v2.3.11: also log the TrackURI Sonos *thinks* it was playing.
        // If this diverges from `currentFile`, we've hit a coordinator-shift
        // case where SOAP went to one speaker but playback is owned by the
        // other one in the group — drives hypothesis H2 from the v2.3.10
        // root-cause investigation.
        val sonosTrackUri = pos.optString("uri", "")
        val expectedFileName = files.getOrNull(queueIndex)?.let { File(it).name } ?: "?"
        AudioProcessor.log("Monitor: state PLAYING->STOPPED, pos=${posSec}s dur=${durSec}s naturalEnd=$naturalEnd expected=$expectedFileName sonosUri=${sonosTrackUri.take(120)}")

        val currentFile = files.getOrNull(queueIndex) ?: return

        // Always advance on PLAYING→STOPPED, whether natural end or an
        // unexpected mid-track drop. Previous versions retried the same
        // track on unexpected stops, but the "retry" caused Sonos to
        // restart the URI from byte 0 (Sonos doesn't preserve position on
        // fresh SetAVTransportURI), which on long files turned into a
        // first-10-minutes-on-repeat loop when Sonos kept dropping the
        // stream every ~10 min. Advancing keeps the queue moving through
        // distinct tracks instead of looping one.
        AudioProcessor.log(
            if (naturalEnd) "Monitor: natural end of ${File(currentFile).name} — advancing"
            else "Monitor: unexpected stop for ${File(currentFile).name} — advancing"
        )
        autoAdvanceToNext(files, sp)
    }

    /**
     * The monitor's crossfade branch. Sonos sees one long track, so the queue
     * position comes from the stream position, and every failure restarts the
     * stream where the speaker had got to (the same three failure signals as
     * single-track mode: STOPPED, frozen position, silent drop after a close).
     */
    private fun checkMix(m: MixSession, sp: SonosSpeaker, state: String, prev: String, posSec: Int, now: Long) {
        val files = m.files
        // Only a playing/paused poll knows where we are: a STOPPED one reads 0.
        if (state == "PLAYING" || state == "PAUSED_PLAYBACK") {
            val (idx, inSec) = m.timeline.locate(posSec.toDouble())?.let { it.first to it.second.toInt() }
                ?: (m.startIndex to m.startOffsetSec)
            mixPlayhead = idx to inSec
            if (idx != queueIndex) {
                queueIndex = idx
                AudioProcessor.log("Mix: now playing ${File(files[idx]).name} (idx=$idx)")
            }
        }
        val (idx, inSec) = mixPlayhead ?: (m.startIndex to m.startOffsetSec)

        if (now - lastHeartbeatMs >= 60_000L) {
            lastHeartbeatMs = now
            val streamOpen = lastAudioGetMs > maxOf(lastPrematureCloseMs, lastCompleteCloseMs)
            val activityAge = if (lastAudioActivityMs > 0L) "${(now - lastAudioActivityMs) / 1000}s" else "never"
            AudioProcessor.log("Monitor heartbeat (mix): state=$state stream=${posSec}s track=$idx@${inSec}s/${trackDurationSec(files.getOrNull(idx))}s idx=$idx/${files.size} streamOpen=$streamOpen activityAge=$activityAge")
        }

        if (state == "PLAYING" && posSec > 0) {
            if (posSec != lastPositionSec) {
                lastPositionSec = posSec
                lastPositionChangeAtMs = now
            } else if (lastPositionChangeAtMs > 0 && now - lastPositionChangeAtMs > STAGNATION_THRESHOLD_MS) {
                AudioProcessor.log("Monitor: mix position frozen at ${posSec}s for >30s")
                startMix(sp, idx, inSec, "restart after freeze")
                return
            }
        } else {
            resetMixWatch()
        }

        if (state == "PLAYING" && lastPrematureCloseMs > 0L &&
            lastPrematureCloseMs > lastCompleteCloseMs &&
            lastPrematureCloseMs != zombieAdvanceFiredForCloseMs &&
            lastAudioActivityMs <= lastPrematureCloseMs) {
            val sinceClose = now - lastPrematureCloseMs
            if (sinceClose in 60_000L..180_000L) {
                AudioProcessor.log("Monitor: mix PLAYING ${sinceClose / 1000}s after the stream closed, nothing read since")
                zombieAdvanceFiredForCloseMs = lastPrematureCloseMs
                startMix(sp, idx, inSec, "restart after silent drop")
                return
            }
        }

        if (prev != "PLAYING" || state != "STOPPED") return
        when (val end = m.end) {
            MixEnd.EndOfQueue -> {
                AudioProcessor.log("Mix: end of queue")
                queueFiles = emptyList()
                mix = null
            }
            is MixEnd.Disabled -> {
                AudioProcessor.log("Mix: crossfade switched off — ${File(files[end.index]).name} plays the usual way")
                mix = null
                queueIndex = end.index
                playTrackOnSonos(files[end.index], sp)
            }
            is MixEnd.FormatChange -> startMix(sp, end.index, 0, "new audio format")
            is MixEnd.OpenFailed -> {
                val next = PlaybackQueue.nextDistinctIndex(files, end.index)
                if (next < files.size) startMix(sp, next, 0, "skipping unreadable ${File(files[end.index]).name}")
                else { queueFiles = emptyList(); mix = null }
            }
            null -> startMix(sp, idx, inSec, "restart after the stream stopped")
        }
    }

    /** Advance the queue index and start playing the next file on [sp].
     *  Skips consecutive duplicates of the just-stopped file (the queue arrives
     *  with each track doubled) so a repeatedly-stopping long mix advances to a
     *  genuinely different track instead of restarting itself from byte 0. */
    private fun autoAdvanceToNext(files: List<String>, sp: SonosSpeaker) {
        val next = PlaybackQueue.nextDistinctIndex(files, queueIndex)
        if (next >= files.size) {
            AudioProcessor.log("Monitor: end of queue (${queueIndex + 1}/${files.size}), stopping auto-advance")
            queueFiles = emptyList()
            return
        }
        val skipped = next - queueIndex - 1
        queueIndex = next
        val nextFile = files[queueIndex]
        AudioProcessor.log(
            "Monitor: auto-advance ${queueIndex}/${files.size} -> ${File(nextFile).name}" +
                if (skipped > 0) " (skipped $skipped duplicate(s))" else ""
        )
        if (crossfadeOn) startMix(sp, queueIndex, 0, "crossfade switched on") else playTrackOnSonos(nextFile, sp)
    }

    /** Build the audio URI for [file] and call playUri on [sp]. */
    private fun audioUriFor(file: String): String {
        val encodedPath = java.net.URLEncoder.encode(file, "UTF-8").replace("+", "%20")
        val eqActive = !eq.bypass && eq.getBands().any { it.enabled && it.gainDb != 0f }
        val cacheBust = if (eqActive) "?eq=${eq.settingsHash()}" else ""
        return "http://${getLocalIp()}:$listeningPort/audio/$encodedPath$cacheBust"
    }

    private fun playTrackOnSonos(file: String, sp: SonosSpeaker) {
        val audioUri = audioUriFor(file)
        val title = File(file).nameWithoutExtension
        SonosManager.playUri(sp, audioUri, title)
        // Reset so the very next poll doesn't see PLAYING→STOPPED spuriously.
        lastMonitoredState = "TRANSITIONING"
    }

    private fun timeStrToSec(s: String): Int {
        val parts = s.split(":")
        return try {
            when (parts.size) {
                3 -> parts[0].toInt() * 3600 + parts[1].toInt() * 60 + parts[2].toInt()
                2 -> parts[0].toInt() * 60 + parts[1].toInt()
                else -> parts[0].toIntOrNull() ?: 0
            }
        } catch (_: Exception) { 0 }
    }

    private fun setServerQueue(speakerName: String, speakerUuid: String, files: List<String>, startIndex: Int) {
        queueSpeakerName = speakerName
        queueSpeakerUuid = speakerUuid
        queueFiles = files
        queueIndex = startIndex.coerceIn(0, (files.size - 1).coerceAtLeast(0))
        lastMonitoredState = "TRANSITIONING"  // avoid false trigger on first poll
        AudioProcessor.log("Queue SET: $speakerName index=$queueIndex size=${files.size}")
    }

    private fun clearServerQueue(reason: String) {
        if (queueFiles.isEmpty()) return
        AudioProcessor.log("Queue CLEARED: $reason")
        queueFiles = emptyList()
        queueSpeakerName = ""
        queueSpeakerUuid = ""
        wantedGroup = emptyList()
        mix = null
    }

    /** Called by CountingInputStream.close so the monitor can distinguish
     *  natural buffer-drain (after COMPLETE) from zombie-PLAYING (after a
     *  PREMATURE_CLOSE that didn't transition Sonos to STOPPED). */
    private fun recordAudioCloseType(status: String) {
        val now = System.currentTimeMillis()
        when (status) {
            "COMPLETE" -> lastCompleteCloseMs = now
            "PREMATURE_CLOSE", "READ_FAIL" -> lastPrematureCloseMs = now
        }
    }

    override fun stop() {
        monitorRunning = false
        monitorThread?.interrupt()
        monitorThread = null
        super.stop()
    }

    private fun localDeviceSpeaker(): JSONObject = JSONObject().apply {
        put("name", "This Device")
        put("model", "Bluetooth / Built-in Speaker")
        put("ip", "local")
        put("port", 0)
        put("type", "local")
        put("control_url", "")
        put("rendering_url", "")
        put("location", "")
        put("uuid", "local")
        put("is_coordinator", true)
        put("group_members", org.json.JSONArray())
        put("group_id", "")
    }

    private fun getLocalIp(): String {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val ip = wifi.connectionInfo.ipAddress
        return "${ip and 0xff}.${ip shr 8 and 0xff}.${ip shr 16 and 0xff}.${ip shr 24 and 0xff}"
    }

    /** Build the diagnostics payload served at GET /api/debug. Public so the
     *  remote-log poller can grab the same dump in-process (no loopback HTTP). */
    fun debugJson(): JSONObject = JSONObject().apply {
        // Version + the network discovery ran on. Auditing the fleet on
        // 2026-08-02 there was no way to tell which build an outlet was running,
        // or that a tablet had moved networks, without inferring it from log
        // lines that had already rotated out of the ring buffer.
        put("app_version", try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
        } catch (e: Exception) { "?" })
        put("discovery_ip", SonosManager.lastDiscoveryIp ?: "")
        // Which physical device produced this dump. Two devices (the counter
        // tablet + the owner's phone running the APK) uploaded interleaved as
        // "BC Paragon" on 2026-08-03 — the device key is just the room name, so
        // without these fields the history reads as one schizophrenic device.
        put("device_model", android.os.Build.MODEL ?: "?")
        put("device_id", try {
            (android.provider.Settings.Secure.getString(
                context.contentResolver, android.provider.Settings.Secure.ANDROID_ID
            ) ?: "").take(6)
        } catch (e: Exception) { "?" })
        put("diagnostics", SonosManager.lastDiagnostics)
        put("speaker_count", SonosManager.speakers.size)
        put("local_ip", getLocalIp())
        put("speakers", org.json.JSONArray().apply {
            SonosManager.speakers.forEach { (name, sp) ->
                put(JSONObject().apply {
                    put("name", name)
                    put("ip", sp.ip)
                    put("port", sp.port)
                    put("controlUrl", sp.controlUrl)
                    put("renderingUrl", sp.renderingUrl)
                    put("uuid", sp.uuid)
                })
            }
        })
        put("soap_logs", org.json.JSONArray(SonosManager.getSoapLogs()))
        put("eq_log", org.json.JSONArray(AudioProcessor.getLog()))
        put("eq_active", !eq.bypass)
        put("eq_bands", eq.getBands().size)
        put("eq_version", eq.version)
        put("crossfade", crossfadeOn)
        mix?.let { m -> put("mix", JSONObject().put("token", m.token).put("start_index", m.startIndex).put("start_offset_s", m.startOffsetSec).put("end", m.end?.toString() ?: "")) }
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        val method = session.method

        return try {
            when {
                // ── API: GET ──
                method == Method.GET && uri == "/api/speakers" -> jsonResponse(JSONObject().apply {
                    put("speakers", JSONArray().apply {
                        put(localDeviceSpeaker())
                        SonosManager.speakers.values.forEach { put(it.toJson()) }
                    })
                })

                method == Method.GET && uri == "/api/discover" -> {
                    SonosManager.discover(context)
                    jsonResponse(JSONObject().apply {
                        put("speakers", JSONArray().apply {
                            put(localDeviceSpeaker())
                            SonosManager.speakers.values.forEach { put(it.toJson()) }
                        })
                        put("count", SonosManager.speakers.size)
                        put("diagnostics", SonosManager.lastDiagnostics)
                    })
                }

                method == Method.GET && uri == "/api/debug" -> jsonResponse(debugJson())

                method == Method.GET && uri == "/api/version" -> {
                    val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
                    val versionCode = if (android.os.Build.VERSION.SDK_INT >= 28)
                        pInfo.longVersionCode.toInt() else @Suppress("DEPRECATION") pInfo.versionCode
                    jsonResponse(JSONObject().apply {
                        put("versionCode", versionCode)
                        put("versionName", pInfo.versionName)
                    })
                }

                method == Method.GET && uri == "/api/check-update" -> {
                    val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
                    val versionCode = if (android.os.Build.VERSION.SDK_INT >= 28)
                        pInfo.longVersionCode.toInt() else @Suppress("DEPRECATION") pInfo.versionCode
                    val update = UpdateChecker.checkForUpdate(versionCode, context)
                    jsonResponse(JSONObject().apply {
                        put("available", update != null)
                        put("current_version", pInfo.versionName)
                        if (update != null) {
                            put("new_version", update.versionName)
                            put("apk_url", update.apkUrl)
                            put("release_notes", update.releaseNotes)
                        }
                    })
                }

                method == Method.GET && uri == "/api/eq" -> {
                    jsonResponse(eq.toJson())
                }

                method == Method.GET && uri == "/api/eq/response" -> {
                    jsonResponse(eq.responseToJson())
                }

                method == Method.GET && uri == "/api/files" -> {
                    val files = scanAudioFiles()
                    jsonResponse(JSONObject().apply {
                        put("files", files)
                        put("music_dir", "Device Music")
                    })
                }

                // ── Fonts (bundled asset, NOT fetched from the network) ──
                // Cafe WiFi frequently has no internet, so a CDN webfont silently
                // falls back to Roboto and the UI loses its typography. Serving
                // from assets keeps it correct offline.
                method == Method.GET && uri.startsWith("/fonts/") -> serveFont(uri)

                // ── Local playback (Bluetooth / built-in) ──
                method == Method.GET && uri == "/api/local/status" -> {
                    jsonResponse(LocalPlayer.getStatus())
                }

                method == Method.GET && uri.startsWith("/api/status/") -> {
                    // NanoHTTPD has already percent-decoded `uri`. Decoding again
                    // turned the "+" in a group name ("IOI + IOI 2") into a space,
                    // so every status poll 404'd and staff saw "Lost connection"
                    // every few seconds while music played fine (IOI, 2026-12-11).
                    val name = uri.removePrefix("/api/status/")
                    val sp = SonosManager.speakers[name]
                    if (sp == null) {
                        jsonResponse(JSONObject().put("error", "Speaker '$name' not found"), Response.Status.NOT_FOUND)
                    } else {
                        val state = SonosManager.getTransportInfo(sp)
                        val pos = SonosManager.getPositionInfo(sp)
                        val vol = SonosManager.getVolume(sp)
                        // Crossfade stream: Sonos sees one endless "Aux" track;
                        // show the real track, its position and length instead.
                        val m = mix
                        val inMix = m != null && pos.optString("uri", "").contains("/mix/${m.token}")
                        if (inMix) {
                            val (idx, sec) = m!!.timeline.locate(timeStrToSec(pos.optString("position", "0:00:00")).toDouble())
                                ?.let { it.first to it.second.toInt() } ?: (mixPlayhead ?: (queueIndex to 0))
                            val file = m.files.getOrNull(idx)
                            pos.put("track", file?.let { File(it).nameWithoutExtension } ?: "")
                            pos.put("position", secToTimeStr(sec))
                            pos.put("duration", secToTimeStr(trackDurationSec(file)))
                        }
                        jsonResponse(JSONObject().apply {
                            put("state", state)
                            put("position", pos)
                            put("volume", vol)
                            put("crossfade", crossfadeOn)
                            if (inMix) put("queue_index", queueIndex)
                        })
                    }
                }

                // ── API: POST ──
                method == Method.POST -> handlePost(session, uri)

                method == Method.GET && uri == "/api/crossfade" ->
                    jsonResponse(JSONObject().put("enabled", crossfadeOn).put("seconds", CROSSFADE_SEC))

                // ── Audio serving ──
                method == Method.GET && uri.startsWith("/audio/") -> serveAudio(session, uri)
                method == Method.GET && uri.startsWith("/mix/") -> serveMix(session, uri)

                // ── Web UI ──
                method == Method.GET && (uri == "/" || uri == "/index.html") -> serveUi()

                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
            }
        } catch (e: Exception) {
            e.printStackTrace()
            jsonResponse(JSONObject().put("error", e.message), Response.Status.INTERNAL_ERROR)
        }
    }

    private fun handlePost(session: IHTTPSession, uri: String): Response {
        // Read POST body
        val bodyMap = HashMap<String, String>()
        session.parseBody(bodyMap)
        val bodyStr = bodyMap["postData"] ?: ""
        val data = if (bodyStr.isNotEmpty()) JSONObject(bodyStr) else JSONObject()

        return when (uri) {
            "/api/play" -> {
                var speakerName = data.optString("speaker")
                val filePath = data.optString("file")
                var target = SonosManager.speakers[speakerName]
                // Several speakers ticked: join them into one Sonos group so
                // they play in sync, then play through its coordinator.
                val groupArr = data.optJSONArray("group")
                var selected = emptyList<SonosSpeaker>()
                if (groupArr != null && groupArr.length() > 1 && filePath.isNotEmpty()) {
                    selected = (0 until groupArr.length()).mapNotNull { SonosManager.speakers[groupArr.getString(it)] }
                    SonosManager.groupTogether(selected)?.let { target = it; speakerName = it.name }
                }
                val sp = target
                if (sp != null) {
                    // Everything that should play together, for checkGroupIntact.
                    wantedGroup = (selected + sp).flatMap { SonosManager.groupUnits(it) }.distinctBy { it.uuid }
                }
                if (sp == null || filePath.isEmpty()) {
                    jsonResponse(JSONObject().put("error", "Missing speaker or file"), Response.Status.BAD_REQUEST)
                } else {
                    // Optional queue payload from UI — enables server-side auto-advance.
                    val queueArr = data.optJSONArray("queue")
                    if (queueArr != null && queueArr.length() > 0) {
                        val files = (0 until queueArr.length()).map { queueArr.getString(it) }
                        val idx = data.optInt("queue_index", files.indexOf(filePath).coerceAtLeast(0))
                        setServerQueue(speakerName, sp.uuid, files, idx)
                    } else {
                        // Fallback: single-item queue so at least we don't try
                        // to auto-advance past a track the UI didn't queue up.
                        setServerQueue(speakerName, sp.uuid, listOf(filePath), 0)
                    }

                    if (crossfadeOn) {
                        return jsonResponse(JSONObject().put("success", startMix(sp, queueIndex, 0, "user play")).put("speaker", speakerName))
                    }
                    mix = null
                    val localIp = getLocalIp()
                    val port = listeningPort
                    val encodedPath = java.net.URLEncoder.encode(filePath, "UTF-8").replace("+", "%20")
                    val eqActive = !eq.bypass && eq.getBands().any { it.enabled && it.gainDb != 0f }
                    val cacheBust = if (eqActive) "?eq=${eq.settingsHash()}" else ""
                    val audioUri = "http://$localIp:$port/audio/$encodedPath$cacheBust"
                    val title = File(filePath).nameWithoutExtension
                    val ok = SonosManager.playUri(sp, audioUri, title)
                    jsonResponse(JSONObject().put("success", ok).put("speaker", speakerName))
                }
            }

            "/api/control" -> {
                val sp = SonosManager.speakers[data.optString("speaker")]
                val action = data.optString("action")
                if (sp == null || action.isEmpty()) {
                    jsonResponse(JSONObject().put("error", "Missing speaker or action"), Response.Status.BAD_REQUEST)
                } else {
                    // A user-initiated Stop should disable auto-advance so we
                    // don't immediately re-play the track they just stopped.
                    if (action == "Stop") clearServerQueue("user Stop")
                    // Crossfade stream: after a long pause the speaker has
                    // usually hung up; a bare Play would then start the stream
                    // over. Restart it where the speaker had got to instead.
                    val m = mix
                    val streamOpen = lastAudioGetMs > maxOf(lastPrematureCloseMs, lastCompleteCloseMs)
                    if (action == "Play" && m != null && !streamOpen) {
                        val (idx, sec) = mixPlayhead ?: (queueIndex to 0)
                        return jsonResponse(JSONObject().put("success", startMix(sp, idx, sec, "play after the stream closed")))
                    }
                    val success = SonosManager.transportAction(sp, action)

                    // Sonos sometimes 200-OKs a Play command but doesn't
                    // actually transition out of PAUSED_PLAYBACK — the stream
                    // sits in paused-buffering mode and the cafe hears nothing.
                    // Verify the transition 5 seconds later and re-issue Play
                    // once if Sonos is still stuck. Only runs for explicit
                    // user Play commands so it can't interfere with a
                    // deliberately paused state.
                    if (action == "Play" && success) {
                        Thread {
                            try {
                                Thread.sleep(5000)
                                val state = SonosManager.getTransportInfo(sp)
                                if (state != "PLAYING" && state != "TRANSITIONING") {
                                    AudioProcessor.log("Play verify: state=$state 5s after Play — re-issuing Play")
                                    SonosManager.transportAction(sp, "Play")
                                }
                            } catch (_: Exception) { /* best-effort */ }
                        }.start()
                    }

                    jsonResponse(JSONObject().put("success", success))
                }
            }

            "/api/volume" -> {
                val speakerName = data.optString("speaker")
                val sp = SonosManager.speakers[speakerName]
                val vol = data.optInt("volume", -1)
                if (sp == null || vol < 0) {
                    jsonResponse(JSONObject().apply {
                        put("error", "Speaker '${speakerName}' not found or bad volume ($vol)")
                        put("available_speakers", JSONArray(SonosManager.speakers.keys.toList()))
                    }, Response.Status.BAD_REQUEST)
                } else {
                    // A group gets the same level on every speaker in it —
                    // volume is per speaker on Sonos, and one knob should move both.
                    val ok = SonosManager.groupUnits(sp).map { SonosManager.setVolume(it, vol) }.all { it }
                    jsonResponse(JSONObject().apply {
                        put("success", ok)
                        put("speaker", speakerName)
                        put("volume", vol)
                    })
                }
            }

            "/api/seek" -> {
                val sp = SonosManager.speakers[data.optString("speaker")]
                val position = data.optString("position")
                if (sp == null || position.isEmpty()) {
                    jsonResponse(JSONObject().put("error", "Missing speaker or position"), Response.Status.BAD_REQUEST)
                } else if (mix != null) {
                    // One continuous stream can't be seeked by Sonos: restart it
                    // at that point of the current track.
                    jsonResponse(JSONObject().put("success", startMix(sp, queueIndex, timeStrToSec(position), "seek")))
                } else {
                    jsonResponse(JSONObject().put("success", SonosManager.seek(sp, position)))
                }
            }

            "/api/crossfade" -> {
                crossfadeOn = data.optBoolean("enabled", crossfadeOn)
                settings.edit().putBoolean("crossfade", crossfadeOn).apply()
                AudioProcessor.log("Crossfade ${if (crossfadeOn) "ON" else "OFF"} (from the next track)")
                jsonResponse(JSONObject().put("enabled", crossfadeOn).put("seconds", CROSSFADE_SEC))
            }

            // ── Local playback (Bluetooth / built-in) ──

            "/api/local/play" -> {
                val filePath = data.optString("file")
                if (filePath.isEmpty()) {
                    jsonResponse(JSONObject().put("error", "Missing file"), Response.Status.BAD_REQUEST)
                } else {
                    jsonResponse(JSONObject().put("success", LocalPlayer.play(filePath)))
                }
            }

            "/api/local/control" -> {
                val action = data.optString("action")
                val ok = when (action) {
                    "Play" -> LocalPlayer.resume()
                    "Pause" -> LocalPlayer.pause()
                    "Stop" -> LocalPlayer.stop()
                    else -> false
                }
                jsonResponse(JSONObject().put("success", ok))
            }

            "/api/local/volume" -> {
                val vol = data.optInt("volume", -1)
                if (vol < 0) {
                    jsonResponse(JSONObject().put("error", "Missing volume"), Response.Status.BAD_REQUEST)
                } else {
                    jsonResponse(JSONObject().put("success", LocalPlayer.setVolume(vol)))
                }
            }

            "/api/local/seek" -> {
                val positionMs = data.optInt("position_ms", -1)
                if (positionMs < 0) {
                    jsonResponse(JSONObject().put("error", "Missing position"), Response.Status.BAD_REQUEST)
                } else {
                    jsonResponse(JSONObject().put("success", LocalPlayer.seekTo(positionMs)))
                }
            }

            // ── EQ endpoints ──

            "/api/eq" -> {
                eq.loadFromJson(data)
                eq.save(context)
                jsonResponse(eq.toJson())
            }

            "/api/eq/bypass" -> {
                eq.bypass = data.optBoolean("bypass", false)
                eq.save(context)
                jsonResponse(JSONObject().apply {
                    put("bypass", eq.bypass)
                })
            }

            "/api/eq/reset" -> {
                eq.resetToDefaults()
                eq.save(context)
                jsonResponse(eq.toJson())
            }

            "/api/eq/band" -> {
                val action = data.optString("action")
                when (action) {
                    "add" -> {
                        val params = BiquadParams(
                            frequency = data.optDouble("frequency", 1000.0).toFloat(),
                            gainDb = data.optDouble("gain", 0.0).toFloat(),
                            q = data.optDouble("q", 1.0).toFloat(),
                            type = try { FilterType.valueOf(data.optString("type", "BELL")) } catch (_: Exception) { FilterType.BELL },
                            enabled = data.optBoolean("enabled", true)
                        )
                        val ok = eq.addBand(params)
                        eq.save(context)
                        jsonResponse(JSONObject().put("success", ok).put("eq", eq.toJson()))
                    }
                    "remove" -> {
                        val idx = data.optInt("index", -1)
                        val ok = eq.removeBand(idx)
                        eq.save(context)
                        jsonResponse(JSONObject().put("success", ok).put("eq", eq.toJson()))
                    }
                    "update" -> {
                        val idx = data.optInt("index", -1)
                        val params = BiquadParams(
                            frequency = data.optDouble("frequency", 1000.0).toFloat(),
                            gainDb = data.optDouble("gain", 0.0).toFloat(),
                            q = data.optDouble("q", 1.0).toFloat(),
                            type = try { FilterType.valueOf(data.optString("type", "BELL")) } catch (_: Exception) { FilterType.BELL },
                            enabled = data.optBoolean("enabled", true)
                        )
                        eq.updateBand(idx, params)
                        eq.save(context)
                        jsonResponse(eq.toJson())
                    }
                    else -> jsonResponse(JSONObject().put("error", "Unknown action"), Response.Status.BAD_REQUEST)
                }
            }

            "/api/eq/cache/clear" -> {
                AudioProcessor.clearCache(context.cacheDir)
                jsonResponse(JSONObject().put("success", true))
            }

            // ── Sonos native bass/treble (instant, no processing) ──

            "/api/sonos-eq" -> {
                val speakerName = data.optString("speaker")
                val sp = SonosManager.speakers[speakerName]
                val eqType = data.optString("type") // "Bass" or "Treble"
                val value = data.optInt("value", -999)
                if (sp == null || eqType.isEmpty() || value == -999) {
                    jsonResponse(JSONObject().put("error", "Missing speaker, type, or value"), Response.Status.BAD_REQUEST)
                } else {
                    jsonResponse(JSONObject().apply {
                        put("success", SonosManager.setEQ(sp, eqType, value))
                        put("speaker", speakerName)
                        put("type", eqType)
                        put("value", value)
                    })
                }
            }

            "/api/sonos-eq/get" -> {
                val speakerName = data.optString("speaker")
                val sp = SonosManager.speakers[speakerName]
                if (sp == null) {
                    jsonResponse(JSONObject().put("error", "Speaker not found"), Response.Status.BAD_REQUEST)
                } else {
                    jsonResponse(JSONObject().apply {
                        put("speaker", speakerName)
                        put("bass", SonosManager.getEQ(sp, "Bass"))
                        put("treble", SonosManager.getEQ(sp, "Treble"))
                        put("night_mode", SonosManager.getEQ(sp, "NightMode"))
                    })
                }
            }

            // ── Multi-speaker endpoints ──

            "/api/play-multi" -> {
                val speakerNames = data.optJSONArray("speakers") ?: JSONArray()
                val filePath = data.optString("file")
                if (speakerNames.length() == 0 || filePath.isEmpty()) {
                    jsonResponse(JSONObject().put("error", "Missing speakers or file"), Response.Status.BAD_REQUEST)
                } else {
                    // Multi-speaker playback doesn't get server-side auto-advance
                    // in this version — the UI handles advance for multi.
                    clearServerQueue("multi-speaker play")
                    val localIp = getLocalIp()
                    val port = listeningPort
                    val encodedPath = java.net.URLEncoder.encode(filePath, "UTF-8").replace("+", "%20")
                    val eqActive = !eq.bypass && eq.getBands().any { it.enabled && it.gainDb != 0f }
                    val cacheBust = if (eqActive) "?eq=${eq.settingsHash()}" else ""
                    val audioUri = "http://$localIp:$port/audio/$encodedPath$cacheBust"
                    val title = File(filePath).nameWithoutExtension
                    val results = JSONObject()
                    for (i in 0 until speakerNames.length()) {
                        val name = speakerNames.getString(i)
                        val sp = SonosManager.speakers[name]
                        results.put(name, if (sp != null) SonosManager.playUri(sp, audioUri, title) else false)
                    }
                    jsonResponse(JSONObject().put("results", results))
                }
            }

            "/api/control-multi" -> {
                val speakerNames = data.optJSONArray("speakers") ?: JSONArray()
                val action = data.optString("action")
                if (speakerNames.length() == 0 || action.isEmpty()) {
                    jsonResponse(JSONObject().put("error", "Missing speakers or action"), Response.Status.BAD_REQUEST)
                } else {
                    if (action == "Stop") clearServerQueue("multi user Stop")
                    val results = JSONObject()
                    for (i in 0 until speakerNames.length()) {
                        val name = speakerNames.getString(i)
                        val sp = SonosManager.speakers[name]
                        results.put(name, if (sp != null) SonosManager.transportAction(sp, action) else false)
                    }
                    jsonResponse(JSONObject().put("results", results))
                }
            }

            "/api/volume-multi" -> {
                val items = data.optJSONArray("speakers") ?: JSONArray()
                val results = JSONObject()
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    val name = item.optString("name")
                    val vol = item.optInt("volume", -1)
                    val sp = SonosManager.speakers[name]
                    results.put(name, if (sp != null && vol >= 0) SonosManager.setVolume(sp, vol) else false)
                }
                jsonResponse(JSONObject().put("results", results))
            }

            "/api/status-multi" -> {
                val speakerNames = data.optJSONArray("speakers") ?: JSONArray()
                val results = JSONObject()
                for (i in 0 until speakerNames.length()) {
                    val name = speakerNames.getString(i)
                    val sp = SonosManager.speakers[name]
                    if (sp != null) {
                        results.put(name, JSONObject().apply {
                            put("state", SonosManager.getTransportInfo(sp))
                            put("position", SonosManager.getPositionInfo(sp))
                            put("volume", SonosManager.getVolume(sp))
                        })
                    }
                }
                jsonResponse(results)
            }

            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
        }
    }

    // ── Audio file serving with range support ───────────────────────────

    private fun serveAudio(session: IHTTPSession, uri: String): Response {
        // NanoHTTPD has already percent-decoded `uri`; decoding again turns a
        // "+" in a file name into a space (file not found).
        val relPath = uri.removePrefix("/audio/").split("?")[0]
        val file = resolveAudioFile(relPath) ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "File not found")

        // Use EQ decode path when any band has non-zero gain; otherwise serve
        // the original file directly (more reliable for Sonos streaming).
        val eqActive = !eq.bypass && eq.getBands().any { it.enabled && it.gainDb != 0f }
        val rangeHeader = session.headers["range"]
        val clientIp = session.headers["http-client-ip"] ?: session.headers["remote-addr"] ?: "?"

        lastAudioGetMs = System.currentTimeMillis()
        AudioProcessor.log("/audio GET: ${file.name} (${file.length()}b) eqActive=$eqActive range=${rangeHeader ?: "-"} client=$clientIp")

        if (eqActive) {
            return serveEqAudio(file)
        }

        // No EQ — serve original file directly
        val mime = mimeForAudio(file)
        val fileSize = file.length()
        val startTimeMs = System.currentTimeMillis()

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val rangeParts = rangeHeader.removePrefix("bytes=").split("-")
            val start = rangeParts[0].toLongOrNull() ?: 0
            val end = if (rangeParts.size > 1 && rangeParts[1].isNotEmpty()) rangeParts[1].toLong() else fileSize - 1
            val length = end - start + 1

            val fis = FileInputStream(file)
            fis.skip(start)
            val wrapped = CountingInputStream(
                fis, "${file.name}[$start-$end/$fileSize]", length, startTimeMs,
                onActivity = { lastAudioActivityMs = System.currentTimeMillis() },
                onClose = { status -> recordAudioCloseType(status) },
            )

            val response = newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, mime, wrapped, length)
            response.addHeader("Content-Range", "bytes $start-$end/$fileSize")
            response.addHeader("Accept-Ranges", "bytes")
            response.addHeader("Content-Length", length.toString())
            return response
        }

        val fis = FileInputStream(file)
        val wrapped = CountingInputStream(
            fis, file.name, fileSize, startTimeMs,
            onActivity = { lastAudioActivityMs = System.currentTimeMillis() },
            onClose = { status -> recordAudioCloseType(status) },
        )
        val response = newFixedLengthResponse(Response.Status.OK, mime, wrapped, fileSize)
        response.addHeader("Accept-Ranges", "bytes")
        return response
    }

    /**
     * InputStream wrapper that counts bytes served and logs when the stream
     * closes — either via normal EOF (Sonos read the full length) or because
     * NanoHTTPD gave up (Sonos disconnected mid-stream, e.g. random-playback-stop).
     * Comparing bytesRead vs expected tells us which one happened.
     *
     * Also calls back to the enclosing ApiServer so the playback monitor can
     * detect zombie-PLAYING via audio-activity timestamps + close-type.
     */
    private class CountingInputStream(
        private val delegate: InputStream,
        private val label: String,
        private val expectedBytes: Long,
        private val startTimeMs: Long,
        private val onActivity: () -> Unit,
        private val onClose: (status: String) -> Unit,
    ) : InputStream() {
        private var bytesRead = 0L
        private var closed = false
        private var readFailed = false

        override fun read(): Int {
            return try {
                val b = delegate.read()
                if (b >= 0) {
                    bytesRead++
                    onActivity()
                }
                b
            } catch (e: Exception) {
                if (!readFailed) {
                    readFailed = true
                    AudioProcessor.log("/audio READ FAIL: $label after ${bytesRead}b — ${e.message}")
                }
                throw e
            }
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            return try {
                val n = delegate.read(b, off, len)
                if (n > 0) {
                    bytesRead += n
                    onActivity()
                }
                n
            } catch (e: Exception) {
                if (!readFailed) {
                    readFailed = true
                    AudioProcessor.log("/audio READ FAIL: $label after ${bytesRead}b — ${e.message}")
                }
                throw e
            }
        }

        override fun available(): Int = delegate.available()

        override fun close() {
            if (closed) return
            closed = true
            val elapsedMs = System.currentTimeMillis() - startTimeMs
            val pct = if (expectedBytes > 0) (bytesRead * 100 / expectedBytes) else 0
            val status = when {
                readFailed -> "READ_FAIL"
                bytesRead >= expectedBytes -> "COMPLETE"
                else -> "PREMATURE_CLOSE"
            }
            AudioProcessor.log("/audio END ($status): $label — ${bytesRead}/${expectedBytes}b ($pct%) in ${elapsedMs}ms")
            try { onClose(status) } catch (_: Exception) {}
            try { delegate.close() } catch (_: Exception) {}
        }
    }

    /**
     * Serve EQ-processed audio as a WAV stream. Decodes → EQ → streams on the fly
     * using HTTP/1.1 chunked transfer encoding — no Content-Length, no length
     * mismatch possible. Range requests are intentionally ignored (we always
     * serve the full file from the start); Sonos seeks via UPnP SOAP for music
     * playback rather than HTTP Range.
     */
    private fun serveEqAudio(file: File): Response {
        // Set up a pipe: processing thread writes, NanoHTTPD reads
        val pipeIn = PipedInputStream(65536)
        val pipeOut = PipedOutputStream(pipeIn)

        // Full file request — stream from beginning.
        // Uses chunked transfer encoding (newChunkedResponse) instead of a
        // fixed Content-Length so the HTTP layer is immune to Content-Length /
        // actual-bytes mismatches. The v2.2.0 attempt to match a fixed size
        // exactly (by truncating the decoder) killed playback when the duration
        // estimate was wrong; chunked sidesteps the whole problem — Sonos
        // reads until the stream ends, which now happens at natural decoder
        // EOS. The WAV header's dataSize is still an estimate used only for
        // the track-duration display inside Sonos.
        Thread {
            try {
                AudioProcessor.streamProcess(file.absolutePath, eq, pipeOut)
            } catch (e: Exception) {
                android.util.Log.e("ApiServer", "EQ stream error", e)
            }
            try { pipeOut.close() } catch (_: Exception) {}
        }.start()

        val response = newChunkedResponse(Response.Status.OK, "audio/wav", pipeIn)
        // Do not advertise Accept-Ranges — chunked responses don't pair cleanly
        // with Range requests, and Sonos seeks via UPnP SOAP (not HTTP Range)
        // anyway for music playback.
        return response
    }

    /**
     * The crossfade stream: `/mix/<token>.wav` is the current MixSession,
     * played from its start track and offset, decoded and blended live, sent
     * chunked (no Content-Length, as the EQ path). Every connection — Sonos
     * probes a new URI a few times — gets the same, deterministic stream.
     *
     * `/mix/preview.wav?f=<path>&f=<path>…` streams those files the same way
     * without a speaker: for checking the blend on a device (curl + ffmpeg).
     */
    private fun serveMix(session: IHTTPSession, uri: String): Response {
        val token = uri.removePrefix("/mix/").substringBefore(".")
        val m = if (token == "preview") {
            val files = session.parameters["f"].orEmpty().filter { resolveAudioFile(it) != null }
            if (files.isEmpty()) null else MixSession("preview", files, 0, 0)
        } else {
            mix?.takeIf { it.token == token }
        } ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "No such mix")

        val clientIp = session.headers["http-client-ip"] ?: session.headers["remote-addr"] ?: "?"
        val startTimeMs = System.currentTimeMillis()
        if (token != "preview") lastAudioGetMs = startTimeMs
        AudioProcessor.log("/mix GET: $token idx=${m.startIndex} from ${m.startOffsetSec}s range=${session.headers["range"] ?: "-"} client=$clientIp")

        val pipeIn = PipedInputStream(65536)
        val pipeOut = PipedOutputStream(pipeIn)
        Thread {
            val end = AudioProcessor.streamMix(
                m.files, m.startIndex, m.startOffsetSec * 1_000_000L, CROSSFADE_SEC, eq, m.timeline,
                keepGoing = { token == "preview" || (crossfadeOn && mix === m) },
                output = pipeOut,
            )
            if (end != null) m.end = end
            try { pipeOut.close() } catch (_: Exception) {}
        }.start()

        if (token == "preview") return newChunkedResponse(Response.Status.OK, "audio/wav", pipeIn)
        val wrapped = CountingInputStream(
            pipeIn, "mix $token", Long.MAX_VALUE, startTimeMs,
            onActivity = { lastAudioActivityMs = System.currentTimeMillis() },
            onClose = { status -> recordAudioCloseType(if (m.end != null) "COMPLETE" else status) },
        )
        return newChunkedResponse(Response.Status.OK, "audio/wav", wrapped)
    }

    private fun mimeForAudio(file: File): String = when (file.extension.lowercase()) {
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "ogg" -> "audio/ogg"
        "m4a", "aac" -> "audio/mp4"
        "wma" -> "audio/x-ms-wma"
        "aiff" -> "audio/aiff"
        else -> "application/octet-stream"
    }

    // ── File scanning via MediaStore ────────────────────────────────────

    private fun scanAudioFiles(): JSONArray {
        val result = JSONArray()
        val collection = if (android.os.Build.VERSION.SDK_INT >= 29) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }

        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATA,      // Full file path
            MediaStore.Audio.Media.RELATIVE_PATH,
            MediaStore.Audio.Media.TITLE,
            // Duration is what staff actually choose music by — and it's how the
            // UI flags the multi-hour mixes Sonos keeps abandoning.
            MediaStore.Audio.Media.DURATION,
        )

        context.contentResolver.query(
            collection, projection, null, null,
            "${MediaStore.Audio.Media.DISPLAY_NAME} ASC"
        )?.use { cursor ->
            val idxData = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
            val idxName = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val idxSize = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
            val idxTitle = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            // getColumnIndex (not …OrThrow): DURATION is absent on some OEM
            // MediaStore builds, and a missing duration must not kill the listing.
            val idxDur = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION)

            while (cursor.moveToNext()) {
                val fullPath = cursor.getString(idxData) ?: continue
                val displayName = cursor.getString(idxName) ?: ""
                val size = cursor.getLong(idxSize)
                val title = cursor.getString(idxTitle) ?: displayName

                val ext = displayName.substringAfterLast('.', "").lowercase()
                if (ext !in audioExtensions) continue

                val file = File(fullPath)
                if (!file.exists()) continue

                // Use full path as the identifier for serving
                val dir = file.parent?.let {
                    // Show relative to common music directories
                    it.removePrefix(Environment.getExternalStorageDirectory().absolutePath + "/")
                } ?: ""

                val durationMs = if (idxDur >= 0) cursor.getLong(idxDur) else 0L

                result.put(JSONObject().apply {
                    put("path", fullPath)
                    put("name", title)
                    put("ext", ".$ext")
                    put("size", size)
                    put("duration_ms", durationMs)
                    put("dir", dir)
                })
            }
        }
        return result
    }

    private fun resolveAudioFile(path: String): File? {
        val file = File(path)
        return if (file.exists() && file.isFile) file else null
    }

    // ── Web UI from assets ──────────────────────────────────────────────

    /** Serve a bundled woff2 from assets/fonts. Name-restricted so the route
     *  can't be used to read arbitrary asset paths. */
    private fun serveFont(uri: String): Response {
        val name = uri.removePrefix("/fonts/")
        if (!name.matches(Regex("[A-Za-z0-9_-]+\\.woff2"))) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
        }
        return try {
            val bytes = context.assets.open("fonts/$name").use { it.readBytes() }
            newFixedLengthResponse(Response.Status.OK, "font/woff2", ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
                addHeader("Cache-Control", "public, max-age=31536000, immutable")
            }
        } catch (e: Exception) {
            newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Font not found")
        }
    }

    private fun serveUi(): Response {
        return try {
            val input = context.assets.open("ui.html")
            val html = input.bufferedReader().readText()
            input.close()
            newFixedLengthResponse(Response.Status.OK, "text/html", html)
        } catch (e: Exception) {
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "UI not found: ${e.message}")
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private fun jsonResponse(json: JSONObject, status: Response.Status = Response.Status.OK): Response {
        val resp = newFixedLengthResponse(status, "application/json", json.toString())
        resp.addHeader("Access-Control-Allow-Origin", "*")
        return resp
    }
}
