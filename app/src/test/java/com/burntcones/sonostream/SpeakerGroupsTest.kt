package com.burntcones.sonostream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * IOI, 2026-12-11: after a power cut the two Era 100s came back as separate
 * rooms ("IOI", "IOI 2"). Staff ticked both; Aux sent the file to each one
 * independently and they played badly out of sync. Aux now joins them into one
 * Sonos group itself (x-rincon) and plays through the coordinator.
 */
class SpeakerGroupsTest {
    private fun sp(name: String, uuid: String, members: List<String> = emptyList(), memberUuids: List<String> = emptyList()) =
        SonosSpeaker(
            name = name, model = "Era 100", ip = "192.168.1.3", port = 1400,
            controlUrl = "/MediaRenderer/AVTransport/Control",
            renderingUrl = "/MediaRenderer/RenderingControl/Control",
            location = "", uuid = uuid, groupMembers = members, groupMemberUuids = memberUuids,
        )

    private val ioi = sp("IOI", "RINCON_A", listOf("IOI"), listOf("RINCON_A"))
    private val ioi2 = sp("IOI 2", "RINCON_B", listOf("IOI 2"), listOf("RINCON_B"))

    @Test fun coordinatorIsFirstSelectedWhenNoneIsGrouped() {
        assertEquals("RINCON_A", SpeakerGroups.pickCoordinator(listOf(ioi, ioi2))?.uuid)
        assertEquals("RINCON_B", SpeakerGroups.pickCoordinator(listOf(ioi2, ioi))?.uuid)
    }

    @Test fun existingGroupKeepsItsCoordinator() {
        // Joining an existing group's coordinator elsewhere would break that group.
        val kitchen = sp("Kitchen", "RINCON_K")
        val pair = sp("IOI + IOI 2", "RINCON_A", listOf("IOI", "IOI 2"), listOf("RINCON_A", "RINCON_B"))
        assertEquals("RINCON_A", SpeakerGroups.pickCoordinator(listOf(kitchen, pair))?.uuid)
    }

    @Test fun nothingSelectedHasNoCoordinator() {
        assertNull(SpeakerGroups.pickCoordinator(emptyList()))
    }

    @Test fun joinsEveryoneButTheCoordinatorAndItsMembers() {
        assertEquals(listOf("RINCON_B"), SpeakerGroups.toJoin(listOf(ioi, ioi2), ioi).map { it.uuid })
        val pair = sp("IOI + IOI 2", "RINCON_A", listOf("IOI", "IOI 2"), listOf("RINCON_A", "RINCON_B"))
        assertEquals(emptyList<String>(), SpeakerGroups.toJoin(listOf(pair, ioi2), pair).map { it.uuid })
        assertEquals(emptyList<String>(), SpeakerGroups.toJoin(listOf(ioi, ioi), ioi).map { it.uuid })
    }

    @Test fun joinUriPointsAtTheCoordinator() {
        assertEquals("x-rincon:RINCON_A", SpeakerGroups.joinUri(ioi))
    }

    @Test fun groupIsCompleteOnlyWhenEveryJoinerShowsUp() {
        val formed = sp("IOI + IOI 2", "RINCON_A", listOf("IOI", "IOI 2"), listOf("RINCON_A", "RINCON_B"))
        assertTrue(SpeakerGroups.isFormed(formed, listOf(ioi2)))
        assertFalse(SpeakerGroups.isFormed(ioi, listOf(ioi2)))
        assertFalse(SpeakerGroups.isFormed(null, listOf(ioi2)))
    }

    /** The monitor's speaker must survive a rename: "IOI + IOI 2" -> "IOI"
     *  when the group dissolves, or the reverse right after Aux groups them. */
    @Test fun findsQueueSpeakerByUuidAfterRename() {
        val renamed = mapOf("IOI + IOI 2" to sp("IOI + IOI 2", "RINCON_A"))
        assertEquals("IOI + IOI 2", SpeakerGroups.find(renamed, "RINCON_A", "IOI")?.name)
        val dissolved = mapOf("IOI" to ioi, "IOI 2" to ioi2)
        assertEquals("IOI", SpeakerGroups.find(dissolved, "RINCON_A", "IOI + IOI 2")?.name)
    }

    // ── Auto re-join (v2.3.28): a power cut drops a member out of the group ──

    /** IOI after the power cut: IOI 2 back on the network but in its own group. */
    private val brokenXml = """
        <ZoneGroupState><ZoneGroups>
          <ZoneGroup Coordinator="RINCON_A" ID="RINCON_A:5"><ZoneGroupMember UUID="RINCON_A" ZoneName="IOI"/></ZoneGroup>
          <ZoneGroup ID="RINCON_B:9" Coordinator="RINCON_B"><ZoneGroupMember UUID="RINCON_B" ZoneName="IOI 2"/></ZoneGroup>
        </ZoneGroups></ZoneGroupState>
    """.trimIndent()

    private val intactXml = """
        <ZoneGroups><ZoneGroup Coordinator="RINCON_A" ID="RINCON_A:6">
          <ZoneGroupMember UUID="RINCON_A" ZoneName="IOI"/>
          <ZoneGroupMember UUID="RINCON_B" ZoneName="IOI 2"></ZoneGroupMember>
        </ZoneGroup></ZoneGroups>
    """.trimIndent()

    @Test fun readsTheCoordinatorsCurrentMembers() {
        assertEquals(setOf("RINCON_A"), ZoneGroups.membersOf(brokenXml, "RINCON_A"))
        assertEquals(setOf("RINCON_B"), ZoneGroups.membersOf(brokenXml, "RINCON_B"))
        assertEquals(setOf("RINCON_A", "RINCON_B"), ZoneGroups.membersOf(intactXml, "RINCON_A"))
    }

    @Test fun satellitesAreNotMembers() {
        val pair = """<ZoneGroups><ZoneGroup Coordinator="RINCON_P" ID="x"><ZoneGroupMember UUID="RINCON_P" ZoneName="P"><Satellite UUID="RINCON_S" ZoneName="P"/></ZoneGroupMember></ZoneGroup></ZoneGroups>"""
        assertEquals(setOf("RINCON_P"), ZoneGroups.membersOf(pair, "RINCON_P"))
    }

    /** Coordinator not leading any group (it joined someone else, or the
     *  answer was garbage): unknown, so the monitor does nothing. */
    @Test fun unknownCoordinatorIsNull() {
        assertNull(ZoneGroups.membersOf(brokenXml, "RINCON_GONE"))
        assertNull(ZoneGroups.membersOf("", "RINCON_A"))
    }

    @Test fun missingMembersAreTheWantedOnesNotInTheGroup() {
        val wanted = listOf(ioi, ioi2)
        assertEquals(listOf("RINCON_B"), SpeakerGroups.missing(wanted, setOf("RINCON_A")).map { it.uuid })
        assertEquals(emptyList<String>(), SpeakerGroups.missing(wanted, setOf("RINCON_A", "RINCON_B")).map { it.uuid })
        // A speaker that isn't part of a wanted group is never pulled in.
        assertEquals(emptyList<String>(), SpeakerGroups.missing(listOf(ioi), setOf("RINCON_A")).map { it.uuid })
    }

    @Test fun fallsBackToNameWithoutUuid() {
        val m = mapOf("IOI" to ioi)
        assertEquals("IOI", SpeakerGroups.find(m, "", "IOI")?.name)
        assertNull(SpeakerGroups.find(m, "RINCON_GONE", "Nope"))
    }
}
