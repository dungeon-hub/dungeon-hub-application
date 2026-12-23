package net.dungeonhub.application.commands

import com.mongodb.DuplicateKeyException
import dev.kord.common.entity.GuildScheduledEventPrivacyLevel
import dev.kord.common.entity.GuildScheduledEventEntityMetadata
import dev.kord.common.entity.Permission
import dev.kord.common.entity.ScheduledEntityType
import dev.kord.common.entity.Snowflake
import dev.kord.common.entity.optional.Optional
import dev.kord.core.behavior.GuildBehavior
import dev.kord.core.behavior.UserBehavior
import dev.kord.core.behavior.createScheduledEvent
import dev.kord.rest.builder.message.EmbedBuilder
import dev.kord.rest.builder.message.create.FollowupMessageCreateBuilder
import dev.kordex.core.commands.Arguments
import dev.kordex.core.commands.application.slash.publicSubCommand
import dev.kordex.core.commands.converters.impl.string
import dev.kordex.core.extensions.Extension
import dev.kordex.core.extensions.publicSlashCommand
import net.dungeonhub.application.enums.EmbedColor
import net.dungeonhub.application.events.SkillEvent
import net.dungeonhub.application.events.SkillEventLogic
import net.dungeonhub.application.events.SkillEventParticipant
import net.dungeonhub.application.events.SkillEventRepository
import net.dungeonhub.application.events.SkillEventService
import net.dungeonhub.application.events.SkillEventStatus
import net.dungeonhub.application.loader.LoadExtension
import net.dungeonhub.application.service.ApplicationService
import net.dungeonhub.application.service.addEmbed
import net.dungeonhub.application.service.color
import net.dungeonhub.connection.DiscordUserConnection
import net.dungeonhub.hypixel.client.responses.ValueResponse
import net.dungeonhub.hypixel.connection.HypixelApiConnection
import net.dungeonhub.hypixel.entities.skyblock.KnownSkill
import net.dungeonhub.i18n.Translations
import net.dungeonhub.mojang.connection.MojangConnection
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.Locale
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

/**
 * Discord interface of the skill event system (`/event`).
 *
 * Event management (create, cancel) requires the manage-server permission, everything else
 * is available to all members. Events are identified by their name within a server.
 */
@LoadExtension
class SkillEventCommand : Extension() {
    override val name = "skill-event-command"
    private val logger = LoggerFactory.getLogger(SkillEventCommand::class.java)

    override suspend fun setup() {
        publicSlashCommand {
            name = Translations.Command.Event.name
            description = Translations.Command.Event.description
            allowInDms = false

            publicSubCommand(::CreateArguments) {
                name = Translations.Command.Event.Create.name
                description = Translations.Command.Event.Create.description

                action {
                    respond {
                        if (!mayManageEvents(event.interaction.user, guild!!)) {
                            showError("You need the manage-server permission to create events.")
                            return@respond
                        }

                        createEvent(arguments, user.id.value.toLong(), guild!!)
                    }
                }
            }

            publicSubCommand(::EventArguments) {
                name = Translations.Command.Event.Cancel.name
                description = Translations.Command.Event.Cancel.description

                action {
                    respond {
                        if (!mayManageEvents(event.interaction.user, guild!!)) {
                            showError("You need the manage-server permission to cancel events.")
                            return@respond
                        }

                        cancelEvent(arguments, guild!!)
                    }
                }
            }

            publicSubCommand {
                name = Translations.Command.Event.List.name
                description = Translations.Command.Event.List.description

                action {
                    respond {
                        listEvents(guild!!.id.value.toLong())
                    }
                }
            }

            publicSubCommand(::EventArguments) {
                name = Translations.Command.Event.Info.name
                description = Translations.Command.Event.Info.description

                action {
                    respond {
                        showEventInfo(arguments, guild!!.id.value.toLong())
                    }
                }
            }

            publicSubCommand(::EventArguments) {
                name = Translations.Command.Event.Join.name
                description = Translations.Command.Event.Join.description

                action {
                    respond {
                        joinEvent(arguments, user.id.value.toLong(), guild!!.id.value.toLong())
                    }
                }
            }

            publicSubCommand(::EventArguments) {
                name = Translations.Command.Event.Leave.name
                description = Translations.Command.Event.Leave.description

                action {
                    respond {
                        leaveEvent(arguments, user.id.value.toLong(), guild!!.id.value.toLong())
                    }
                }
            }

            publicSubCommand(::EventArguments) {
                name = Translations.Command.Event.Leaderboard.name
                description = Translations.Command.Event.Leaderboard.description

                action {
                    respond {
                        showLeaderboard(arguments, guild!!.id.value.toLong())
                    }
                }
            }
        }
    }

    private suspend fun mayManageEvents(user: UserBehavior, guild: GuildBehavior): Boolean {
        val member = user.asMemberOrNull(guild.id) ?: return false
        val permissions = member.permissions ?: return false

        return permissions.contains(Permission.ManageGuild) || permissions.contains(Permission.Administrator)
    }

    private suspend fun FollowupMessageCreateBuilder.createEvent(arguments: CreateArguments, userId: Long, guild: GuildBehavior) {
        val guildId = guild.id.value.toLong()
        val now = Clock.System.now().toJavaInstant()
        val skill = SkillEventLogic.parseSkill(arguments.skill)
        val startAt = SkillEventLogic.parseStart(arguments.start, now)
        val duration = SkillEventLogic.parseDuration(arguments.duration)

        val errors = mutableListOf<String>()

        if (skill == null) {
            errors.add(
                "Unknown skill `${arguments.skill}`. Supported skills: ${supportedSkills}."
            )
        }

        if (startAt == null) {
            errors.add(
                "Invalid start time `${arguments.start}`. Use `now` or an ISO-8601 timestamp " +
                        "like `2025-01-01T18:00:00Z`."
            )
        }

        if (duration == null) {
            errors.add(
                "Invalid duration `${arguments.duration}`. Use a format like `30m`, `12h`, `1d` or `7d`."
            )
        }

        if (errors.isNotEmpty() || skill == null || startAt == null || duration == null) {
            showErrors(errors)
            return
        }

        val endAt = startAt.plus(duration)
        val existing = SkillEventRepository.findEventByName(guildId, arguments.name)
        val nameTaken = existing != null
                && (existing.status == SkillEventStatus.SCHEDULED || existing.status == SkillEventStatus.ACTIVE)

        val validationErrors = SkillEventLogic.validateNewEvent(
            arguments.name, skill, startAt, endAt, now, nameTaken
        )

        if (validationErrors.isNotEmpty()) {
            showErrors(validationErrors)
            return
        }

        val event = SkillEvent(
            id = UUID.randomUUID(),
            guildId = guildId,
            name = arguments.name,
            skill = skill,
            status = SkillEventStatus.SCHEDULED,
            createdAt = now,
            startAt = startAt,
            endAt = endAt,
            createdBy = userId
        )

        SkillEventRepository.createEvent(event)

        val discordEventId = createDiscordEvent(guild, event)

        if (discordEventId != null) {
            SkillEventRepository.setDiscordEventId(event.id, discordEventId)
        }

        val embed = eventInfoEmbed(
            SkillEventRepository.findEventById(event.id) ?: event, 0, "Event created"
        )

        if (discordEventId == null) {
            embed.field("Note", false) {
                "I couldn't create a native Discord event for this event. " +
                        "Make sure I have the manage-events permission."
            }
        }

        embeds = mutableListOf(embed)
    }

    /**
     * Creates a native Discord server event for a skill event so it shows up in the server
     * calendar. Returns the Discord event id, or `null` when the creation failed (for example
     * because the bot is missing the manage-events permission).
     */
    private suspend fun createDiscordEvent(guild: GuildBehavior, event: SkillEvent): Long? {
        return try {
            guild.createScheduledEvent(
                name = event.name,
                privacyLevel = GuildScheduledEventPrivacyLevel.GuildOnly,
                scheduledStartTime = event.startAt.toKotlinInstant(),
                entityType = ScheduledEntityType.External
            ) {
                description = "Hypixel SkyBlock ${event.skill.name} competition!\n" +
                        "Join with `/event join ${event.name}` before the event starts."
                scheduledEndTime = event.endAt.toKotlinInstant()
                entityMetadata = GuildScheduledEventEntityMetadata(location = Optional("Hypixel SkyBlock"))
            }.id.value.toLong()
        } catch (exception: Exception) {
            logger.warn("Couldn't create a Discord event for skill event ${event.id}.", exception)
            null
        }
    }

    private suspend fun deleteDiscordEvent(guild: GuildBehavior, discordEventId: Long) {
        try {
            guild.getGuildScheduledEventOrNull(Snowflake(discordEventId))?.delete()
        } catch (exception: Exception) {
            logger.warn("Couldn't delete Discord event $discordEventId.", exception)
        }
    }

    private suspend fun FollowupMessageCreateBuilder.cancelEvent(arguments: EventArguments, guild: GuildBehavior) {
        val guildId = guild.id.value.toLong()
        val event = SkillEventRepository.findEventByName(guildId, arguments.event)

        if (event == null) {
            showError("Couldn't find an event with the name `${arguments.event}`.")
            return
        }

        if (!SkillEventRepository.cancelEvent(event.id)) {
            showError("This event can't be cancelled anymore because it already finished or was cancelled.")
            return
        }

        event.discordEventId?.let { deleteDiscordEvent(guild, it) }

        addEmbed {
            color(EmbedColor.Positive)
            description = "The event `${event.name}` was cancelled."
        }
    }

    private fun FollowupMessageCreateBuilder.listEvents(guildId: Long) {
        val events = SkillEventRepository.findEventsByGuild(guildId)

        if (events.isEmpty()) {
            addEmbed {
                color(EmbedColor.Information)
                description = "There are no skill events on this server yet."
            }
            return
        }

        val embed = ApplicationService.embed
        embed.title = "Skill Events"
        embed.color(EmbedColor.Default)

        events.take(10).forEach { event ->
            embed.field(event.name, false) {
                "${event.skill.name} • ${event.status.name}\n" +
                        "${discordTimestamp(event.startAt)} → ${discordTimestamp(event.endAt)}"
            }
        }

        if (events.size > 10) {
            embed.field("More", false) { "and ${events.size - 10} more events." }
        }

        embeds = mutableListOf(embed)
    }

    private fun FollowupMessageCreateBuilder.showEventInfo(arguments: EventArguments, guildId: Long) {
        val event = SkillEventRepository.findEventByName(guildId, arguments.event)

        if (event == null) {
            showError("Couldn't find an event with the name `${arguments.event}`.")
            return
        }

        val participantCount = SkillEventRepository.countActiveParticipants(event.id)

        embeds = mutableListOf(eventInfoEmbed(event, participantCount))
    }

    private suspend fun FollowupMessageCreateBuilder.joinEvent(arguments: EventArguments, userId: Long, guildId: Long) {
        val event = SkillEventRepository.findEventByName(guildId, arguments.event)

        if (event == null) {
            showError("Couldn't find an event with the name `${arguments.event}`.")
            return
        }

        when (event.status) {
            SkillEventStatus.SCHEDULED -> {
            }

            SkillEventStatus.ACTIVE -> {
                showError("This event has already started. You can't join anymore.")
                return
            }

            SkillEventStatus.FINISHED -> {
                showError("This event has already finished.")
                return
            }

            SkillEventStatus.CANCELLED -> {
                showError("This event was cancelled.")
                return
            }
        }

        val discordUser = DiscordUserConnection.authenticated().getLinkedById(userId)
        val uuid = discordUser?.minecraftId

        if (uuid == null) {
            showError("Please link your ingame account with `/link` before joining an event.")
            return
        }

        if (SkillEventRepository.findParticipantByUser(event.id, userId) != null) {
            showError("You have already joined this event.")
            return
        }

        val profilesResponse = HypixelApiConnection().getSkyblockProfiles(uuid)

        if (profilesResponse !is ValueResponse) {
            showError("Couldn't load your SkyBlock profiles from the Hypixel API. Please try again later.")
            return
        }

        if (profilesResponse.value.profiles.isEmpty()) {
            showError("You don't have any SkyBlock profiles.")
            return
        }

        try {
            SkillEventRepository.addParticipant(
                SkillEventParticipant(
                    eventId = event.id,
                    userId = userId,
                    uuid = uuid,
                    preferredProfileId = discordUser.primarySkyblockProfile,
                    joinedAt = Clock.System.now().toJavaInstant()
                )
            )
        } catch (exception: DuplicateKeyException) {
            showError("You have already joined this event.")
            return
        }

        addEmbed {
            color(EmbedColor.Positive)
            description = "You joined `${event.name}`! Good luck!"
        }
    }

    private fun FollowupMessageCreateBuilder.leaveEvent(arguments: EventArguments, userId: Long, guildId: Long) {
        val event = SkillEventRepository.findEventByName(guildId, arguments.event)

        if (event == null) {
            showError("Couldn't find an event with the name `${arguments.event}`.")
            return
        }

        if (event.status != SkillEventStatus.SCHEDULED) {
            showError("You can only leave an event before it starts.")
            return
        }

        val participant = SkillEventRepository.findParticipantByUser(event.id, userId)

        if (participant == null) {
            showError("You haven't joined this event.")
            return
        }

        SkillEventRepository.removeParticipant(event.id, participant.uuid)

        addEmbed {
            color(EmbedColor.Positive)
            description = "You left `${event.name}`."
        }
    }

    private fun FollowupMessageCreateBuilder.showLeaderboard(arguments: EventArguments, guildId: Long) {
        val event = SkillEventRepository.findEventByName(guildId, arguments.event)

        if (event == null) {
            showError("Couldn't find an event with the name `${arguments.event}`.")
            return
        }

        when (event.status) {
            SkillEventStatus.SCHEDULED -> {
                addEmbed {
                    color(EmbedColor.Information)
                    description = "This event hasn't started yet."
                }
            }

            SkillEventStatus.CANCELLED -> {
                addEmbed {
                    color(EmbedColor.Information)
                    description = "This event was cancelled."
                }
            }

            SkillEventStatus.ACTIVE -> showProvisionalLeaderboard(event)
            SkillEventStatus.FINISHED -> showFinalLeaderboard(event)
        }
    }

    private fun FollowupMessageCreateBuilder.showFinalLeaderboard(event: SkillEvent) {
        val result = SkillEventLogic.rankParticipants(SkillEventRepository.findParticipants(event.id))

        val embed = ApplicationService.embed
        embed.title = "Leaderboard | ${event.name}"
        embed.color(EmbedColor.Default)
        embed.description = "${event.skill.name} event • ended ${discordTimestamp(event.endAt)}"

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
                    "<@${participant.userId}> (${participant.resultStatus}" +
                            "${participant.resultReason?.let { " – $it" } ?: ""})"
                }

                if (result.notRanked.size > 10) {
                    "$entries\n... and ${result.notRanked.size - 10} more."
                } else {
                    entries
                }
            }
        }

        embeds = mutableListOf(embed)
    }

    private fun FollowupMessageCreateBuilder.showProvisionalLeaderboard(event: SkillEvent) {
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

        embeds = mutableListOf(embed)
    }

    private fun eventInfoEmbed(event: SkillEvent, participantCount: Int, title: String? = null): EmbedBuilder {
        val embed = ApplicationService.embed
        embed.title = title ?: event.name
        embed.color(EmbedColor.Default)

        embed.field("Skill", true) { event.skill.name }
        embed.field("Status", true) { event.status.name }
        embed.field("Start", true) { discordTimestamp(event.startAt) }
        embed.field("End", true) { discordTimestamp(event.endAt) }
        embed.field("Duration", true) { formatDuration(event.duration) }
        embed.field("Participants", true) { participantCount.toString() }

        event.discordEventId?.let { discordEventId ->
            embed.field("Discord event", false) {
                "[Open in Discord](https://discord.com/events/${event.guildId}/$discordEventId)"
            }
        }

        return embed
    }

    private fun FollowupMessageCreateBuilder.showError(message: String) {
        addEmbed {
            color(EmbedColor.Negative)
            description = message
        }
    }

    private fun FollowupMessageCreateBuilder.showErrors(errors: List<String>) {
        addEmbed {
            color(EmbedColor.Negative)
            title = "Couldn't create the event"
            description = errors.joinToString("\n")
        }
    }

    private fun playerLabel(participant: SkillEventParticipant): String {
        val ign = try {
            MojangConnection.getNameByUUID(participant.uuid)
        } catch (exception: Exception) {
            logger.debug("Couldn't resolve ingame name of ${participant.uuid}.", exception)
            null
        }

        return if (ign != null) "$ign (<@${participant.userId}>)" else "<@${participant.userId}>"
    }

    private fun formatXp(xp: Double): String {
        return String.format(Locale.US, "%,d", xp.toLong())
    }

    private fun formatDuration(duration: Duration): String {
        val totalMinutes = duration.toMinutes()

        return when {
            totalMinutes % 1440L == 0L -> "${totalMinutes / 1440} day(s)"
            totalMinutes % 60L == 0L -> "${totalMinutes / 60} hour(s)"
            else -> "$totalMinutes minute(s)"
        }
    }

    private fun discordTimestamp(instant: Instant): String {
        return "<t:${instant.epochSecond}:F>"
    }

    class CreateArguments : Arguments() {
        val name by string {
            name = Translations.Command.Event.Create.Arguments.Name.name
            description = Translations.Command.Event.Create.Arguments.Name.description
            minLength = 1
            maxLength = SkillEventLogic.MAX_EVENT_NAME_LENGTH
        }

        val skill by string {
            name = Translations.Command.Event.Create.Arguments.Skill.name
            description = Translations.Command.Event.Create.Arguments.Skill.description
        }

        val start by string {
            name = Translations.Command.Event.Create.Arguments.Start.name
            description = Translations.Command.Event.Create.Arguments.Start.description
        }

        val duration by string {
            name = Translations.Command.Event.Create.Arguments.Duration.name
            description = Translations.Command.Event.Create.Arguments.Duration.description
        }
    }

    class EventArguments : Arguments() {
        val event by string {
            name = Translations.Command.Event.Arguments.Event.name
            description = Translations.Command.Event.Arguments.Event.description
        }
    }

    companion object {
        private const val MAX_RANKED_ENTRIES = 15

        private val supportedSkills: String
            get() = KnownSkill.entries
                .filter { !it.cosmetic }
                .joinToString(", ") { it.name }
    }
}
