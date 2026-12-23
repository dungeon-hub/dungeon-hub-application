package net.dungeonhub.application.events

import com.mongodb.client.model.Filters
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.ReturnDocument
import com.mongodb.client.model.Sorts
import com.mongodb.client.model.Updates
import net.dungeonhub.cache.database.MongoCacheProvider
import net.dungeonhub.hypixel.entities.skyblock.KnownSkill
import org.bson.Document
import org.bson.conversions.Bson
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID

/**
 * Persistence of [SkillEvent]s and their participants in MongoDB.
 *
 * The collections reuse the MongoDB connection of the Hypixel wrapper
 * ([MongoCacheProvider]) which the application already configures through its
 * `mongodb.*` settings. Events and participants are stored in their own collections:
 *
 * - `skill-events`: one document per event. The `_id` is the event UUID.
 * - `skill-event-participants`: one document per participant. The `_id` is
 *   `"<eventId>:<playerUuid>"`, which gives a uniqueness constraint per event and player
 *   and makes participant writes idempotent.
 *
 * All timestamps are stored as UTC [Date]s.
 */
object SkillEventRepository {
    private const val EVENTS_COLLECTION = "skill-events"
    private const val PARTICIPANTS_COLLECTION = "skill-event-participants"

    private const val FIELD_STATUS = "status"
    private const val FIELD_START_AT = "startAt"
    private const val FIELD_END_AT = "endAt"
    private const val FIELD_CREATED_AT = "createdAt"

    private const val FIELD_STARTING_SNAPSHOT_AT = "startingSnapshotAt"
    private const val FIELD_STARTING_ERROR_AT = "startingErrorAt"
    private const val FIELD_ENDING_SNAPSHOT_AT = "endingSnapshotAt"
    private const val FIELD_ENDING_ERROR_AT = "endingErrorAt"
    private const val FIELD_RESULT_STATUS = "resultStatus"

    private val eventsCollection
        get() = MongoCacheProvider.getCollection(EVENTS_COLLECTION)

    private val participantsCollection
        get() = MongoCacheProvider.getCollection(PARTICIPANTS_COLLECTION)

    fun createEvent(event: SkillEvent) {
        eventsCollection.insertOne(event.toDocument())
    }

    fun findEventById(id: UUID): SkillEvent? {
        return eventsCollection.find(Filters.eq("_id", id.toString())).first()?.toSkillEvent()
    }

    /**
     * Finds an event of a guild by its name. Scheduled and active events are preferred over
     * finished or cancelled ones so that reusing a name after an event ended stays unambiguous.
     */
    fun findEventByName(guildId: Long, name: String): SkillEvent? {
        val matches = eventsCollection.find(
            Filters.and(Filters.eq("guildId", guildId), Filters.eq("name", name))
        ).sort(Sorts.descending(FIELD_CREATED_AT)).into(mutableListOf())

        return matches.firstOrNull {
            it.getString(FIELD_STATUS) == SkillEventStatus.SCHEDULED.name
                    || it.getString(FIELD_STATUS) == SkillEventStatus.ACTIVE.name
        }?.toSkillEvent() ?: matches.firstOrNull()?.toSkillEvent()
    }

    fun findEventsByGuild(guildId: Long, limit: Int = 25): List<SkillEvent> {
        return eventsCollection.find(Filters.eq("guildId", guildId))
            .sort(Sorts.descending(FIELD_CREATED_AT))
            .limit(limit)
            .into(mutableListOf())
            .map { it.toSkillEvent() }
    }

    fun countActiveParticipants(eventId: UUID): Int {
        return participantsCollection.countDocuments(Filters.eq("eventId", eventId.toString())).toInt()
    }

    /**
     * Finds the events that may need lifecycle processing at [now]:
     * - scheduled events whose start time has passed,
     * - active events whose end time has passed,
     * - active events that are still inside their starting snapshot tolerance window
     *   (to retry failed starting captures).
     */
    fun findDueEvents(now: Instant, snapshotTolerance: Duration): List<SkillEvent> {
        val windowStart = now.minus(snapshotTolerance)

        val filter = Filters.or(
            Filters.and(
                Filters.eq(FIELD_STATUS, SkillEventStatus.SCHEDULED.name),
                Filters.lte(FIELD_START_AT, Date.from(now))
            ),
            Filters.and(
                Filters.eq(FIELD_STATUS, SkillEventStatus.ACTIVE.name),
                Filters.lte(FIELD_END_AT, Date.from(now))
            ),
            Filters.and(
                Filters.eq(FIELD_STATUS, SkillEventStatus.ACTIVE.name),
                Filters.gte(FIELD_START_AT, Date.from(windowStart))
            )
        )

        return eventsCollection.find(filter).into(mutableListOf()).map { it.toSkillEvent() }
    }

    /**
     * Atomically moves an event from [from] to [to]. Returns `false` when the event is not in
     * [from] anymore, which means another execution already processed it. This keeps the
     * lifecycle idempotent even when multiple executions run concurrently.
     */
    fun transitionStatus(id: UUID, from: SkillEventStatus, to: SkillEventStatus): Boolean {
        val filter = Filters.and(
            Filters.eq("_id", id.toString()),
            Filters.eq(FIELD_STATUS, from.name)
        )

        return eventsCollection.findOneAndUpdate(
            filter,
            Updates.set(FIELD_STATUS, to.name),
            FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)
        ) != null
    }

    /** Cancels a scheduled or active event. Returns `false` when the event cannot be cancelled. */
    fun cancelEvent(id: UUID): Boolean {
        val filter = Filters.and(
            Filters.eq("_id", id.toString()),
            Filters.`in`(FIELD_STATUS, SkillEventStatus.SCHEDULED.name, SkillEventStatus.ACTIVE.name)
        )

        return eventsCollection.findOneAndUpdate(
            filter,
            Updates.set(FIELD_STATUS, SkillEventStatus.CANCELLED.name),
            FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)
        ) != null
    }

    /** Stores the id of the native Discord event that was created for an event. */
    fun setDiscordEventId(id: UUID, discordEventId: Long) {
        eventsCollection.updateOne(
            Filters.eq("_id", id.toString()),
            Updates.set("discordEventId", discordEventId)
        )
    }

    fun addParticipant(participant: SkillEventParticipant) {
        participantsCollection.insertOne(participant.toDocument())
    }

    fun removeParticipant(eventId: UUID, uuid: UUID) {
        participantsCollection.deleteOne(Filters.eq("_id", participantId(eventId, uuid)))
    }

    fun findParticipant(eventId: UUID, uuid: UUID): SkillEventParticipant? {
        return participantsCollection.find(Filters.eq("_id", participantId(eventId, uuid)))
            .first()?.toParticipant()
    }

    fun findParticipantByUser(eventId: UUID, userId: Long): SkillEventParticipant? {
        return participantsCollection.find(
            Filters.and(
                Filters.eq("eventId", eventId.toString()),
                Filters.eq("userId", userId)
            )
        ).first()?.toParticipant()
    }

    fun findParticipants(eventId: UUID): List<SkillEventParticipant> {
        return participantsCollection.find(Filters.eq("eventId", eventId.toString()))
            .into(mutableListOf())
            .map { it.toParticipant() }
    }

    private fun participantId(eventId: UUID, uuid: UUID): String = "$eventId:$uuid"

    /**
     * Writes a successful starting capture. Only applies when no starting snapshot was
     * captured yet and the last failed attempt is older than [retryInterval] (or there was
     * no failed attempt), which bounds how often the Hypixel API is called.
     */
    fun captureStarting(
        eventId: UUID,
        uuid: UUID,
        xp: Double,
        snapshotAt: Instant,
        profileId: UUID,
        now: Instant,
        retryInterval: Duration
    ): Boolean {
        val filter = startingCaptureFilter(eventId, uuid, now, retryInterval)

        val update = Updates.combine(
            Updates.set("startingXp", xp),
            Updates.set(FIELD_STARTING_SNAPSHOT_AT, Date.from(snapshotAt)),
            Updates.set("startingProfileId", profileId.toString()),
            Updates.unset(FIELD_STARTING_ERROR_AT)
        )

        return participantsCollection.updateOne(filter, update).modifiedCount > 0
    }

    /** Records a failed starting capture attempt for retry cooldown. */
    fun recordStartingError(eventId: UUID, uuid: UUID, now: Instant, retryInterval: Duration): Boolean {
        val filter = startingCaptureFilter(eventId, uuid, now, retryInterval)

        return participantsCollection.updateOne(
            filter,
            Updates.set(FIELD_STARTING_ERROR_AT, Date.from(now))
        ).modifiedCount > 0
    }

    private fun startingCaptureFilter(eventId: UUID, uuid: UUID, now: Instant, retryInterval: Duration): Bson {
        val cooldown = Date.from(now.minus(retryInterval))

        return Filters.and(
            Filters.eq("_id", participantId(eventId, uuid)),
            Filters.eq(FIELD_STARTING_SNAPSHOT_AT, null),
            Filters.or(
                Filters.eq(FIELD_STARTING_ERROR_AT, null),
                Filters.lte(FIELD_STARTING_ERROR_AT, cooldown)
            )
        )
    }

    /**
     * Writes a successful ending capture together with the finalized result of the participant.
     * Only applies while the result is still pending and the last failed attempt is older than
     * [retryInterval] (or there was no failed attempt).
     */
    fun captureEnding(
        eventId: UUID,
        uuid: UUID,
        xp: Double,
        snapshotAt: Instant,
        gainedXp: Double?,
        resultStatus: SkillEventResultStatus,
        resultReason: SkillEventResultReason?,
        now: Instant,
        retryInterval: Duration
    ): Boolean {
        val filter = endingCaptureFilter(eventId, uuid, now, retryInterval)

        val updates = mutableListOf<Bson>(
            Updates.set("endingXp", xp),
            Updates.set(FIELD_ENDING_SNAPSHOT_AT, Date.from(snapshotAt)),
            Updates.set(FIELD_RESULT_STATUS, resultStatus.name),
            Updates.unset(FIELD_ENDING_ERROR_AT),
            Updates.unset("endingError")
        )

        if (gainedXp != null) {
            updates.add(Updates.set("gainedXp", gainedXp))
        } else {
            updates.add(Updates.unset("gainedXp"))
        }

        if (resultReason != null) {
            updates.add(Updates.set("resultReason", resultReason.name))
        } else {
            updates.add(Updates.unset("resultReason"))
        }

        return participantsCollection.updateOne(filter, Updates.combine(updates)).modifiedCount > 0
    }

    /** Finalizes a participant without ending data as incomplete. */
    fun finalizeIncomplete(
        eventId: UUID,
        uuid: UUID,
        reason: SkillEventResultReason
    ): Boolean {
        val filter = Filters.and(
            Filters.eq("_id", participantId(eventId, uuid)),
            Filters.eq(FIELD_RESULT_STATUS, SkillEventResultStatus.PENDING.name)
        )

        val update = Updates.combine(
            Updates.set(FIELD_RESULT_STATUS, SkillEventResultStatus.INCOMPLETE.name),
            Updates.set("resultReason", reason.name)
        )

        return participantsCollection.updateOne(filter, update).modifiedCount > 0
    }

    /** Records a failed ending capture attempt for retry cooldown. */
    fun recordEndingError(
        eventId: UUID,
        uuid: UUID,
        reason: SkillEventResultReason,
        now: Instant,
        retryInterval: Duration
    ): Boolean {
        val filter = endingCaptureFilter(eventId, uuid, now, retryInterval)

        val update = Updates.combine(
            Updates.set(FIELD_ENDING_ERROR_AT, Date.from(now)),
            Updates.set("endingError", reason.name)
        )

        return participantsCollection.updateOne(filter, update).modifiedCount > 0
    }

    private fun endingCaptureFilter(eventId: UUID, uuid: UUID, now: Instant, retryInterval: Duration): Bson {
        val cooldown = Date.from(now.minus(retryInterval))

        return Filters.and(
            Filters.eq("_id", participantId(eventId, uuid)),
            Filters.eq(FIELD_RESULT_STATUS, SkillEventResultStatus.PENDING.name),
            Filters.or(
                Filters.eq(FIELD_ENDING_ERROR_AT, null),
                Filters.lte(FIELD_ENDING_ERROR_AT, cooldown)
            )
        )
    }

    /**
     * Finalizes all still pending participants of an event as incomplete. Used when an event
     * is finished: participants whose ending capture never succeeded must not stay pending.
     */
    fun finalizeRemainingResults(eventId: UUID) {
        val pending = participantsCollection.find(
            Filters.and(
                Filters.eq("eventId", eventId.toString()),
                Filters.eq(FIELD_RESULT_STATUS, SkillEventResultStatus.PENDING.name)
            )
        ).into(mutableListOf())

        for (document in pending) {
            val participant = document.toParticipant()
            val reason = if (participant.startingXp == null) {
                SkillEventResultReason.NO_STARTING_DATA
            } else {
                participant.endingError ?: SkillEventResultReason.NO_ENDING_SNAPSHOT
            }

            finalizeIncomplete(eventId, participant.uuid, reason)
        }
    }

    private fun SkillEvent.toDocument(): Document {
        return Document()
            .append("_id", id.toString())
            .append("guildId", guildId)
            .append("name", name)
            .append("skill", skill.name)
            .append(FIELD_STATUS, status.name)
            .append("createdBy", createdBy)
            .append("discordEventId", discordEventId)
            .append("createdAt", Date.from(createdAt))
            .append(FIELD_START_AT, Date.from(startAt))
            .append(FIELD_END_AT, Date.from(endAt))
    }

    private fun Document.toSkillEvent(): SkillEvent {
        return SkillEvent(
            id = UUID.fromString(getString("_id")),
            guildId = getLong("guildId"),
            name = getString("name"),
            skill = KnownSkill.valueOf(getString("skill")),
            status = SkillEventStatus.valueOf(getString(FIELD_STATUS)),
            createdAt = getRequiredDate("createdAt").toInstant(),
            startAt = getRequiredDate(FIELD_START_AT).toInstant(),
            endAt = getRequiredDate(FIELD_END_AT).toInstant(),
            createdBy = getLong("createdBy"),
            discordEventId = (get("discordEventId") as? Number)?.toLong()
        )
    }

    private fun SkillEventParticipant.toDocument(): Document {
        return Document()
            .append("_id", participantId(eventId, uuid))
            .append("eventId", eventId.toString())
            .append("userId", userId)
            .append("uuid", uuid.toString())
            .append("preferredProfileId", preferredProfileId?.toString())
            .append("joinedAt", Date.from(joinedAt))
            .append(FIELD_RESULT_STATUS, resultStatus.name)
    }

    private fun Document.toParticipant(): SkillEventParticipant {
        return SkillEventParticipant(
            eventId = UUID.fromString(getString("eventId")),
            userId = getLong("userId"),
            uuid = UUID.fromString(getString("uuid")),
            preferredProfileId = getString("preferredProfileId")?.let { UUID.fromString(it) },
            joinedAt = getRequiredDate("joinedAt").toInstant(),
            startingXp = getDouble("startingXp"),
            startingSnapshotAt = getDate(FIELD_STARTING_SNAPSHOT_AT)?.toInstant(),
            startingProfileId = getString("startingProfileId")?.let { UUID.fromString(it) },
            startingErrorAt = getDate(FIELD_STARTING_ERROR_AT)?.toInstant(),
            endingXp = getDouble("endingXp"),
            endingSnapshotAt = getDate(FIELD_ENDING_SNAPSHOT_AT)?.toInstant(),
            endingErrorAt = getDate(FIELD_ENDING_ERROR_AT)?.toInstant(),
            endingError = getString("endingError")?.let { SkillEventResultReason.valueOf(it) },
            gainedXp = getDouble("gainedXp"),
            resultStatus = SkillEventResultStatus.valueOf(getString(FIELD_RESULT_STATUS)),
            resultReason = getString("resultReason")?.let { SkillEventResultReason.valueOf(it) }
        )
    }

    private fun Document.getDate(key: String): Date? = get(key) as? Date

    private fun Document.getRequiredDate(key: String): Date =
        getDate(key) ?: throw IllegalStateException("Missing required date field '$key'")

    private fun Document.getDouble(key: String): Double? = (get(key) as? Number)?.toDouble()
}
