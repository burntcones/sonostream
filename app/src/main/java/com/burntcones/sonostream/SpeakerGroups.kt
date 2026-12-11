package com.burntcones.sonostream

/**
 * Aux groups speakers itself so staff never need the Sonos app.
 *
 * IOI, 2026-12-11: a power cut dropped the second Era 100 out of its Sonos group.
 * It came back as a separate room, staff ticked both rooms, and Aux sent the
 * file to each speaker independently: two clocks, badly out of sync. Sonos only
 * syncs speakers that share a group, so when more than one speaker is ticked,
 * Aux now joins them to one coordinator (SetAVTransportURI `x-rincon:<uuid>`
 * on each member) and plays through that coordinator alone.
 */
object SpeakerGroups {
    /** An existing group keeps its coordinator (moving it would break that
     *  group); otherwise the first selected speaker leads. */
    fun pickCoordinator(selected: List<SonosSpeaker>): SonosSpeaker? =
        selected.maxByOrNull { it.groupMemberUuids.size }

    /** Speakers to join to [coordinator]: everything selected that isn't the
     *  coordinator or already in its group. */
    fun toJoin(selected: List<SonosSpeaker>, coordinator: SonosSpeaker): List<SonosSpeaker> =
        selected
            .filter { it.uuid.isNotEmpty() && it.uuid != coordinator.uuid && it.uuid !in coordinator.groupMemberUuids }
            .distinctBy { it.uuid }

    fun joinUri(coordinator: SonosSpeaker) = "x-rincon:${coordinator.uuid}"

    /** True once [entry] (the coordinator after a re-read of the topology)
     *  lists every speaker we asked to join. */
    fun isFormed(entry: SonosSpeaker?, joined: List<SonosSpeaker>): Boolean =
        entry != null && entry.groupMemberUuids.containsAll(joined.map { it.uuid })

    /** Speakers of a wanted group that are not in it right now. A
     *  single-speaker "group" never pulls anything in. */
    fun missing(wanted: List<SonosSpeaker>, current: Set<String>): List<SonosSpeaker> =
        if (wanted.size < 2) emptyList() else wanted.filter { it.uuid !in current }

    /** Look a speaker up by UUID first: its name changes whenever its group
     *  does ("IOI" <-> "IOI + IOI 2"), its UUID never does. */
    fun find(speakers: Map<String, SonosSpeaker>, uuid: String, name: String): SonosSpeaker? =
        speakers.values.firstOrNull { uuid.isNotEmpty() && it.uuid == uuid } ?: speakers[name]
}
