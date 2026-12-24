package net.dungeonhub.application.commands

import dev.kord.core.behavior.interaction.respondEphemeral
import dev.kord.core.entity.interaction.ButtonInteraction
import dev.kord.core.event.interaction.GuildButtonInteractionCreateEvent
import dev.kord.rest.builder.message.EmbedBuilder
import dev.kordex.core.extensions.Extension
import dev.kordex.core.extensions.event
import net.dungeonhub.application.enums.EmbedColor
import net.dungeonhub.application.events.SkillEventLogic
import net.dungeonhub.application.events.SkillEventService
import net.dungeonhub.application.loader.LoadExtension
import net.dungeonhub.application.service.ApplicationService
import net.dungeonhub.application.service.addEmbed
import net.dungeonhub.application.service.color
import net.dungeonhub.connection.DiscordUserConnection
import net.dungeonhub.connection.SkillEventConnection
import net.dungeonhub.enums.SkillEventStatus
import net.dungeonhub.model.skill_event.SkillEventJoinModel
import net.dungeonhub.model.skill_event.SkillEventModel
import net.dungeonhub.model.skill_event.SkillEventParticipantModel
import net.dungeonhub.mojang.connection.MojangConnection
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.Locale

/**
 * Handles the buttons of the skill event announcement messages (`/event_join`, `/event_leave`,
 * `/event_leaderboard`). Events are created and managed through the dashboard; users participate
 * through these buttons.
 */
@LoadExtension
class SkillEventInteraction : Extension() {
    override val name = "skill-event-interaction"
    private val logger = LoggerFactory.getLogger(SkillEventInteraction::class.java)

    override suspend fun setup() {
        event<GuildButtonInteractionCreateEvent> {
            check {
                failIfNot { event.interaction.componentId.startsWith("event_") }
            }

            action {
                val parts = event.interaction.componentId.split(":")
                val eventId = parts.getOrNull(1)?.toLongOrNull() ?: return@action
                val guildId = event.interaction.guild.id.value.toLong()
                val connection = SkillEventConnection[guildId].authenticated()

                when (parts[0]) {
                    "event_join" -> handleJoin(event.interaction, connection, eventId)
                    "event_leave" -> handleLeave(event.interaction, connection, eventId)
                    "event_leaderboard" -> handleLeaderboard(event.interaction, connection, eventId)
                }
            }
        }
    }

    private suspend fun handleJoin(interaction: ButtonInteraction, connection: SkillEventConnection, eventId: Long) {
        val userId = interaction.user.id.value.toLong()

        val linkedUser = DiscordUserConnection.authenticated().getLinkedById(userId)

        if (linkedUser?.minecraftId == null) {
            interaction.respondEphemeral {
                addEmbed {
                    color(EmbedColor.Negative)
                    description = "Please link your ingame account with `/link` before joining an event."
                }
            }
            return
        }

        val event = connection.getById(eventId)

        if (event == null) {
            interaction.respondEphemeral { addEmbed {
                    color(EmbedColor.Negative)
                    description = "Couldn't load the event. Please try again later."
                } }
            return
        }

        if (event.status != SkillEventStatus.SCHEDULED) {
            interaction.respondEphemeral { addEmbed {
                    color(EmbedColor.Negative)
                    description = "This event can't be joined anymore."
                } }
            return
        }

        val participant = connection.joinEvent(eventId, SkillEventJoinModel(userId = userId))

        if (participant == null) {
            interaction.respondEphemeral {
                addEmbed {
                    color(EmbedColor.Negative)
                    description = "Couldn't join the event. You may have already joined it."
                }
            }
            return
        }

        interaction.respondEphemeral {
            addEmbed {
                color(EmbedColor.Positive)
                description = "You joined `${event.name}`! Good luck!"
            }
        }
    }

    private suspend fun handleLeave(interaction: ButtonInteraction, connection: SkillEventConnection, eventId: Long) {
        val userId = interaction.user.id.value.toLong()

        val event = connection.getById(eventId)

        if (event == null) {
            interaction.respondEphemeral { addEmbed {
                    color(EmbedColor.Negative)
                    description = "Couldn't load the event. Please try again later."
                } }
            return
        }

        if (event.status != SkillEventStatus.SCHEDULED) {
            interaction.respondEphemeral { addEmbed {
                    color(EmbedColor.Negative)
                    description = "You can only leave an event before it starts."
                } }
            return
        }

        val participant = connection.leaveEvent(eventId, SkillEventJoinModel(userId = userId))

        if (participant == null) {
            interaction.respondEphemeral { addEmbed {
                    color(EmbedColor.Negative)
                    description = "Couldn't leave the event. You may not have joined it."
                } }
            return
        }

        interaction.respondEphemeral {
            addEmbed {
                color(EmbedColor.Positive)
                description = "You left `${event.name}`."
            }
        }
    }

    private suspend fun handleLeaderboard(interaction: ButtonInteraction, connection: SkillEventConnection, eventId: Long) {
        val event = connection.getById(eventId)

        if (event == null) {
            interaction.respondEphemeral { addEmbed {
                    color(EmbedColor.Negative)
                    description = "Couldn't load the event. Please try again later."
                } }
            return
        }

        val embed = when (event.status) {
            SkillEventStatus.SCHEDULED -> ApplicationService.embed.apply {
                color(EmbedColor.Information)
                description = "This event hasn't started yet."
            }

            SkillEventStatus.CANCELLED -> ApplicationService.embed.apply {
                color(EmbedColor.Information)
                description = "This event was cancelled."
            }

            SkillEventStatus.ACTIVE -> buildProvisionalLeaderboard(event)
            SkillEventStatus.FINISHED -> buildFinalLeaderboard(connection, event)
        }

        interaction.respondEphemeral { embeds = mutableListOf(embed) }
    }

    private suspend fun buildFinalLeaderboard(connection: SkillEventConnection, event: SkillEventModel): EmbedBuilder {
        val result = SkillEventLogic.rankParticipants(connection.getParticipants(event.id).orEmpty())

        val embed = ApplicationService.embed
        embed.title = "Leaderboard | ${event.name}"
        embed.color(EmbedColor.Default)
        embed.description = "${event.skill} event • ended ${discordTimestamp(event.endAt)}"

        if (result.ranked.isEmpty()) {
            embed.description += "\nNo valid results."
        }

        result.ranked.take(MAX_RANKED_ENTRIES).forEach { entry ->
            val participant = entry.participant

            embed.field("#${entry.rank}", false) {
                "${playerLabel(participant)} — +${formatXp(participant.gainedXp!!)} XP " +
                        "(${formatXp(participant.startingXp!!)} → ${formatXp(participant.endingXp!!)})"
            }
        }

        if (result.ranked.size > MAX_RANKED_ENTRIES) {
            embed.field("More", false) { "and ${result.ranked.size - MAX_RANKED_ENTRIES} more participants." }
        }

        if (result.notRanked.isNotEmpty()) {
            embed.field("Not ranked", false) {
                val entries = result.notRanked.take(10).joinToString("\n") { participant ->
                    "<@${participant.user.id}> (${participant.resultStatus}" +
                            "${participant.resultReason?.let { " – $it" } ?: ""})"
                }

                if (result.notRanked.size > 10) {
                    "$entries\n... and ${result.notRanked.size - 10} more."
                } else {
                    entries
                }
            }
        }

        return embed
    }

    private suspend fun buildProvisionalLeaderboard(event: SkillEventModel): EmbedBuilder {
        val entries = SkillEventService.getProvisionalEntries(event)

        val embed = ApplicationService.embed
        embed.title = "Provisional Leaderboard | ${event.name}"
        embed.color(EmbedColor.Default)
        embed.description = "Provisional standings — the final leaderboard is calculated " +
                "when the event ends ${discordTimestamp(event.endAt)}."

        if (entries.isEmpty()) {
            embed.description += "\nNo provisional results yet."
        }

        entries.take(MAX_RANKED_ENTRIES).forEachIndexed { index, (participant, gainedXp) ->
            embed.field("#${index + 1}", false) {
                "${playerLabel(participant)} — +${formatXp(gainedXp)} XP"
            }
        }

        return embed
    }

    private fun playerLabel(participant: SkillEventParticipantModel): String {
        val ign = try {
            MojangConnection.getNameByUUID(participant.uuid)
        } catch (exception: Exception) {
            logger.debug("Couldn't resolve ingame name of ${participant.uuid}.", exception)
            null
        }

        return if (ign != null) "$ign (<@${participant.user.id}>)" else "<@${participant.user.id}>"
    }

    private fun formatXp(xp: Double): String {
        return String.format(Locale.US, "%,d", xp.toLong())
    }

    private fun discordTimestamp(instant: Instant): String {
        return "<t:${instant.epochSecond}:F>"
    }

    companion object {
        private const val MAX_RANKED_ENTRIES = 15
    }
}
