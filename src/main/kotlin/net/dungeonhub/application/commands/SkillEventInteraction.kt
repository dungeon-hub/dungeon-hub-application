package net.dungeonhub.application.commands

import dev.kord.common.entity.ButtonStyle
import dev.kord.core.behavior.interaction.respondEphemeral
import dev.kord.core.behavior.interaction.response.respond
import dev.kord.core.entity.interaction.ButtonInteraction
import dev.kord.core.event.interaction.GuildButtonInteractionCreateEvent
import dev.kord.core.event.interaction.GuildSelectMenuInteractionCreateEvent
import dev.kord.rest.builder.component.SelectOptionBuilder
import dev.kord.rest.builder.message.actionRow
import dev.kordex.core.extensions.Extension
import dev.kordex.core.extensions.event
import net.dungeonhub.application.enums.EmbedColor
import net.dungeonhub.application.events.SkillEventEmbeds
import net.dungeonhub.application.events.SkillEventService
import net.dungeonhub.application.loader.LoadExtension
import net.dungeonhub.application.service.ApplicationService
import net.dungeonhub.application.service.addEmbed
import net.dungeonhub.application.service.color
import net.dungeonhub.connection.DiscordUserConnection
import net.dungeonhub.connection.SkillEventConnection
import net.dungeonhub.enums.SkillEventStatus
import net.dungeonhub.hypixel.connection.HypixelApiConnection
import net.dungeonhub.model.skill_event.SkillEventJoinModel
import net.dungeonhub.model.skill_event.SkillEventModel
import net.dungeonhub.model.skill_event.SkillEventParticipantModel
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.UUID

/**
 * Handles the buttons and select menus of the skill event announcement messages
 * (`event_join`, `event_leave`, `event_leaderboard`, `event_join_profile`, `event_profile`).
 * Events are created and managed through the dashboard; users participate through these
 * components.
 *
 * Clicking join opens a profile picker: joining requires selecting the SkyBlock profile to
 * compete with. Clicking join while already joined opens the management menu of the participant
 * while the event is still scheduled: change the profile or leave the event.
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

        event<GuildSelectMenuInteractionCreateEvent> {
            check {
                failIfNot {
                    event.interaction.componentId.startsWith("event_join_profile:") ||
                            event.interaction.componentId.startsWith("event_profile:")
                }
            }

            action {
                // acknowledge the selection immediately so slow API calls cannot exceed the
                // interaction response deadline
                val response = event.interaction.deferEphemeralResponse()

                val parts = event.interaction.componentId.split(":")
                val eventId = parts.getOrNull(1)?.toLongOrNull() ?: return@action
                val joining = parts[0] == "event_join_profile"
                val userId = event.interaction.user.id.value.toLong()
                val profileId = event.interaction.values.firstOrNull()
                    ?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return@action

                val guildId = event.interaction.guild.id.value.toLong()
                val connection = SkillEventConnection[guildId].authenticated()

                val skillEvent = connection.getById(eventId)

                if (skillEvent == null) {
                    response.respond { addEmbed {
                        color(EmbedColor.Negative)
                        description = "Couldn't load the event. Please try again later."
                    } }
                    return@action
                }

                if (!skillEvent.startAt.isAfter(Instant.now())) {
                    response.respond { addEmbed {
                        color(EmbedColor.Negative)
                        description = "This event has already started."
                    } }
                    return@action
                }

                if (joining) {
                    val participant = connection.joinEvent(
                        eventId, SkillEventJoinModel(userId = userId, profileId = profileId)
                    )

                    if (participant == null) {
                        response.respond { addEmbed {
                            color(EmbedColor.Negative)
                            description = "Couldn't join the event. The event may have already started."
                        } }
                        return@action
                    }

                    response.respond { addEmbed {
                        color(EmbedColor.Positive)
                        description = "You joined `${participant.event.name}` with the selected SkyBlock profile! Good luck!"
                    } }
                    return@action
                }

                val participant = connection.selectProfile(eventId, userId, profileId)

                if (participant == null) {
                    response.respond { addEmbed {
                        color(EmbedColor.Negative)
                        description = "Couldn't select the profile. The event may have already started."
                    } }
                    return@action
                }

                response.respond { addEmbed {
                    color(EmbedColor.Positive)
                    description = "You will compete with the selected SkyBlock profile in this event."
                } }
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

        val participant = connection.getParticipants(eventId)
            ?.firstOrNull { it.user.id == userId }

        if (participant != null) {
            if (event.status == SkillEventStatus.Scheduled) {
                showProfilePicker(interaction, event, participant, joining = false)
            } else {
                interaction.respondEphemeral { addEmbed {
                    color(EmbedColor.Information)
                    description = "You already joined `${event.name}`. The profile can no longer be changed."
                } }
            }
            return
        }

        if (event.status != SkillEventStatus.Scheduled) {
            interaction.respondEphemeral { addEmbed {
                    color(EmbedColor.Negative)
                    description = "This event can't be joined anymore."
                } }
            return
        }

        // joining requires picking a profile up front
        showProfilePicker(interaction, event, null, joining = true)
    }

    /**
     * Shows the profile picker of an event. When [joining] is true, picking a profile joins the
     * event with it; otherwise it changes the profile of an existing participant. The management
     * menu ([joining] = false) additionally offers leaving the event. Only available while the
     * event is still scheduled; the server rejects joins and profile changes afterwards as well.
     */
    private suspend fun showProfilePicker(interaction: ButtonInteraction, event: SkillEventModel,
                                          participant: SkillEventParticipantModel?, joining: Boolean) {
        val userId = interaction.user.id.value.toLong()
        val uuid = participant?.uuid
            ?: DiscordUserConnection.authenticated().getLinkedById(userId)?.minecraftId ?: return

        val profiles = try {
            HypixelApiConnection().getSkyblockProfiles(uuid).valueOrNull
        } catch (exception: Exception) {
            logger.warn("Couldn't load SkyBlock profiles of $uuid.", exception)
            null
        }

        if (profiles == null || profiles.profiles.isEmpty()) {
            interaction.respondEphemeral {
                addEmbed {
                    color(EmbedColor.Negative)
                    description = "Couldn't load your SkyBlock profiles. Please try again later."
                }
            }
            return
        }

        val options = profiles.profiles.take(25).map { profile ->
            SelectOptionBuilder(
                profile.cuteName ?: profile.profileId.toString(),
                profile.profileId.toString()
            ).apply {
                default = participant?.selectedProfileId == profile.profileId
                if (profile.selected == true) {
                    description = "Hypixel selected profile"
                }
            }
        }.toMutableList()

        interaction.respondEphemeral {
            addEmbed {
                color(EmbedColor.Information)
                description = if (joining) {
                    "Pick the SkyBlock profile you want to compete with in `${event.name}`:"
                } else {
                    "Manage your participation in `${event.name}`:\n" +
                            "Pick the SkyBlock profile you want to compete with or leave the event."
                }
            }

            actionRow {
                stringSelect(if (joining) "event_join_profile:${event.id}" else "event_profile:${event.id}") {
                    placeholder = "Select your SkyBlock profile"
                    this.options = options
                }
            }

            if (!joining) {
                actionRow {
                    interactionButton(ButtonStyle.Danger, "event_leave:${event.id}") {
                        label = "Leave event"
                    }
                }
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

        if (event.status != SkillEventStatus.Scheduled) {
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
            SkillEventStatus.Scheduled -> ApplicationService.embed.apply {
                color(EmbedColor.Information)
                description = "This event hasn't started yet."
            }

            SkillEventStatus.Cancelled -> ApplicationService.embed.apply {
                color(EmbedColor.Information)
                description = "This event was cancelled."
            }

            SkillEventStatus.Active -> SkillEventEmbeds.buildProvisionalLeaderboard(event)
            SkillEventStatus.Finished -> {
                val participants = connection.getParticipants(event.id)

                if (participants == null) {
                    ApplicationService.embed.apply {
                        color(EmbedColor.Negative)
                        description = "Couldn't load the leaderboard. Please try again later."
                    }
                } else {
                    SkillEventEmbeds.buildFinalLeaderboard(event, participants)
                }
            }
        }

        interaction.respondEphemeral { embeds = mutableListOf(embed) }
    }
}
