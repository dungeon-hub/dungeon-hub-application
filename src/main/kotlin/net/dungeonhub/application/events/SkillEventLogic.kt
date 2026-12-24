package net.dungeonhub.application.events

import net.dungeonhub.enums.SkillEventResultStatus
import net.dungeonhub.hypixel.entities.skyblock.KnownSkill
import net.dungeonhub.hypixel.entities.skyblock.SkyblockProfiles
import net.dungeonhub.model.skill_event.SkillEventParticipantModel
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Pure business logic of the skill event system: snapshot tolerance checks, XP gain calculation
 * and leaderboard ranking.
 *
 * All functions are deterministic and free of side effects so they can be unit tested
 * with controlled timestamps.
 */
object SkillEventLogic {
    /**
     * Checks whether a profile snapshot is close enough to an event boundary (start or end)
     * to be used for XP comparison.
     *
     * The snapshot must lie within `[boundary - tolerance, boundary + tolerance]`. Snapshots
     * outside of this window are rejected because using them would either include XP gained
     * before the event (starting snapshot too old) or miss a significant part of the event.
     */
    fun isWithinSnapshotTolerance(snapshotTime: Instant, boundary: Instant, tolerance: Duration): Boolean {
        return !snapshotTime.isBefore(boundary.minus(tolerance))
                && !snapshotTime.isAfter(boundary.plus(tolerance))
    }

    /** The result of an XP gain calculation. */
    sealed interface XpGainResult {
        /** The XP gain is valid and the participant can be ranked. */
        data class Gained(val amount: Double) : XpGainResult

        /** The XP gain is negative. This indicates inconsistent data (for example a profile
         * change or an API inconsistency) and the result must not be ranked. */
        data class NegativeGain(val amount: Double) : XpGainResult

        /** No starting XP is available, so no gain can be calculated. */
        data object MissingStartingXp : XpGainResult

        /** No ending XP is available, so no gain can be calculated. */
        data object MissingEndingXp : XpGainResult
    }

    /**
     * Calculates the gained XP of an event as `endingXp - startingXp`.
     *
     * Missing values and negative gains are reported explicitly instead of producing
     * misleading leaderboard entries. Identical XP values result in a gain of `0.0`.
     */
    fun calculateXpGain(startingXp: Double?, endingXp: Double?): XpGainResult = when {
        startingXp == null -> XpGainResult.MissingStartingXp
        endingXp == null -> XpGainResult.MissingEndingXp
        endingXp - startingXp < 0 -> XpGainResult.NegativeGain(endingXp - startingXp)
        else -> XpGainResult.Gained(endingXp - startingXp)
    }

    /**
     * Picks the profile whose skill XP is used as the starting point of an event.
     *
     * Prefers the participant's preferred (primary) profile when it exists in the snapshot,
     * then the selected profile, then the first available profile.
     *
     * @return the id of the chosen profile, or `null` when the player has no profiles at all.
     */
    fun resolveStartProfileId(profiles: SkyblockProfiles, preferredProfileId: UUID?): UUID? {
        if (profiles.profiles.isEmpty()) return null

        preferredProfileId?.let { preferred ->
            profiles.profiles.firstOrNull { it.profileId == preferred }?.let { return it.profileId }
        }

        return profiles.profiles.firstOrNull { it.selected == true }?.profileId
            ?: profiles.profiles.first().profileId
    }

    /**
     * Extracts the XP of [skill] of a player from a profile snapshot.
     *
     * The XP is read from the underlying skill experience values of the member, not from
     * displayed skill levels. A member without an entry for the skill is treated as having
     * `0.0` XP in it.
     *
     * @return the skill XP, or `null` when the profile or the player as a current member of it
     *   could not be found in the snapshot. Callers must treat `null` as missing data instead
     *   of a score of zero.
     */
    fun extractSkillXp(
        profiles: SkyblockProfiles,
        profileId: UUID,
        uuid: UUID,
        skill: KnownSkill
    ): Double? {
        val profile = profiles.profiles.firstOrNull { it.profileId == profileId } ?: return null
        val member = profile.getCurrentMember(uuid) ?: return null

        return member.playerData.experience?.get(skill) ?: 0.0
    }

    /** A participant with their final rank on a leaderboard. Ranks start at 1. */
    data class RankedParticipant(val participant: SkillEventParticipantModel, val rank: Int)

    /** The split result of a leaderboard: ranked participants and participants without a rank. */
    data class LeaderboardResult(
        val ranked: List<RankedParticipant>,
        val notRanked: List<SkillEventParticipantModel>
    )

    /**
     * Ranks the participants of a finished event by their gained XP in descending order.
     *
     * Only participants with a valid [SkillEventResultStatus.OK] result are ranked. Ties are
     * broken deterministically by the Discord user id so the order is stable. Participants with
     * incomplete, invalid or pending results are returned separately in [LeaderboardResult.notRanked]
     * so they are not silently dropped.
     */
    fun rankParticipants(participants: List<SkillEventParticipantModel>): LeaderboardResult {
        val ranked = participants
            .filter { it.resultStatus == SkillEventResultStatus.OK && it.gainedXp != null }
            .sortedWith(compareByDescending<SkillEventParticipantModel> { it.gainedXp }.thenBy { it.user.id })
            .mapIndexed { index, participant -> RankedParticipant(participant, index + 1) }

        val notRanked = participants
            .filter { it.resultStatus != SkillEventResultStatus.OK || it.gainedXp == null }
            .sortedWith(compareBy<SkillEventParticipantModel> { it.resultStatus }.thenBy { it.user.id })

        return LeaderboardResult(ranked, notRanked)
    }
}
