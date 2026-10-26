package com.burntcones.sonostream

/**
 * Process-lifecycle diagnostics. The Aux foreground service is killed and
 * relaunched by Android several times a day on the cafe tablets (visible in the
 * relay snapshots as `lastOk=-1s` discoveries + reset log buffers), causing
 * short playback gaps. This records each start so the restart frequency and the
 * silence gap are directly visible in the audio-event log.
 */
object Diagnostics {
    const val PREFS = "diag"
    const val KEY_LAST_ALIVE = "last_alive_ms"

    /**
     * One-line process-start summary for the audio-event log. [processUptimeMs]
     * is ~0 on a genuinely fresh process; [lastAliveMs] is the wall-clock time the
     * *previous* process last recorded itself alive, so `now - lastAliveMs`
     * approximates how long the app was gone (the silence gap). `<=0` or a
     * backwards clock yields "unknown".
     */
    fun startupLine(versionName: String, processUptimeMs: Long, lastAliveMs: Long, nowMs: Long): String {
        val downtime = if (lastAliveMs in 1..nowMs) "${(nowMs - lastAliveMs) / 1000}s" else "unknown"
        return "App START: v$versionName processUptime=${processUptimeMs / 1000}s downtimeSinceLastAlive=$downtime"
    }

    /**
     * True when the tablet's WiFi address no longer matches the one discovery
     * actually ran on — meaning every cached speaker IP is potentially on a
     * network we can no longer reach, and the audio URLs we hand Sonos point at
     * an address we no longer own.
     *
     * BC Paragon sat like this for 10.4 h (tablet on 192.168.1.191, speaker
     * cached at 10.196.79.155) because discovery only ran on launch or a manual
     * Rescan. [discoveryIp] is null before the first discovery — nothing to
     * compare, so don't fire. A blank or 0.0.0.0 [currentIp] happens mid-handoff
     * and must not trigger a rescan storm.
     */
    fun shouldRediscover(currentIp: String?, discoveryIp: String?): Boolean {
        if (currentIp.isNullOrBlank() || currentIp == "0.0.0.0") return false
        if (discoveryIp.isNullOrBlank()) return false
        return currentIp != discoveryIp
    }

    /**
     * True when the actively-used speaker hasn't answered a single SOAP call
     * for [thresholdMs] — the signal that its cached IP is stale even though
     * the tablet's own address never changed.
     *
     * BC Paragon 2026-08-03 15:15: the venue's DHCP re-addressed the SPEAKER
     * (.115 → .114) minutes after re-addressing the tablet. [shouldRediscover]
     * watches only the tablet's address, so nothing fired and the cached .115
     * stayed dead for 2.4 h (state=UNKNOWN, every tap "Failed to connect").
     *
     * Only meaningful while a queue is active: that's when the monitor polls
     * the speaker every 3 s, so "no success for 90 s" ≈ 30 consecutive
     * failures. Idle, nothing polls — a large age just means "nobody asked".
     * Null age = never succeeded = no baseline (discovery/startup handles it).
     */
    fun speakerUnreachableTooLong(
        lastOkAgeMs: Long?,
        queueActive: Boolean,
        thresholdMs: Long = 90_000L,
    ): Boolean = queueActive && lastOkAgeMs != null && lastOkAgeMs >= thresholdMs

    /**
     * Gate for [autoResumeCurrentTrack]: only restart playback after a recovery
     * re-discovery if the speaker was actually PLAYING before the outage.
     *
     * v2.3.21 resumed whenever a queue existed. BC USQ: staff pause at close
     * (Pause keeps the queue; only Stop clears it) and lock the tablet;
     * overnight DHCP churn fired the recovery path and music started in a
     * closed shop. A queue plus PAUSED/STOPPED is "not now", not standing
     * intent. [lastRealState] must be the last state that wasn't UNKNOWN —
     * during an outage polls return UNKNOWN, which must not erase what the
     * speaker was doing before it went dark.
     */
    fun shouldAutoResume(lastRealState: String): Boolean =
        lastRealState == "PLAYING" || lastRealState == "TRANSITIONING"

    /**
     * True when the speaker is already playing exactly the URL auto-resume
     * would send — restarting would only throw the listener back to 0:00.
     *
     * BC USQ 2026-10-21 16:05: Android froze the tablet's process for 37 min
     * while the speaker played on from its ~45 MB read-ahead buffer. On wake
     * the 37-min-stale lastOk tripped the unreachable check, re-discovery
     * found the speaker at the same IP, and auto-resume restarted a 5 h mix
     * 3 h in — a song cut mid-way. A network change still restarts: the
     * speaker's URL then carries the tablet's old IP.
     */
    fun alreadyPlaying(state: String, speakerUri: String, wantUri: String): Boolean =
        (state == "PLAYING" || state == "TRANSITIONING") && speakerUri.isNotEmpty() && speakerUri == wantUri

    /**
     * True when Sonos is playing something we didn't serve (Spotify Connect,
     * the Sonos app, alarms). Our URIs always contain ":8077/audio/" (one file)
     * or ":8077/mix/" (the crossfade stream) whatever the tablet's current IP;
     * empty means no session at all. The monitor must stand down for foreign
     * sessions — advancing/zombie logic would yank the speaker away mid-song.
     */
    fun isForeignUri(uri: String): Boolean =
        uri.isNotEmpty() && !uri.contains(":8077/audio/") && !uri.contains(":8077/mix/")

    /**
     * True when a discovery that found NOTHING should leave the existing
     * speaker list alone instead of wiping it.
     *
     * Sunset Way 2026-10-12: the speaker intermittently stopped answering
     * anything (SOAP connect timeouts, no SSDP reply) during busy evening
     * hours while keeping the same IP. Recovery re-discovery found nothing and
     * replaced a known-good speaker with an empty list — staff saw no speaker
     * for up to ~2 min each time. Nothing found on the SAME network is a blip,
     * not proof the speaker is gone; on a different network the old IPs are
     * genuinely stale and must go. Only zero-result scans are affected — a
     * scan that found units but filtered them all out (satellite-only) still
     * yields empty, which is intended.
     */
    fun keepPreviousSpeakers(foundCount: Int, prevDiscoveryIp: String?, currentIp: String?, hadSpeakers: Boolean): Boolean =
        foundCount == 0 && hadSpeakers && !prevDiscoveryIp.isNullOrBlank() && prevDiscoveryIp == currentIp
}
