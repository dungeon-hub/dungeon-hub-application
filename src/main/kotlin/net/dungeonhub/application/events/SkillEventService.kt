package net.dungeonhub.application.events

import dev.kordex.core.utils.scheduling.Scheduler
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import net.dungeonhub.application.config.ConfigProperty
import net.dungeonhub.application.loader.OnStart
import net.dungeonhub.application.loader.StartPriority
import net.dungeonhub.application.loader.StartupListener
import net.dungeonhub.application.misc.DhScheduler
import net.dungeonhub.cache.HistoricalCache
import net.dungeonhub.cache.memory.CacheElement
import net.dungeonhub.hypixel.entities.skyblock.SkyblockProfiles
import net.dungeonhub.hypixel.provider.CacheApiClientProvider
import net.dungeonhub.hypixel.connection.HypixelApiConnection
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaInstant

/**
 * Runs the lifecycle of [SkillEvent]s: starting events, capturing starting and ending XP
 * from profile snapshots of the Hypixel wrapper cache and finishing events.
 *
 * Lifecycle and snapshot selection strategy:
 *
 * 1. A scheduled event is started once its [SkillEvent.startAt] has passed. Before the status
 *    changes to [SkillEventStatus.ACTIVE], a fresh profile load is forced for every participant
 *    (which stores a new snapshot in the wrapper cache) and the participant's starting XP is
 *    read from the snapshot closest to the start time.
 * 2. An active event is finished once its [SkillEvent.endAt] has passed. The ending XP is read
 *    from the snapshot closest to the end time and the final result is persisted on the
 *    participant, so finished leaderboards stay stable.
 * 3. Snapshots are only accepted within `[boundary - tolerance, boundary + tolerance]`
 *    ([snapshotTolerance]). Snapshots outside of this window are rejected: an old starting
 *    snapshot would include XP gained before the event, and an old ending snapshot would miss
 *    a significant part of the event. Participants without a sufficiently recent snapshot are
 *    marked as incomplete instead of receiving an inaccurate score.
 * 4. The comparison always uses the profile that was selected at the event start
 *    ([SkillEventParticipant.startingProfileId]), so switching profiles does not silently
 *    produce misleading results.
 *
 * Reliability:
 * - The scheduler only triggers processing; all state lives in MongoDB. On application start
 *   ([postStart]) due events are reconciled with the current time, so scheduled and active
 *   events survive restarts.
 * - Status transitions are atomic compare-and-set operations, and participant captures are
 *   written only once. Repeated or concurrent executions are therefore idempotent.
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

    /** Processes all events whose lifecycle needs to advance at the current time. */
    suspend fun processDueEvents() {
        val now = Clock.System.now().toJavaInstant()

        val dueEvents = try {
            SkillEventRepository.findDueEvents(now, snapshotTolerance)
        } catch (exception: Exception) {
            logger.error("Couldn't load due skill events.", exception)
            return
        }

        for (event in dueEvents) {
            try {
                progressEvent(event, now)
            } catch (exception: Exception) {
                logger.error("Couldn't process skill event ${event.id} (${event.name}).", exception)
            }
        }
    }

    private suspend fun progressEvent(event: SkillEvent, now: Instant) {
        var current = event

        if (current.status == SkillEventStatus.SCHEDULED && !current.startAt.isAfter(now)) {
            startEvent(current, now)
            current = SkillEventRepository.findEventById(current.id) ?: return
        }

        if (current.status == SkillEventStatus.ACTIVE) {
            if (!current.startAt.plus(snapshotTolerance).isBefore(now)) {
                retryStartingCaptures(current, now)
            }

            if (!current.endAt.isAfter(now)) {
                finishEvent(current, now)
            }
        }
    }

    private suspend fun startEvent(event: SkillEvent, now: Instant) {
        logger.info("Starting skill event ${event.id} (${event.name}).")

        captureStartingXp(event, SkillEventRepository.findParticipants(event.id), now)

        if (SkillEventRepository.transitionStatus(event.id, SkillEventStatus.SCHEDULED, SkillEventStatus.ACTIVE)) {
            logger.info("Skill event ${event.id} (${event.name}) is now active.")
        }
    }

    private suspend fun retryStartingCaptures(event: SkillEvent, now: Instant) {
        val missing = SkillEventRepository.findParticipants(event.id)
            .filter { it.startingSnapshotAt == null }

        if (missing.isNotEmpty()) {
            captureStartingXp(event, missing, now)
        }
    }

    private suspend fun finishEvent(event: SkillEvent, now: Instant) {
        logger.info("Finishing skill event ${event.id} (${event.name}).")

        captureEndingXp(event, SkillEventRepository.findParticipants(event.id), now)

        val participants = SkillEventRepository.findParticipants(event.id)
        val allFinalized = participants.all { it.resultStatus != SkillEventResultStatus.PENDING }
        val graceExpired = !now.isBefore(event.endAt.plus(snapshotTolerance))

        // Wait out the tolerance window for failed ending captures, unless every participant
        // already has a final result. Afterwards remaining participants are marked incomplete.
        if (allFinalized || graceExpired) {
            SkillEventRepository.finalizeRemainingResults(event.id)

            if (SkillEventRepository.transitionStatus(event.id, SkillEventStatus.ACTIVE, SkillEventStatus.FINISHED)) {
                logger.info("Skill event ${event.id} (${event.name}) is now finished.")
            }
        }
    }

    private suspend fun captureStartingXp(
        event: SkillEvent,
        participants: List<SkillEventParticipant>,
        now: Instant
    ) {
        participants.chunked(CAPTURE_BATCH_SIZE).forEach { batch ->
            coroutineScope {
                batch.map { participant ->
                    launch { captureStartingXp(event, participant, now) }
                }.joinAll()
            }
        }
    }

    private suspend fun captureStartingXp(event: SkillEvent, participant: SkillEventParticipant, now: Instant) {
        if (participant.startingSnapshotAt != null) return

        val uuid = participant.uuid
        refreshProfiles(uuid)

        val snapshot = selectSnapshot(uuid, event.startAt) ?: run {
            SkillEventRepository.recordStartingError(event.id, uuid, now, captureRetryInterval)
            return
        }

        val profileId = SkillEventLogic.resolveStartProfileId(snapshot.value, participant.preferredProfileId)
        val xp = profileId?.let { SkillEventLogic.extractSkillXp(snapshot.value, it, uuid, event.skill) }

        if (profileId == null || xp == null) {
            logger.warn(
                "Couldn't capture starting XP of participant {} in event {}: profile or member missing.",
                uuid, event.id
            )
            SkillEventRepository.recordStartingError(event.id, uuid, now, captureRetryInterval)
            return
        }

        SkillEventRepository.captureStarting(
            event.id, uuid, xp, snapshot.timeAdded, profileId, now, captureRetryInterval
        )
    }

    private suspend fun captureEndingXp(
        event: SkillEvent,
        participants: List<SkillEventParticipant>,
        now: Instant
    ) {
        participants.chunked(CAPTURE_BATCH_SIZE).forEach { batch ->
            coroutineScope {
                batch.map { participant ->
                    launch { captureEndingXp(event, participant, now) }
                }.joinAll()
            }
        }
    }

    private suspend fun captureEndingXp(event: SkillEvent, participant: SkillEventParticipant, now: Instant) {
        if (participant.resultStatus != SkillEventResultStatus.PENDING) return

        val startingXp = participant.startingXp
        val startingProfileId = participant.startingProfileId

        if (startingXp == null || startingProfileId == null) {
            SkillEventRepository.finalizeIncomplete(
                event.id, participant.uuid, SkillEventResultReason.NO_STARTING_DATA
            )
            return
        }

        val uuid = participant.uuid
        refreshProfiles(uuid)

        val snapshot = selectSnapshot(uuid, event.endAt) ?: run {
            SkillEventRepository.recordEndingError(
                event.id, uuid, SkillEventResultReason.NO_ENDING_SNAPSHOT, now, captureRetryInterval
            )
            return
        }

        val endingXp = SkillEventLogic.extractSkillXp(snapshot.value, startingProfileId, uuid, event.skill) ?: run {
            SkillEventRepository.recordEndingError(
                event.id, uuid, SkillEventResultReason.ENDING_PROFILE_NOT_FOUND, now, captureRetryInterval
            )
            return
        }

        when (val result = SkillEventLogic.calculateXpGain(startingXp, endingXp)) {
            is SkillEventLogic.XpGainResult.Gained -> SkillEventRepository.captureEnding(
                event.id, uuid, endingXp, snapshot.timeAdded, result.amount,
                SkillEventResultStatus.OK, null, now, captureRetryInterval
            )

            is SkillEventLogic.XpGainResult.NegativeGain -> {
                logger.warn(
                    "Negative XP gain of participant {} in event {}: {} -> {}. Marking result as invalid.",
                    uuid, event.id, startingXp, endingXp
                )
                SkillEventRepository.captureEnding(
                    event.id, uuid, endingXp, snapshot.timeAdded, result.amount,
                    SkillEventResultStatus.INVALID, SkillEventResultReason.NEGATIVE_XP_GAIN, now, captureRetryInterval
                )
            }

            else -> SkillEventRepository.finalizeIncomplete(
                event.id, participant.uuid, SkillEventResultReason.NO_STARTING_DATA
            )
        }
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
    fun getProvisionalEntries(event: SkillEvent): List<Pair<SkillEventParticipant, Double>> {
        val cache = CacheApiClientProvider.client.skyblockProfilesCache

        return SkillEventRepository.findParticipants(event.id)
            .filter { it.startingXp != null && it.startingProfileId != null }
            .mapNotNull { participant ->
                val snapshot = cache.retrieveElement(participant.uuid) ?: return@mapNotNull null

                if (snapshot.timeAdded.isBefore(event.startAt)) return@mapNotNull null

                val xp = SkillEventLogic.extractSkillXp(
                    snapshot.value, participant.startingProfileId!!, participant.uuid, event.skill
                ) ?: return@mapNotNull null

                when (val result = SkillEventLogic.calculateXpGain(participant.startingXp, xp)) {
                    is SkillEventLogic.XpGainResult.Gained -> participant to result.amount
                    else -> null
                }
            }
            .sortedWith(
                compareByDescending<Pair<SkillEventParticipant, Double>> { it.second }
                    .thenBy { it.first.userId }
            )
    }
}
