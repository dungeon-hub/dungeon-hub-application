package net.dungeonhub.application.events

import net.dungeonhub.enums.SkillEventResultStatus
import net.dungeonhub.enums.SkillEventType
import net.dungeonhub.hypixel.entities.skyblock.KnownSkill
import net.dungeonhub.hypixel.entities.skyblock.SkyblockProfiles
import net.dungeonhub.model.skill_event.SkillEventParticipantModel
import java.util.UUID

/**
 * Pure business logic of the skill event system: XP gain calculation and leaderboard ranking.
 *
 * All functions are deterministic and free of side effects so they can be unit tested
 * with controlled timestamps.
 */
object SkillEventLogic {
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
     * Picks the profile whose skill XP is used for an event.
     *
     * Prefers the participant's [selectedProfileId] when it exists in the snapshot, then the
     * primary profile of the linked Discord account, then the selected profile, then the first
     * available profile. The bot persists the result as the participant's selected profile when
     * the event starts, so the choice stays frozen afterwards.
     *
     * @return the id of the chosen profile, or `null` when the player has no profiles at all.
     */
    fun resolveProfileId(profiles: SkyblockProfiles, selectedProfileId: UUID?, primaryProfileId: UUID?): UUID? {
        if (profiles.profiles.isEmpty()) return null

        selectedProfileId?.let { selected ->
            profiles.profiles.firstOrNull { it.profileId == selected }?.let { return it.profileId }
        }

        primaryProfileId?.let { primary ->
            profiles.profiles.firstOrNull { it.profileId == primary }?.let { return it.profileId }
        }

        return profiles.profiles.firstOrNull { it.selected == true }?.profileId
            ?: profiles.profiles.first().profileId
    }

    /**
     * Extracts the XP of the skill of [skillType] of a player from a profile snapshot.
     *
     * The event type is resolved to the hypixel-wrapper skill with a `when` expression, so future
     * event types only need one additional branch here.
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
        skillType: SkillEventType
    ): Double? {
        val skill = when (skillType) {
            SkillEventType.CombatSkill -> KnownSkill.Combat
            SkillEventType.CarpentrySkill -> KnownSkill.Carpentry
            SkillEventType.ForagingSkill -> KnownSkill.Foraging
            SkillEventType.TamingSkill -> KnownSkill.Taming
            SkillEventType.EnchantingSkill -> KnownSkill.Enchanting
            SkillEventType.FarmingSkill -> KnownSkill.Farming
            SkillEventType.MiningSkill -> KnownSkill.Mining
            SkillEventType.AlchemySkill -> KnownSkill.Alchemy
            SkillEventType.FishingSkill -> KnownSkill.Fishing
        }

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
     * Only participants with a valid [SkillEventResultStatus.Ok] result are ranked. Ties are
     * broken deterministically by the Discord user id so the order is stable. Participants with
     * incomplete, invalid or pending results are returned separately in [LeaderboardResult.notRanked]
     * so they are not silently dropped.
     */
    fun rankParticipants(participants: List<SkillEventParticipantModel>): LeaderboardResult {
        val ranked = participants
            .filter { it.resultStatus == SkillEventResultStatus.Ok && gainedXp(it) != null }
            .sortedWith(compareByDescending<SkillEventParticipantModel> { gainedXp(it) }.thenBy { it.user.id })
            .mapIndexed { index, participant -> RankedParticipant(participant, index + 1) }

        val notRanked = participants
            .filter { it.resultStatus != SkillEventResultStatus.Ok || gainedXp(it) == null }
            .sortedWith(compareBy<SkillEventParticipantModel> { it.resultStatus }.thenBy { it.user.id })

        return LeaderboardResult(ranked, notRanked)
    }

    /** The gained XP of a participant, derived from their starting and ending XP. */
    fun gainedXp(participant: SkillEventParticipantModel): Double? {
        val startingXp = participant.startingXp ?: return null
        val endingXp = participant.endingXp ?: return null

        return endingXp - startingXp
    }
}
