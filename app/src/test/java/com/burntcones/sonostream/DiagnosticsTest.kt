package com.burntcones.sonostream

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsTest {
    @Test fun showsDowntimeGapWhenPriorAliveKnown() {
        // previous process last recorded alive at 1_000_000ms, now 1_015_000ms => 15s silent gap
        val s = Diagnostics.startupLine("2.3.16", 0L, 1_000_000L, 1_015_000L)
        assertTrue(s, s.contains("downtimeSinceLastAlive=15s"))
        assertTrue(s, s.contains("v2.3.16"))
    }

    @Test fun downtimeUnknownOnFirstEverLaunch() {
        assertTrue(Diagnostics.startupLine("2.3.16", 0L, 0L, 1_000L).contains("downtimeSinceLastAlive=unknown"))
    }

    @Test fun downtimeUnknownIfClockWentBackwards() {
        assertTrue(Diagnostics.startupLine("2.3.16", 0L, 2_000L, 1_000L).contains("downtimeSinceLastAlive=unknown"))
    }

    @Test fun reportsProcessUptimeInSeconds() {
        assertTrue(Diagnostics.startupLine("2.3.16", 5_000L, 0L, 9_000L).contains("processUptime=5s"))
    }

    private val uri = "http://192.168.0.105:8077/audio/%2Fstorage%2FTokyo.mp3"

    @Test fun speakerStillPlayingOurTrackIsLeftAlone() {
        // BC USQ 2026-10-21 16:05: the tablet froze 37 min, the speaker played
        // on from its buffer; on wake auto-resume restarted the mix at 0:00.
        assertTrue(Diagnostics.alreadyPlaying("PLAYING", uri, uri))
        assertTrue(Diagnostics.alreadyPlaying("TRANSITIONING", uri, uri))
    }

    @Test fun restartsWhenSpeakerHoldsTheOldTabletAddress() {
        // network change: Sonos still holds a URL on the tablet's previous IP
        assertFalse(Diagnostics.alreadyPlaying("PLAYING", uri.replace(".105", ".77"), uri))
    }

    @Test fun restartsWhenSpeakerIsNotPlaying() {
        assertFalse(Diagnostics.alreadyPlaying("STOPPED", uri, uri))
        assertFalse(Diagnostics.alreadyPlaying("UNKNOWN", uri, uri))
        assertFalse(Diagnostics.alreadyPlaying("PLAYING", "", uri))
    }
}
