package net.dungeonhub.application.events

import dev.kord.common.entity.GuildScheduledEventPrivacyLevel
import dev.kord.common.entity.GuildScheduledEventEntityMetadata
import dev.kord.common.entity.ScheduledEntityType
import dev.kord.common.entity.Snowflake
import dev.kord.common.entity.optional.Optional
import dev.kord.core.behavior.createScheduledEvent
import dev.kordex.core.utils.scheduling.Scheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import net.dungeonhub.application.config.ConfigProperty
import net.dungeonhub.application.connection.DiscordConnection
import net.dungeonhub.application.enums.ServerProperty
import net.dungeonhub.application.loader.OnStart
import net.dungeonhub.application.loader.StartPriority
import net.dungeonhub.application.loader.StartupListener
import net.dungeonhub.application.misc.DhScheduler
import net.dungeonhub.cache.Cache
import net.dungeonhub.cache.memory.CacheElement
import net.dungeonhub.cache.retrieveElementNear
import net.dungeonhub.connection.SkillEventConnection
import net.dungeonhub.connection.StaticMessageConnection
import net.dungeonhub.enums.StaticMessageType
import net.dungeonhub.enums.SkillEventResultReason
import net.dungeonhub.enums.SkillEventResultStatus
import net.dungeonhub.application.service.StaticMessageService
import net.dungeonhub.enums.SkillEventStatus
import net.dungeonhub.hypixel.entities.skyblock.SkyblockProfiles
import net.dungeonhub.hypixel.provider.CacheApiClientProvider
import net.dungeonhub.hypixel.connection.HypixelApiConnection
import net.dungeonhub.model.skill_event.SkillEventModel
import net.dungeonhub.model.skill_event.SkillEventParticipantModel
import net.dungeonhub.model.skill_event.SkillEventParticipantUpdateModel
import net.dungeonhub.model.skill_event.SkillEventUpdateModel
import net.dungeonhub.model.static_message.StaticMessageCreationModel
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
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

    /** Whether native Discord server events are created for skill events of a server
     * (`skill_events_native_events` server property, defaults to true). */
    private fun nativeEventCreationEnabled(serverId: Long): Boolean {
        return ServerProperty.SKILL_EVENTS_NATIVE_EVENTS.getValue(serverId) != "false"
    }

    override suspend fun postStart() {
        if (::scheduler.isInitialized) {
            scheduler.cancel("Application was restarted.")
        }

        scheduler = DhScheduler()

        scheduler.schedule(30.seconds, startNow = true, name = "Skill-Events-Schedule", repeat = true) {
            processDueEvents()
        }

        // keep the static panels of active events up to date and deactivate cancelled ones
        scheduler.schedule(5.minutes, startNow = false, name = "Skill-Events-Panel-Schedule", repeat = true) {
            updateEventPanels()
        }
    }

    /**
     * Refreshes the static panels of active events with provisional standings and deactivates
     * the panels of cancelled events. Scheduled and finished events are deliberately skipped so
     * that ended events never cause additional message updates.
     */
    private suspend fun updateEventPanels() {
        // skip this wave while the update queue still has pending entries, so periodic updates
        // cannot pile up or starve the queue
        if (StaticMessageService.staticMessageUpdates.isNotEmpty()) return

        for (serverId in getServerIds()) {
            try {
                val connection = SkillEventConnection[serverId].authenticated()
                val staticConnection = StaticMessageConnection[serverId].authenticated()
                val panels = staticConnection.findStaticMessages(StaticMessageType.SkillEventPanel) ?: continue

                for (panel in panels) {
                    if (!panel.active) continue

                    // a shared panel stays active while any referenced event is still live
                    val statuses = panel.objectIds.mapNotNull { connection.getById(it)?.status }

                    when {
                        SkillEventStatus.Active in statuses -> StaticMessageService.updateStaticMessage(panel)

                        SkillEventStatus.Cancelled in statuses && statuses.none {
                            it == SkillEventStatus.Active || it == SkillEventStatus.Scheduled
                        } -> StaticMessageService.updateStaticMessage(panel)
                    }
                }
            } catch (exception: Exception) {
                logger.error("Couldn't update the skill event panels of server $serverId.", exception)
            }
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

    /** Cooldown between native Discord event creation retries of announced events. */
    private val nativeEventRetryAttempts = mutableMapOf<Long, Instant>()

    private fun shouldRetryNativeEvent(eventId: Long, now: Instant): Boolean {
        val lastAttempt = nativeEventRetryAttempts[eventId] ?: return true
        return !lastAttempt.isAfter(now.minus(Duration.ofMinutes(5)))
    }

    /** Native Discord event ids that were created but could not be persisted to the backend yet. */
    private val pendingNativeEventIds = mutableMapOf<Long, Long>()

    /** Creates or reuses the native Discord event id of an event and persists it, so a failed
     * write never causes a duplicate native event on a later attempt. */
    private suspend fun ensureNativeDiscordEvent(connection: SkillEventConnection, serverId: Long,
                                                  event: SkillEventModel) {
        if (event.discordEventId != null) return

        val discordEventId = pendingNativeEventIds[event.id]
            ?: createNativeDiscordEvent(serverId, event)?.also { pendingNativeEventIds[event.id] = it }

        if (discordEventId == null) return

        val updated = connection.updateEvent(event.id, SkillEventUpdateModel(discordEventId = discordEventId))

        if (updated != null) {
            pendingNativeEventIds.remove(event.id)
        } else {
            logger.warn("Couldn't persist the native event id of skill event ${event.id}, retaining it for the next attempt.")
        }
    }

    private suspend fun processServerEvents(serverId: Long, now: Instant) {
        val connection = SkillEventConnection[serverId].authenticated()

        val scheduled = connection.getAllEvents(SkillEventStatus.Scheduled) ?: return
        val active = connection.getAllEvents(SkillEventStatus.Active) ?: return

        // announce new events in their Discord channel through a static event panel
        val panels = StaticMessageConnection[serverId].authenticated()
            .findStaticMessages(StaticMessageType.SkillEventPanel) ?: emptyList()
        val panelEventIds = panels.flatMap { it.objectIds }.toSet()

        scheduled.filter { it.id !in panelEventIds }.forEach { event ->
            try {
                announceEvent(serverId, event)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                logger.error("Couldn't announce skill event ${event.id} (${event.name}).", exception)
            }
        }

        // retry native event creation of announced events that still miss it
        scheduled.filter {
            it.id in panelEventIds && it.discordEventId == null && it.startAt.isAfter(now)
                    && nativeEventCreationEnabled(serverId) && shouldRetryNativeEvent(it.id, now)
        }.forEach { event ->
            nativeEventRetryAttempts[event.id] = now
            ensureNativeDiscordEvent(connection, serverId, event)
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

        if (current.status == SkillEventStatus.Scheduled && !current.startAt.isAfter(now)) {
            startEvent(connection, current, now)
            current = connection.getById(current.id) ?: return
        }

        if (current.status == SkillEventStatus.Active) {
            if (!current.startAt.plus(snapshotTolerance).isBefore(now)) {
                retryStartingCaptures(connection, current, now)
            }

            if (!current.endAt.isAfter(now)) {
                finishEvent(connection, current, now)
            }
        }
    }

    /**
     * Announces a skill event by creating its static event panel in the event's channel and a
     * native Discord server event for it. The static message service sends and updates the
     * actual Discord message with the join/leave/leaderboard buttons, so users can manage or
     * disable the message through the static message features.
     */
    private suspend fun announceEvent(serverId: Long, event: SkillEventModel) {
        // persist the native event id immediately so a later failure cannot duplicate it
        ensureNativeDiscordEvent(SkillEventConnection[serverId].authenticated(), serverId, event)

        val staticMessage = StaticMessageConnection[serverId].authenticated().createStaticMessage(
            StaticMessageCreationModel(
                event.channelId, null, StaticMessageType.SkillEventPanel, listOf(event.id), null
            )
        )

        if (staticMessage == null) {
            logger.warn("Couldn't create the static event panel of skill event ${event.id} (${event.name}).")
            return
        }

        // queue the new panel so its Discord message is sent within seconds instead of waiting
        // for the next global static message refresh
        StaticMessageService.updateStaticMessage(staticMessage)

        logger.info("Announced skill event ${event.id} (${event.name}) in channel ${event.channelId}.")
    }

    /**
     * Creates a native Discord server event for a skill event so it shows up in the server
     * calendar. Returns the Discord event id, or `null` when the creation failed (for example
     * because the bot is missing the manage-events permission).
     */
    private suspend fun createNativeDiscordEvent(serverId: Long, event: SkillEventModel): Long? {
        if (!nativeEventCreationEnabled(serverId)) return null

        val guild = DiscordConnection.bot.kordRef.getGuildOrNull(Snowflake(serverId)) ?: return null

        return try {
            guild.createScheduledEvent(
                name = event.name,
                privacyLevel = GuildScheduledEventPrivacyLevel.GuildOnly,
                scheduledStartTime = event.startAt.toKotlinInstant(),
                entityType = ScheduledEntityType.External
            ) {
                description = "Hypixel SkyBlock ${event.skill.name.removeSuffix("Skill")} competition!\n" +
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

        if (connection.updateEvent(event.id, SkillEventUpdateModel(status = SkillEventStatus.Active)) != null) {
            logger.info("Skill event ${event.id} (${event.name}) is now active.")
            StaticMessageService.updateStaticMessages(
                event.discordServer.id, StaticMessageType.SkillEventPanel, listOf(event.id)
            )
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
        val allFinalized = participants.all { it.resultStatus != SkillEventResultStatus.Pending }
        val graceExpired = !now.isBefore(event.endAt.plus(snapshotTolerance))

        // Wait out the tolerance window for failed ending captures, unless every participant
        // already has a final result. Afterwards remaining participants are marked incomplete.
        if (allFinalized || graceExpired) {
            participants.filter { it.resultStatus == SkillEventResultStatus.Pending }.forEach { participant ->
                val reason = if (participant.startingXp == null) {
                    SkillEventResultReason.NoStartingData
                } else {
                    SkillEventResultReason.NoEndingSnapshot
                }

                connection.updateParticipant(
                    event.id, participant.user.id,
                    SkillEventParticipantUpdateModel(
                        resultStatus = SkillEventResultStatus.Incomplete,
                        resultReason = reason
                    )
                )
            }

            if (connection.updateEvent(event.id, SkillEventUpdateModel(status = SkillEventStatus.Finished)) != null) {
                logger.info("Skill event ${event.id} (${event.name}) is now finished.")

                // queue the panel update only after the finished write so the render shows the
                // final standings; later refreshes skip finished events
                StaticMessageService.updateStaticMessages(
                    event.discordServer.id, StaticMessageType.SkillEventPanel, listOf(event.id)
                )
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

        // Auto-select the profile when the participant didn't pick one before the event started.
        val profileId = participant.selectedProfileId ?: run {
            val resolved = SkillEventLogic.resolveProfileId(
                snapshot.value, null, participant.user.primarySkyblockProfile
            )

            resolved
        }

        val xp = profileId?.let {
            SkillEventLogic.extractSkillXp(snapshot.value, it, uuid, event.skill)
        }

        if (profileId == null || xp == null) {
            logger.warn(
                "Couldn't capture starting XP of participant {} in event {}: profile or member missing.",
                uuid, event.id
            )
            recordCaptureAttempt(event.id, participant, now)
            return
        }

        // persist a resolved fallback profile in the same write as the starting XP so a partial
        // write cannot leave starting XP without a selected profile behind
        val updateModel = SkillEventParticipantUpdateModel(
            startingXp = xp,
            startingSnapshotAt = snapshot.timeAdded
        )

        if (participant.selectedProfileId == null) {
            updateModel.selectedProfileId = profileId
        }

        if (connection.updateParticipant(event.id, participant.user.id, updateModel) == null) {
            logger.warn(
                "Couldn't save the starting XP of participant {} in event {}.",
                participant.user.id, event.id
            )
            recordCaptureAttempt(event.id, participant, now)
        }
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
        if (participant.resultStatus != SkillEventResultStatus.Pending || !shouldAttemptCapture(event.id, participant, now)) return

        val startingXp = participant.startingXp
        val selectedProfileId = participant.selectedProfileId

        if (startingXp == null || selectedProfileId == null) {
            connection.updateParticipant(
                event.id, participant.user.id,
                SkillEventParticipantUpdateModel(
                    resultStatus = SkillEventResultStatus.Incomplete,
                    resultReason = SkillEventResultReason.NoStartingData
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

        val endingXp = SkillEventLogic.extractSkillXp(snapshot.value, selectedProfileId, uuid, event.skill) ?: run {
            recordCaptureAttempt(event.id, participant, now)
            return
        }

        when (val result = SkillEventLogic.calculateXpGain(startingXp, endingXp)) {
            is SkillEventLogic.XpGainResult.Gained -> connection.updateParticipant(
                event.id, participant.user.id,
                SkillEventParticipantUpdateModel(
                    endingXp = endingXp,
                    endingSnapshotAt = snapshot.timeAdded,
                    resultStatus = SkillEventResultStatus.Ok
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
                        resultStatus = SkillEventResultStatus.Invalid,
                        resultReason = SkillEventResultReason.NegativeXpGain
                    )
                )
            }

            else -> connection.updateParticipant(
                event.id, participant.user.id,
                SkillEventParticipantUpdateModel(
                    resultStatus = SkillEventResultStatus.Incomplete,
                    resultReason = SkillEventResultReason.NoStartingData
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
     * Delegates to the wrapper's [Cache.retrieveElementNear]: when the active cache retains
     * history (database or disk cache), the latest snapshot within
     * `[boundary - tolerance, boundary + tolerance]` is queried, otherwise only the latest cached
     * snapshot is considered. Snapshots outside of the tolerance window are always rejected.
     */
    private fun selectSnapshot(uuid: UUID, boundary: Instant): CacheElement<SkyblockProfiles>? {
        val cache = CacheApiClientProvider.client.skyblockProfilesCache

        return cache.retrieveElementNear(uuid, boundary, snapshotTolerance)
    }

    /**
     * Calculates a provisional leaderboard for an active event from the latest available
     * snapshots. Provisional results are not persisted and must be clearly marked as such in
     * Discord. Participants without a snapshot after the event start are skipped.
     *
     * @return `null` when the participants couldn't be loaded from the backend, so that a
     * failed request is not mistaken for an empty leaderboard.
     */
    suspend fun getProvisionalEntries(event: SkillEventModel): List<Pair<SkillEventParticipantModel, Double>>? {
        val cache = CacheApiClientProvider.client.skyblockProfilesCache

        val participants = SkillEventConnection[event.discordServer.id].authenticated()
            .getParticipants(event.id) ?: return null

        return participants
            .filter { it.startingXp != null && it.selectedProfileId != null }
            .mapNotNull { participant ->
                val snapshot = cache.retrieveElement(participant.uuid) ?: return@mapNotNull null

                if (snapshot.timeAdded.isBefore(event.startAt)) return@mapNotNull null

                val xp = SkillEventLogic.extractSkillXp(
                    snapshot.value, participant.selectedProfileId!!, participant.uuid, event.skill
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
}
