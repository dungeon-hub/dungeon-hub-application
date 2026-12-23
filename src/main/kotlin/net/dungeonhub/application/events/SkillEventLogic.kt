package net.dungeonhub.application.events

import net.dungeonhub.hypixel.entities.skyblock.KnownSkill
import net.dungeonhub.hypixel.entities.skyblock.SkyblockProfiles
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Pure business logic of the skill event system: input parsing and validation, snapshot
 * tolerance checks, XP gain calculation and leaderboard ranking.
 *
 * All functions are deterministic and free of side effects so they can be unit tested
 * with controlled timestamps.
 */
object SkillEventLogic {
    const val MAX_EVENT_NAME_LENGTH = 100

    /** Upper bound for the configurable event duration. */
    val MAX_EVENT_DURATION: Duration = Duration.ofDays(30)

    private val durationPattern = Regex("^(\\d+)([mhd])$")

    /**
     * Parses a duration of the form `<amount><unit>` where unit is `m` (minutes), `h` (hours)
     * or `d` (days), for example `30m`, `12h`, `1d` or `7d`.
     *
     * @return the parsed duration, or `null` if the input has an unsupported format.
     */
    fun parseDuration(input: String): Duration? {
        val match = durationPattern.matchEntire(input.trim()) ?: return null
        val amount = match.groupValues[1].toLongOrNull() ?: return null

        return try {
            Duration.ofMinutes(amount * when (match.groupValues[2]) {
                "m" -> 1
                "h" -> 60
                else -> 1440
            })
        } catch (_: ArithmeticException) {
            null
        }
    }

    /**
     * Parses the scheduled start of an event. Accepts the literal `now` or an ISO-8601
     * timestamp such as `2025-01-01T18:00:00Z`.
     *
     * @return the parsed start time in UTC, or `null` if the input could not be parsed.
     */
    fun parseStart(input: String, now: Instant): Instant? {
        val trimmed = input.trim()

        if (trimmed.equals("now", ignoreCase = true)) return now

        return try {
            Instant.parse(trimmed)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Resolves a skill name to a [KnownSkill]. Only non-cosmetic skills are supported as they
     * represent actual gameplay progression.
     */
    fun parseSkill(input: String): KnownSkill? {
        return KnownSkill.entries.firstOrNull {
            it.name.equals(input.trim(), ignoreCase = true) && !it.cosmetic
        }
    }

    /**
     * Validates a new event configuration.
     *
     * @param nameTaken whether another scheduled or active event with the same name exists in the guild.
     * @return a list of human-readable validation errors. Empty when the configuration is valid.
     */
    fun validateNewEvent(
        name: String,
        skill: KnownSkill?,
        startAt: Instant,
        endAt: Instant,
        now: Instant,
        nameTaken: Boolean
    ): List<String> {
        val errors = mutableListOf<String>()

        if (name.isBlank()) {
            errors.add("The event name must not be empty.")
        } else if (name.length > MAX_EVENT_NAME_LENGTH) {
            errors.add("The event name must not be longer than $MAX_EVENT_NAME_LENGTH characters.")
        }

        if (nameTaken) {
            errors.add("An active or scheduled event with the name `$name` already exists.")
        }

        if (skill == null) {
            errors.add("The given skill is not supported.")
        }

        if (startAt.isBefore(now)) {
            errors.add("The start time must not be in the past.")
        }

        if (!endAt.isAfter(startAt)) {
            errors.add("The end time must be after the start time.")
        } else if (Duration.between(startAt, endAt) > MAX_EVENT_DURATION) {
            errors.add("The event duration must not be longer than ${MAX_EVENT_DURATION.toDays()} days.")
        }

        return errors
    }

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
    data class RankedParticipant(val participant: SkillEventParticipant, val rank: Int)

    /** The split result of a leaderboard: ranked participants and participants without a rank. */
    data class LeaderboardResult(
        val ranked: List<RankedParticipant>,
        val notRanked: List<SkillEventParticipant>
    )

    /**
     * Ranks the participants of a finished event by their gained XP in descending order.
     *
     * Only participants with a valid [SkillEventResultStatus.OK] result are ranked. Ties are
     * broken deterministically by the Discord user id so the order is stable. Participants with
     * incomplete, invalid or pending results are returned separately in [LeaderboardResult.notRanked]
     * so they are not silently dropped.
     */
    fun rankParticipants(participants: List<SkillEventParticipant>): LeaderboardResult {
        val ranked = participants
            .filter { it.resultStatus == SkillEventResultStatus.OK && it.gainedXp != null }
            .sortedWith(compareByDescending<SkillEventParticipant> { it.gainedXp }.thenBy { it.userId })
            .mapIndexed { index, participant -> RankedParticipant(participant, index + 1) }

        val notRanked = participants
            .filter { it.resultStatus != SkillEventResultStatus.OK || it.gainedXp == null }
            .sortedWith(compareBy<SkillEventParticipant> { it.resultStatus }.thenBy { it.userId })

        return LeaderboardResult(ranked, notRanked)
    }
}
