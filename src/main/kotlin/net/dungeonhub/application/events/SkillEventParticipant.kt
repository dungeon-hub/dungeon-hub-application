package net.dungeonhub.application.events

import java.time.Instant
import java.util.UUID

/**
 * The finalization state of a participant's event result.
 *
 * - [PENDING]: the event has not finished yet, no final result exists.
 * - [OK]: starting and ending XP could be determined and the gained XP is valid. The participant is ranked.
 * - [INCOMPLETE]: a reliable result could not be calculated because data was missing.
 *   The participant is not ranked.
 * - [INVALID]: the gained XP was negative, which indicates inconsistent data (for example a
 *   profile change or an API inconsistency). The participant is not ranked.
 */
enum class SkillEventResultStatus {
    PENDING,
    OK,
    INCOMPLETE,
    INVALID
}

/**
 * The reason why a participant result is [SkillEventResultStatus.INCOMPLETE] or
 * [SkillEventResultStatus.INVALID].
 */
enum class SkillEventResultReason {
    /** No profile snapshot close enough to the event start could be found. */
    NO_STARTING_SNAPSHOT,

    /** No profile snapshot close enough to the event end could be found. */
    NO_ENDING_SNAPSHOT,

    /** The participant has no starting XP because the starting capture never succeeded. */
    NO_STARTING_DATA,

    /** The profile used at the start could not be found in the ending snapshot. */
    ENDING_PROFILE_NOT_FOUND,

    /** The participant is not a current member of the compared profile in a snapshot. */
    MEMBER_NOT_FOUND,

    /** The gained XP was negative, so the result is not meaningful. */
    NEGATIVE_XP_GAIN
}

/**
 * A participant of a [SkillEvent], associated with a Discord user and their Hypixel player.
 *
 * The starting and ending captures are written by the event lifecycle. A capture is only written
 * once ([startingSnapshotAt] / [endingSnapshotAt]), which makes repeated lifecycle executions
 * idempotent. Failed capture attempts are recorded through [startingErrorAt] / [endingErrorAt]
 * so that they can be retried after a cooldown instead of hammering the Hypixel API.
 *
 * The finalized result ([gainedXp], [resultStatus], [resultReason]) is persisted so that finished
 * leaderboards stay stable even if the underlying profile snapshots change later.
 *
 * @param eventId the event this participant takes part in.
 * @param userId the Discord user id of the participant.
 * @param uuid the Hypixel player (Minecraft) UUID of the participant.
 * @param preferredProfileId the primary SkyBlock profile of the participant at join time, if set.
 *   Used to pick the profile whose XP is compared at the event start.
 * @param joinedAt the point in time the participant joined the event.
 * @param startingXp the skill XP at the event start, captured from a profile snapshot.
 * @param startingSnapshotAt the timestamp of the profile snapshot the starting XP was read from.
 * @param startingProfileId the profile whose XP is compared for this participant.
 * @param startingErrorAt the last failed starting capture attempt, used for retry cooldown.
 * @param endingXp the skill XP at the event end, captured from a profile snapshot.
 * @param endingSnapshotAt the timestamp of the profile snapshot the ending XP was read from.
 * @param endingErrorAt the last failed ending capture attempt, used for retry cooldown.
 * @param endingError the reason of the last failed ending capture attempt.
 * @param gainedXp the finalized XP gain of the event ([endingXp] - [startingXp]).
 * @param resultStatus the finalized result status of the participant.
 * @param resultReason the reason for an incomplete or invalid result, if any.
 */
class SkillEventParticipant(
    val eventId: UUID,
    val userId: Long,
    val uuid: UUID,
    val preferredProfileId: UUID?,
    val joinedAt: Instant,
    val startingXp: Double? = null,
    val startingSnapshotAt: Instant? = null,
    val startingProfileId: UUID? = null,
    val startingErrorAt: Instant? = null,
    val endingXp: Double? = null,
    val endingSnapshotAt: Instant? = null,
    val endingErrorAt: Instant? = null,
    val endingError: SkillEventResultReason? = null,
    val gainedXp: Double? = null,
    val resultStatus: SkillEventResultStatus = SkillEventResultStatus.PENDING,
    val resultReason: SkillEventResultReason? = null
)
