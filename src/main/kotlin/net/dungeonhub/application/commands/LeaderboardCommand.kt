package net.dungeonhub.application.commands

import dev.kord.common.entity.ButtonStyle
import dev.kord.core.behavior.interaction.response.respond
import dev.kord.core.builder.components.emoji
import dev.kord.core.entity.ReactionEmoji
import dev.kord.core.event.interaction.GuildButtonInteractionCreateEvent
import dev.kord.rest.builder.component.ActionRowBuilder
import dev.kordex.core.annotations.AlwaysPublicResponse
import dev.kordex.core.commands.Arguments
import dev.kordex.core.commands.application.slash.converters.impl.optionalStringChoice
import dev.kordex.core.commands.application.slash.publicSubCommand
import dev.kordex.core.commands.converters.impl.optionalString
import dev.kordex.core.extensions.Extension
import dev.kordex.core.extensions.event
import dev.kordex.core.extensions.publicSlashCommand
import dev.kordex.core.pagination.pages.Page
import dev.kordex.core.utils.getLocale
import net.dungeonhub.application.connection.copy
import net.dungeonhub.application.enums.EmbedColor
import net.dungeonhub.application.enums.HelpTopic
import net.dungeonhub.application.enums.getLeaderboardTitle
import net.dungeonhub.application.enums.readableName
import net.dungeonhub.application.events.SkillEventEmbeds
import net.dungeonhub.application.loader.LoadExtension
import net.dungeonhub.application.service.ApplicationService
import net.dungeonhub.application.service.AutoCompletionService
import net.dungeonhub.application.service.color
import net.dungeonhub.application.service.LeaderboardService
import net.dungeonhub.application.service.StaticMessageService
import net.dungeonhub.connection.CarryTypeConnection
import net.dungeonhub.connection.DiscordServerConnection
import net.dungeonhub.connection.ScoreConnection
import net.dungeonhub.connection.SkillEventConnection
import net.dungeonhub.enums.SkillEventStatus
import net.dungeonhub.enums.ScoreType
import net.dungeonhub.i18n.Translations.Command.Leaderboard
import net.dungeonhub.i18n.Translations.CommonArguments
import net.dungeonhub.model.carry_type.CarryTypeModel

@LoadExtension
class LeaderboardCommand : Extension() {
    override val name = "leaderboard-command"

    @OptIn(AlwaysPublicResponse::class)
    override suspend fun setup() {
        publicSlashCommand {
            name = Leaderboard.name
            description = Leaderboard.description
            allowInDms = false

            publicSubCommand {
                name = Leaderboard.Reputation.name
                description = Leaderboard.Reputation.description

                action {
                    val leaderboardTitle = "Leaderboard | Reputation"

                    val firstPage = DiscordServerConnection.authenticated()
                        .loadReputationLeaderboard(guild?.id?.value!!.toLong(), 0, user.id.value.toLong())

                    if (firstPage == null || firstPage.totalPages == 0) {
                        respond {
                            embeds = mutableListOf(StaticMessageService.getEmptyReputationLeaderboardEmbed(leaderboardTitle))
                        }
                        return@action
                    }

                    respondingPaginator {
                        owner = user

                        for (i in 0..<firstPage.totalPages) {
                            val leaderboardModel = DiscordServerConnection.authenticated().loadReputationLeaderboard(
                                guild?.id?.value!!.toLong(),
                                i,
                                user.id.value.toLong()
                            )

                            page(
                                Page {
                                    val embed = StaticMessageService.getReputationEmbed(leaderboardTitle, leaderboardModel)

                                    copy(embed)
                                }
                            )
                        }
                    }.send()
                }
            }

            publicSubCommand(::ScoreLeaderboardArguments) {
                name = Leaderboard.Score.name
                description = Leaderboard.Score.description

                action {
                    val carryType: CarryTypeModel? =
                        CarryTypeConnection[guild?.id?.value!!.toLong()].authenticated()
                            .getByIdentifier(arguments.carryType)

                    val scoreType: ScoreType = arguments.scoreTypeEnum ?: ScoreType.Default

                    val leaderboardTitle = scoreType.getLeaderboardTitle(carryType, event.getLocale())

                    val firstPage = if (carryType != null) {
                        ScoreConnection[carryType].authenticated()
                            .loadLeaderboard(scoreType, 0, user.id.value.toLong())
                    } else {
                        DiscordServerConnection.authenticated()
                            .loadTotalLeaderboard(guild?.id?.value!!.toLong(), scoreType, 0, user.id.value.toLong())
                    }

                    if (firstPage == null || firstPage.totalPages == 0) {
                        respond {
                            embeds = mutableListOf(LeaderboardService.getEmptyLeaderboardEmbed(leaderboardTitle))
                        }
                        return@action
                    }

                    respondingPaginator {
                        owner = user

                        for (i in 0..<firstPage.totalPages) {
                            val leaderboardModel = if (carryType != null) {
                                ScoreConnection[carryType].authenticated()
                                    .loadLeaderboard(scoreType, i, user.id.value.toLong())
                            } else {
                                DiscordServerConnection.authenticated().loadTotalLeaderboard(
                                    guild?.id?.value!!.toLong(),
                                    scoreType,
                                    i,
                                    user.id.value.toLong()
                                )
                            }

                            page(
                                Page {
                                    val embed = LeaderboardService.getLeaderboardEmbed(leaderboardTitle, leaderboardModel)

                                    copy(embed)
                                }
                            )
                        }
                    }.send()
                }
            }

            publicSubCommand(::SkillEventLeaderboardArguments) {
                name = Leaderboard.SkillEvent.name
                description = Leaderboard.SkillEvent.description

                action {
                    val connection = SkillEventConnection[guild?.id?.value!!.toLong()].authenticated()

                    val event = arguments.eventId?.toLongOrNull()?.let { connection.getById(it) }
                        ?: connection.getAllEvents(SkillEventStatus.Active)?.firstOrNull()
                        ?: connection.getAllEvents(SkillEventStatus.Finished)?.maxByOrNull { it.endAt }

                    if (event == null) {
                        respond {
                            embeds = mutableListOf(ApplicationService.embed.apply {
                                color(EmbedColor.Information)
                                description = "There are no skill events to show."
                            })
                        }
                        return@action
                    }

                    val embed = when (event.status) {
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

                        SkillEventStatus.Scheduled -> ApplicationService.embed.apply {
                            color(EmbedColor.Information)
                            description = "This event hasn't started yet."
                        }

                        SkillEventStatus.Cancelled -> ApplicationService.embed.apply {
                            color(EmbedColor.Information)
                            description = "This event was cancelled."
                        }
                    }

                    respond { embeds = mutableListOf(embed) }
                }
            }
        }

        event<GuildButtonInteractionCreateEvent> {
            check {
                failIfNot("help-score" == event.interaction.componentId)
            }

            action {
                val response = event.interaction.deferEphemeralResponse()

                response.respond {
                    embeds = mutableListOf(
                        HelpTopic.generateHelpEmbed(
                            HelpTopic.SCORE,
                            event.interaction.user,
                            event.interaction.getGuildOrNull()
                        )
                    )
                }
            }
        }

        event<GuildButtonInteractionCreateEvent> {
            check {
                failIfNot("show-score" == event.interaction.componentId)
            }

            action {
                val response = event.interaction.deferEphemeralResponse()

                response.respond {
                    embeds = ScoreCommand.generateScoreEmbeds(
                        event.interaction.user,
                        event.interaction.user,
                        event.interaction.guild,
                        event.getLocale()
                    )
                }
            }
        }
    }

    class SkillEventLeaderboardArguments : Arguments() {
        val eventId by optionalString {
            name = Leaderboard.SkillEvent.Arguments.Event.name
            description = Leaderboard.SkillEvent.Arguments.Event.description
            autoCompleteCallback = AutoCompletionService.skillEvent
        }
    }

    class ScoreLeaderboardArguments : Arguments() {
        val carryType by optionalString {
            name = CommonArguments.CarryType.name
            description = CommonArguments.CarryType.description
            maxLength = 30
            autoCompleteCallback = AutoCompletionService.carryType
        }

        val scoreType by optionalStringChoice {
            name = Leaderboard.Score.Arguments.ScoreType.name
            description = Leaderboard.Score.Arguments.ScoreType.description
            choices = ScoreType.entries.associate { it.readableName to it.name }.toMutableMap()
        }

        val scoreTypeEnum: ScoreType?
            get() = scoreType?.let { ScoreType.valueOf(it) }
    }
}

fun ActionRowBuilder.addLeaderboardButtons() {
    interactionButton(ButtonStyle.Primary, "help-score") {
        emoji(ReactionEmoji.Unicode("❔"))
        label = "How score is calculated"
    }

    interactionButton(ButtonStyle.Primary, "show-score") {
        emoji(ReactionEmoji.Unicode("\uD83C\uDFAF"))
        label = "Your score"
    }
}