package net.dungeonhub.application.events

import dev.kord.common.entity.ButtonStyle
import dev.kord.common.entity.GuildScheduledEventPrivacyLevel
import dev.kord.common.entity.GuildScheduledEventEntityMetadata
import dev.kord.common.entity.ScheduledEntityType
import dev.kord.common.entity.Snowflake
import dev.kord.common.entity.optional.Optional
import dev.kord.core.behavior.createScheduledEvent
import dev.kord.core.behavior.channel.createMessage
import dev.kord.core.entity.channel.GuildMessageChannel
import dev.kord.rest.builder.message.EmbedBuilder
import dev.kord.rest.builder.message.actionRow
import dev.kordex.core.utils.scheduling.Scheduler
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import net.dungeonhub.application.config.ConfigProperty
import net.dungeonhub.application.connection.DiscordConnection
import net.dungeonhub.application.loader.OnStart
import net.dungeonhub.application.loader.StartPriority
import net.dungeonhub.application.loader.StartupListener
import net.dungeonhub.application.misc.DhScheduler
import net.dungeonhub.cache.HistoricalCache
import net.dungeonhub.cache.memory.CacheElement
import net.dungeonhub.connection.SkillEventConnection
import net.dungeonhub.enums.SkillEventResultReason
import net.dungeonhub.enums.SkillEventResultStatus
import net.dungeonhub.enums.SkillEventStatus
import net.dungeonhub.hypixel.entities.skyblock.KnownSkill
import net.dungeonhub.hypixel.entities.skyblock.SkyblockProfiles
import net.dungeonhub.hypixel.provider.CacheApiClientProvider
import net.dungeonhub.hypixel.connection.HypixelApiConnection
import net.dungeonhub.model.skill_event.SkillEventModel
import net.dungeonhub.model.skill_event.SkillEventParticipantModel
import net.dungeonhub.model.skill_event.SkillEventParticipantUpdateModel
import net.dungeonhub.model.skill_event.SkillEventUpdateModel
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

/**
 * Runs the lifecycle of skill events: announcing them in Discord, starting events, capturing
 * starting and ending XP from profile snapshots of the Hypixel wrapper cache and finishing events.
 *
 * Events and participants are persisted by the dungeon-hub-server backend and accessed through
 * the API client. The bot only triggers processing; all state lives in the backend, so due events
 * are reconciled on application start and scheduled and active events survive restarts.
 *
 * Lifecycle and snapshot selection strategy:
 *
 * 1. A scheduled event is announced in its configured Discord channel with join/leave/leaderboard
 *    buttons and a native Discord server event is created for it.
 * 2. A scheduled event is started once its start time has passed. Before the status changes to
 *    ACTIVE, a fresh profile load is forced for every participant (which stores a new snapshot in
 *    the wrapper cache) and the participant's starting XP is read from the snapshot closest to
 *    the start time.
 * 3. An active event is finished once its end time has passed. The ending XP is read from the
 *    snapshot closest to the end time and the final result is persisted on the participant, so
 *    finished leaderboards stay stable.
 * 4. Snapshots are only accepted within `[boundary - tolerance, boundary + tolerance]`
 *    ([snapshotTolerance]). Snapshots outside of this window are rejected: an old starting
 *    snapshot would include XP gained before the event, and an old ending snapshot would miss a
 *    significant part of the event. Participants without a sufficiently recent snapshot are
 *    marked as incomplete instead of receiving an inaccurate score.
 * 5. The comparison always uses the profile that was selected at the event start
 *    ([SkillEventParticipantModel.startingProfileId]), so switching profiles does not silently
 *    produce misleading results.
 *
 * Reliability:
 * - Status transitions and participant captures are written through the backend API. Repeated or
 *   concurrent executions are idempotent because captures are only written once per participant.
 * - Failed captures are retried after a cooldown ([captureRetryInterval]) while the event is
 *   still inside the corresponding tolerance window. A single failing participant never blocks
 *   the results of the other participants.
 * - Participants are processed in small batches to stay within Hypixel API rate limits.
 */
@OnStart(priority = StartPriority.POST_BOT)
object SkillEventService : StartupListener {
    private val logger = LoggerFactory.getLogger(SkillEventService::class.java)

    private lateinit var scheduler: Scheduler

    /** How many participants are captured concurrently at most. */
    private const val CAPTURE_BATCH_SIZE = 5

    /** Cooldown between two capture attempts of a single participant. */
    val captureRetryInterval: Duration = Duration.ofMinutes(5)

    /** Last capture attempt per event and participant, used for the retry cooldown. */
    private val captureAttempts = mutableMapOf<Pair<Long, UUID>, Instant>()

    /**
     * The maximum deviation of a profile snapshot from an event boundary (start or end) that
     * is still accepted for XP comparison. Configured through
     * `skill-events.snapshot-tolerance-minutes`, defaults to 30 minutes.
     */
    val snapshotTolerance: Duration
        get() = ConfigProperty.SKILL_EVENTS_SNAPSHOT_TOLERANCE.value?.toLongOrNull()
            ?.let { Duration.ofMinutes(it.coerceAtLeast(1)) }
            ?: Duration.ofMinutes(30)

    override suspend fun postStart() {
        if (::scheduler.isInitialized) {
            scheduler.cancel("Application was restarted.")
        }

        scheduler = DhScheduler()

        scheduler.schedule(30.seconds, startNow = true, name = "Skill-Events-Schedule", repeat = true) {
            processDueEvents()
        }
    }

    /** Processes all events of all servers whose lifecycle needs to advance at the current time. */
    suspend fun processDueEvents() {
        val now = Clock.System.now().toJavaInstant()

        for (serverId in getServerIds()) {
            try {
                processServerEvents(serverId, now)
            } catch (exception: Exception) {
                logger.error("Couldn't process skill events of server $serverId.", exception)
            }
        }
    }

    private suspend fun processServerEvents(serverId: Long, now: Instant) {
        val connection = SkillEventConnection[serverId].authenticated()

        val scheduled = connection.getAllEvents(SkillEventStatus.SCHEDULED) ?: return
        val active = connection.getAllEvents(SkillEventStatus.ACTIVE) ?: return

        // announce new events in their Discord channel
        scheduled.filter { it.discordMessageId == null }.forEach { event ->
            announceEvent(serverId, event)
        }

        for (event in scheduled + active) {
            try {
                progressEvent(connection, event, now)
            } catch (exception: Exception) {
                logger.error("Couldn't process skill event ${event.id} (${event.name}).", exception)
            }
        }
    }

    private suspend fun progressEvent(connection: SkillEventConnection, event: SkillEventModel, now: Instant) {
        var current = event

        if (current.status == SkillEventStatus.SCHEDULED && !current.startAt.isAfter(now)) {
            startEvent(connection, current, now)
            current = connection.getById(current.id) ?: return
        }

        if (current.status == SkillEventStatus.ACTIVE) {
            if (!current.startAt.plus(snapshotTolerance).isBefore(now)) {
                retryStartingCaptures(connection, current, now)
            }

            if (!current.endAt.isAfter(now)) {
                finishEvent(connection, current, now)
            }
        }
    }

    /**
     * Posts the announcement message with the join/leave/leaderboard buttons into the event's
     * channel and creates a native Discord server event for it.
     */
    private suspend fun announceEvent(serverId: Long, event: SkillEventModel) {
        val channel = DiscordConnection.bot.kordRef.getChannelOf<GuildMessageChannel>(
            Snowflake(event.channelId)
        )

        if (channel == null) {
            logger.warn("Couldn't announce skill event ${event.id} (${event.name}): channel ${event.channelId} not found.")
            return
        }

        val discordEventId = createNativeDiscordEvent(serverId, event)

        val message = channel.createMessage {
            embeds = mutableListOf(
                EmbedBuilder().apply {
                    title = event.name
                    description = "Hypixel SkyBlock **${event.skill}** competition!\n" +
                            "Join before the event starts ${discordTimestamp(event.startAt)}!"
                }
            )

            actionRow {
                interactionButton(ButtonStyle.Success, "event_join:${event.id}") {
                    label = "Join"
                }
                interactionButton(ButtonStyle.Danger, "event_leave:${event.id}") {
                    label = "Leave"
                }
                interactionButton(ButtonStyle.Secondary, "event_leaderboard:${event.id}") {
                    label = "Leaderboard"
                }
            }
        }

        SkillEventConnection[serverId].authenticated().updateEvent(
            event.id,
            SkillEventUpdateModel(discordMessageId = message.id.value.toLong(), discordEventId = discordEventId)
        )

        logger.info("Announced skill event ${event.id} (${event.name}) in channel ${event.channelId}.")
    }

    /**
     * Creates a native Discord server event for a skill event so it shows up in the server
     * calendar. Returns the Discord event id, or `null` when the creation failed (for example
     * because the bot is missing the manage-events permission).
     */
    private suspend fun createNativeDiscordEvent(serverId: Long, event: SkillEventModel): Long? {
        val guild = DiscordConnection.bot.kordRef.getGuildOrNull(Snowflake(serverId)) ?: return null

        return try {
            guild.createScheduledEvent(
                name = event.name,
                privacyLevel = GuildScheduledEventPrivacyLevel.GuildOnly,
                scheduledStartTime = event.startAt.toKotlinInstant(),
                entityType = ScheduledEntityType.External
            ) {
                description = "Hypixel SkyBlock ${event.skill} competition!\n" +
                        "Join with the button in the event announcement channel!"
                scheduledEndTime = event.endAt.toKotlinInstant()
                entityMetadata = GuildScheduledEventEntityMetadata(location = Optional("Hypixel SkyBlock"))
            }.id.value.toLong()
        } catch (exception: Exception) {
            logger.warn("Couldn't create a Discord event for skill event ${event.id}.", exception)
            null
        }
    }

    private suspend fun startEvent(connection: SkillEventConnection, event: SkillEventModel, now: Instant) {
        logger.info("Starting skill event ${event.id} (${event.name}).")

        captureStartingXp(connection, event, connection.getParticipants(event.id) ?: return, now)

        if (connection.updateEvent(event.id, SkillEventUpdateModel(status = SkillEventStatus.ACTIVE)) != null) {
            logger.info("Skill event ${event.id} (${event.name}) is now active.")
        }
    }

    private suspend fun retryStartingCaptures(connection: SkillEventConnection, event: SkillEventModel, now: Instant) {
        val missing = connection.getParticipants(event.id)
            ?.filter { it.startingSnapshotAt == null }
            .orEmpty()

        if (missing.isNotEmpty()) {
            captureStartingXp(connection, event, missing, now)
        }
    }

    private suspend fun finishEvent(connection: SkillEventConnection, event: SkillEventModel, now: Instant) {
        logger.info("Finishing skill event ${event.id} (${event.name}).")

        captureEndingXp(connection, event, connection.getParticipants(event.id) ?: return, now)

        val participants = connection.getParticipants(event.id) ?: return
        val allFinalized = participants.all { it.resultStatus != SkillEventResultStatus.PENDING }
        val graceExpired = !now.isBefore(event.endAt.plus(snapshotTolerance))

        // Wait out the tolerance window for failed ending captures, unless every participant
        // already has a final result. Afterwards remaining participants are marked incomplete.
        if (allFinalized || graceExpired) {
            participants.filter { it.resultStatus == SkillEventResultStatus.PENDING }.forEach { participant ->
                val reason = if (participant.startingXp == null) {
                    SkillEventResultReason.NO_STARTING_DATA
                } else {
                    SkillEventResultReason.NO_ENDING_SNAPSHOT
                }

                connection.updateParticipant(
                    event.id, participant.user.id,
                    SkillEventParticipantUpdateModel(
                        resultStatus = SkillEventResultStatus.INCOMPLETE,
                        resultReason = reason
                    )
                )
            }

            if (connection.updateEvent(event.id, SkillEventUpdateModel(status = SkillEventStatus.FINISHED)) != null) {
                logger.info("Skill event ${event.id} (${event.name}) is now finished.")
            }
        }
    }

    private suspend fun captureStartingXp(
        connection: SkillEventConnection,
        event: SkillEventModel,
        participants: List<SkillEventParticipantModel>,
        now: Instant
    ) {
        participants.chunked(CAPTURE_BATCH_SIZE).forEach { batch ->
            coroutineScope {
                batch.map { participant ->
                    launch { captureStartingXp(connection, event, participant, now) }
                }.joinAll()
            }
        }
    }

    private suspend fun captureStartingXp(
        connection: SkillEventConnection,
        event: SkillEventModel,
        participant: SkillEventParticipantModel,
        now: Instant
    ) {
        if (participant.startingSnapshotAt != null || !shouldAttemptCapture(event.id, participant, now)) return

        val uuid = participant.uuid
        refreshProfiles(uuid)

        val snapshot = selectSnapshot(uuid, event.startAt)

        if (snapshot == null) {
            recordCaptureAttempt(event.id, participant, now)
            return
        }

        val skill = event.skill.toSkill()

        if (skill == null) {
            logger.error("Skill event ${event.id} (${event.name}) has the unknown skill '${event.skill}'.")
            recordCaptureAttempt(event.id, participant, now)
            return
        }

        val profileId = SkillEventLogic.resolveStartProfileId(snapshot.value, participant.preferredProfileId)
        val xp = profileId?.let {
            SkillEventLogic.extractSkillXp(snapshot.value, it, uuid, skill)
        }

        if (profileId == null || xp == null) {
            logger.warn(
                "Couldn't capture starting XP of participant {} in event {}: profile or member missing.",
                uuid, event.id
            )
            recordCaptureAttempt(event.id, participant, now)
            return
        }

        connection.updateParticipant(
            event.id, participant.user.id,
            SkillEventParticipantUpdateModel(
                startingXp = xp,
                startingSnapshotAt = snapshot.timeAdded,
                startingProfileId = profileId
            )
        )
    }

    private suspend fun captureEndingXp(
        connection: SkillEventConnection,
        event: SkillEventModel,
        participants: List<SkillEventParticipantModel>,
        now: Instant
    ) {
        participants.chunked(CAPTURE_BATCH_SIZE).forEach { batch ->
            coroutineScope {
                batch.map { participant ->
                    launch { captureEndingXp(connection, event, participant, now) }
                }.joinAll()
            }
        }
    }

    private suspend fun captureEndingXp(
        connection: SkillEventConnection,
        event: SkillEventModel,
        participant: SkillEventParticipantModel,
        now: Instant
    ) {
        if (participant.resultStatus != SkillEventResultStatus.PENDING || !shouldAttemptCapture(event.id, participant, now)) return

        val startingXp = participant.startingXp
        val startingProfileId = participant.startingProfileId

        if (startingXp == null || startingProfileId == null) {
            connection.updateParticipant(
                event.id, participant.user.id,
                SkillEventParticipantUpdateModel(
                    resultStatus = SkillEventResultStatus.INCOMPLETE,
                    resultReason = SkillEventResultReason.NO_STARTING_DATA
                )
            )
            return
        }

        val uuid = participant.uuid
        refreshProfiles(uuid)

        val snapshot = selectSnapshot(uuid, event.endAt)

        if (snapshot == null) {
            recordCaptureAttempt(event.id, participant, now)
            return
        }

        val skill = event.skill.toSkill()

        if (skill == null) {
            logger.error("Skill event ${event.id} (${event.name}) has the unknown skill '${event.skill}'.")
            recordCaptureAttempt(event.id, participant, now)
            return
        }

        val endingXp = SkillEventLogic.extractSkillXp(snapshot.value, startingProfileId, uuid, skill) ?: run {
            recordCaptureAttempt(event.id, participant, now)
            return
        }

        when (val result = SkillEventLogic.calculateXpGain(startingXp, endingXp)) {
            is SkillEventLogic.XpGainResult.Gained -> connection.updateParticipant(
                event.id, participant.user.id,
                SkillEventParticipantUpdateModel(
                    endingXp = endingXp,
                    endingSnapshotAt = snapshot.timeAdded,
                    gainedXp = result.amount,
                    resultStatus = SkillEventResultStatus.OK
                )
            )

            is SkillEventLogic.XpGainResult.NegativeGain -> {
                logger.warn(
                    "Negative XP gain of participant {} in event {}: {} -> {}. Marking result as invalid.",
                    uuid, event.id, startingXp, endingXp
                )
                connection.updateParticipant(
                    event.id, participant.user.id,
                    SkillEventParticipantUpdateModel(
                        endingXp = endingXp,
                        endingSnapshotAt = snapshot.timeAdded,
                        gainedXp = result.amount,
                        resultStatus = SkillEventResultStatus.INVALID,
                        resultReason = SkillEventResultReason.NEGATIVE_XP_GAIN
                    )
                )
            }

            else -> connection.updateParticipant(
                event.id, participant.user.id,
                SkillEventParticipantUpdateModel(
                    resultStatus = SkillEventResultStatus.INCOMPLETE,
                    resultReason = SkillEventResultReason.NO_STARTING_DATA
                )
            )
        }
    }

    /** Whether a capture attempt for the participant is allowed by the retry cooldown. */
    private fun shouldAttemptCapture(eventId: Long, participant: SkillEventParticipantModel, now: Instant): Boolean {
        val lastAttempt = captureAttempts[eventId to participant.uuid] ?: return true

        return !lastAttempt.isAfter(now.minus(captureRetryInterval))
    }

    private fun recordCaptureAttempt(eventId: Long, participant: SkillEventParticipantModel, now: Instant) {
        captureAttempts[eventId to participant.uuid] = now
    }

    /**
     * Forces a fresh profile load which is stored as a new snapshot in the wrapper cache.
     *
     * The response is intentionally ignored: snapshots are always selected from the cache
     * around the event boundary, so stale or failed responses cannot corrupt the result.
     */
    private fun refreshProfiles(uuid: UUID) {
        try {
            HypixelApiConnection().withCacheExpiration(0).getSkyblockProfiles(uuid)
        } catch (exception: Exception) {
            logger.warn("Couldn't refresh SkyBlock profiles of {}.", uuid, exception)
        }
    }

    /**
     * Selects the profile snapshot closest to [boundary] within [snapshotTolerance].
     *
     * When the active cache retains history (database or disk cache), the latest snapshot within
     * `[boundary - tolerance, boundary + tolerance]` is queried through the wrapper's
     * [HistoricalCache]. With a purely in-memory cache only the latest cached snapshot is
     * considered. Snapshots outside of the tolerance window are always rejected.
     */
    private fun selectSnapshot(uuid: UUID, boundary: Instant): CacheElement<SkyblockProfiles>? {
        val cache = CacheApiClientProvider.client.skyblockProfilesCache
        val tolerance = snapshotTolerance

        @Suppress("UNCHECKED_CAST")
        val element = (cache as? HistoricalCache<SkyblockProfiles, UUID>)?.retrieveElementAt(
            uuid,
            before = boundary.plus(tolerance),
            after = boundary.minus(tolerance)
        ) ?: cache.retrieveElement(uuid)

        return element?.takeIf { SkillEventLogic.isWithinSnapshotTolerance(it.timeAdded, boundary, tolerance) }
    }

    /**
     * Calculates a provisional leaderboard for an active event from the latest available
     * snapshots. Provisional results are not persisted and must be clearly marked as such in
     * Discord. Participants without a snapshot after the event start are skipped.
     */
    suspend fun getProvisionalEntries(event: SkillEventModel): List<Pair<SkillEventParticipantModel, Double>> {
        val cache = CacheApiClientProvider.client.skyblockProfilesCache

        val participants = SkillEventConnection[event.discordServer.id].authenticated()
            .getParticipants(event.id) ?: return emptyList()

        return participants
            .filter { it.startingXp != null && it.startingProfileId != null }
            .mapNotNull { participant ->
                val snapshot = cache.retrieveElement(participant.uuid) ?: return@mapNotNull null
                val skill = event.skill.toSkill() ?: return@mapNotNull null

                if (snapshot.timeAdded.isBefore(event.startAt)) return@mapNotNull null

                val xp = SkillEventLogic.extractSkillXp(
                    snapshot.value, participant.startingProfileId!!, participant.uuid, skill
                ) ?: return@mapNotNull null

                when (val result = SkillEventLogic.calculateXpGain(participant.startingXp, xp)) {
                    is SkillEventLogic.XpGainResult.Gained -> participant to result.amount
                    else -> null
                }
            }
            .sortedWith(
                compareByDescending<Pair<SkillEventParticipantModel, Double>> { it.second }
                    .thenBy { it.first.user.id }
            )
    }

    private suspend fun getServerIds(): List<Long> {
        return DiscordConnection.bot.kordRef.guilds.map { it.id.value.toLong() }.toList()
    }

    private fun discordTimestamp(instant: Instant): String {
        return "<t:${instant.epochSecond}:F>"
    }

    private fun String.toSkill(): KnownSkill? {
        return KnownSkill.entries.firstOrNull { it.name.equals(this, ignoreCase = true) && !it.cosmetic }
    }
}
