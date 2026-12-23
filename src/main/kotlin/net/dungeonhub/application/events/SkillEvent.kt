package net.dungeonhub.application.events

import net.dungeonhub.hypixel.entities.skyblock.KnownSkill
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The lifecycle status of a [SkillEvent].
 *
 * - [SCHEDULED]: the event was created but has not started yet. Participants can still join or leave.
 * - [ACTIVE]: the event is running. Starting XP has been captured for the participants.
 * - [FINISHED]: the event has ended and the final results are available.
 * - [CANCELLED]: the event was cancelled before it finished and no results are produced.
 */
enum class SkillEventStatus {
    SCHEDULED,
    ACTIVE,
    FINISHED,
    CANCELLED
}

/**
 * A temporary competition in which participants compete to gain the most experience
 * in a specific Hypixel SkyBlock skill between [startAt] and [endAt].
 *
 * All timestamps are stored in UTC. Events are scoped to a single Discord server ([guildId]).
 *
 * @param id unique identifier of the event.
 * @param guildId the Discord server the event belongs to.
 * @param name the display name of the event. Unique among scheduled and active events of a server.
 * @param skill the Hypixel SkyBlock skill the participants compete in.
 * @param status the current lifecycle status of the event.
 * @param createdAt the point in time the event was created.
 * @param startAt the scheduled start of the event. Starting XP is captured around this point in time.
 * @param endAt the scheduled end of the event. Ending XP is captured around this point in time.
 * @param createdBy the Discord user id of the administrator that created the event.
 * @param discordEventId the id of the native Discord server event that was created for this
 *   event, if the integration succeeded.
 */
class SkillEvent(
    val id: UUID,
    val guildId: Long,
    val name: String,
    val skill: KnownSkill,
    val status: SkillEventStatus,
    val createdAt: Instant,
    val startAt: Instant,
    val endAt: Instant,
    val createdBy: Long,
    val discordEventId: Long? = null
) {
    val duration: Duration
        get() = Duration.between(startAt, endAt)
}
