package net.dungeonhub.application.events

import dev.kord.rest.builder.message.EmbedBuilder
import net.dungeonhub.application.enums.EmbedColor
import net.dungeonhub.application.service.ApplicationService
import net.dungeonhub.application.service.color
import net.dungeonhub.mojang.connection.MojangConnection
import net.dungeonhub.model.skill_event.SkillEventModel
import net.dungeonhub.model.skill_event.SkillEventParticipantModel
import net.dungeonhub.enums.SkillEventStatus
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.Locale

/**
 * Embed builders of the skill event system, shared by the button interactions, the
 * `/leaderboard` command and the static event panels.
 */
object SkillEventEmbeds {
    private val logger = LoggerFactory.getLogger(SkillEventEmbeds::class.java)

    const val MAX_RANKED_ENTRIES = 15

    fun discordTimestamp(instant: Instant): String {
        return "<t:${instant.epochSecond}:F>"
    }

    fun formatXp(xp: Double): String {
        return String.format(Locale.US, "%,d", xp.toLong())
    }

    fun formatDuration(duration: Duration): String {
        val totalMinutes = duration.toMinutes()
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60

        return when {
            hours > 0 && minutes > 0 -> "${hours}h ${minutes}m"
            hours > 0 -> "${hours}h"
            else -> "${totalMinutes}m"
        }
    }

    fun playerLabel(participant: SkillEventParticipantModel): String {
        val ign = try {
            MojangConnection.getNameByUUID(participant.uuid)
        } catch (exception: Exception) {
            logger.debug("Couldn't resolve ingame name of ${participant.uuid}.", exception)
            null
        }

        return if (ign != null) "$ign (<@${participant.user.id}>)" else "<@${participant.user.id}>"
    }

    /** The final leaderboard of a finished event, including its start time and duration. */
    fun buildFinalLeaderboard(event: SkillEventModel, participants: List<SkillEventParticipantModel>): EmbedBuilder {
        val result = SkillEventLogic.rankParticipants(participants)

        val embed = ApplicationService.embed
        embed.title = "Leaderboard | ${event.name}"
        embed.color(EmbedColor.Default)
        embed.description = "${event.skill.name.removeSuffix("Skill")} event • started ${discordTimestamp(event.startAt)} " +
                "• ended ${discordTimestamp(event.endAt)} • duration " +
                formatDuration(Duration.between(event.startAt, event.endAt))

        if (result.ranked.isEmpty()) {
            embed.description += "\nNo valid results."
        }

        result.ranked.take(MAX_RANKED_ENTRIES).forEach { entry ->
            val participant = entry.participant

            embed.field("#${entry.rank}", false) {
                "${playerLabel(participant)} — +${formatXp(SkillEventLogic.gainedXp(participant)!!)} XP " +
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

    /** The provisional leaderboard of an active event. */
    suspend fun buildProvisionalLeaderboard(event: SkillEventModel): EmbedBuilder {
        val entries = SkillEventService.getProvisionalEntries(event)

        val embed = ApplicationService.embed
        embed.title = "Provisional Leaderboard | ${event.name}"
        embed.color(EmbedColor.Default)

        if (entries == null) {
            embed.color(EmbedColor.Negative)
            embed.description = "Couldn't load the provisional standings. Please try again later."
            return embed
        }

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

    /**
     * The embed of a static event panel. Shows the event status and times and, for active and
     * finished events, the current standings.
     */
    suspend fun buildEventPanelEmbed(event: SkillEventModel, participants: List<SkillEventParticipantModel>): EmbedBuilder {
        val embed = ApplicationService.embedWithoutTimestamp
        embed.title = event.name

        when (event.status) {
            SkillEventStatus.Scheduled -> {
                embed.color(EmbedColor.Information)
                embed.description = "Hypixel SkyBlock **${event.skill.name.removeSuffix("Skill")}** competition!\n" +
                        "Join before the event starts ${discordTimestamp(event.startAt)}!\n" +
                        "It ends ${discordTimestamp(event.endAt)}."
            }

            SkillEventStatus.Active -> {
                embed.color(EmbedColor.Positive)
                embed.description = "Hypixel SkyBlock **${event.skill.name.removeSuffix("Skill")}** competition is running!\n" +
                        "It ends ${discordTimestamp(event.endAt)}.\n" +
                        "Standings are provisional until the event ends."

                val entries = SkillEventService.getProvisionalEntries(event)

                if (entries == null) {
                    embed.description += "\nStandings couldn't be loaded right now."
                } else {
                    addStandings(embed, entries.take(10))

                    if (entries.isEmpty()) {
                        embed.description += "\nNo provisional results yet."
                    }
                }
            }

            SkillEventStatus.Finished -> {
                embed.color(EmbedColor.Default)
                embed.description = "Hypixel SkyBlock **${event.skill.name.removeSuffix("Skill")}** competition has ended ${discordTimestamp(event.endAt)}."

                val result = SkillEventLogic.rankParticipants(participants)
                addStandings(embed, result.ranked.take(10).map { it.participant to SkillEventLogic.gainedXp(it.participant)!! })

                if (result.ranked.isEmpty()) {
                    embed.description += "\nNo valid results."
                }
            }

            SkillEventStatus.Cancelled -> {
                embed.color(EmbedColor.Negative)
                embed.description = "This ${event.skill.name.removeSuffix("Skill")} event was cancelled."
            }
        }

        return embed
    }

    private fun addStandings(embed: EmbedBuilder, entries: List<Pair<SkillEventParticipantModel, Double>>) {
        entries.forEachIndexed { index, (participant, gainedXp) ->
            embed.field("#${index + 1}", false) {
                "${playerLabel(participant)} — +${formatXp(gainedXp)} XP"
            }
        }
    }
}
