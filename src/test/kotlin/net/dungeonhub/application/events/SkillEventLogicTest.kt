package net.dungeonhub.application.events

import net.dungeonhub.enums.SkillEventResultStatus
import net.dungeonhub.hypixel.entities.skyblock.CurrentMember
import net.dungeonhub.hypixel.entities.skyblock.KnownSkill
import net.dungeonhub.hypixel.entities.skyblock.MemberLeveling
import net.dungeonhub.hypixel.entities.skyblock.MemberProfileData
import net.dungeonhub.hypixel.entities.skyblock.Skill
import net.dungeonhub.hypixel.entities.skyblock.SkyblockProfile
import net.dungeonhub.hypixel.entities.skyblock.SkyblockProfiles
import net.dungeonhub.hypixel.entities.skyblock.misc.MemberPlayerData
import net.dungeonhub.hypixel.entities.skyblock.misc.ProfileGameMode
import net.dungeonhub.model.discord_server.DiscordServerModel
import net.dungeonhub.model.discord_user.DiscordUserModel
import net.dungeonhub.model.skill_event.SkillEventModel
import net.dungeonhub.model.skill_event.SkillEventParticipantModel
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SkillEventLogicTest {
    private val now: Instant = Instant.parse("2025-01-01T12:00:00Z")

    @Test
    fun testSnapshotTolerance() {
        val boundary = Instant.parse("2025-01-01T12:00:00Z")
        val tolerance = Duration.ofMinutes(30)

        assertTrue(SkillEventLogic.isWithinSnapshotTolerance(boundary, boundary, tolerance))
        assertTrue(
            SkillEventLogic.isWithinSnapshotTolerance(boundary.minus(tolerance), boundary, tolerance)
        )
        assertTrue(
            SkillEventLogic.isWithinSnapshotTolerance(boundary.plus(tolerance), boundary, tolerance)
        )
        assertTrue(
            SkillEventLogic.isWithinSnapshotTolerance(boundary.minus(Duration.ofMinutes(29)), boundary, tolerance)
        )
        assertTrue(
            SkillEventLogic.isWithinSnapshotTolerance(boundary.plus(Duration.ofMinutes(29)), boundary, tolerance)
        )

        assertTrue(
            !SkillEventLogic.isWithinSnapshotTolerance(boundary.minus(Duration.ofMinutes(31)), boundary, tolerance)
        )
        assertTrue(
            !SkillEventLogic.isWithinSnapshotTolerance(boundary.plus(Duration.ofMinutes(31)), boundary, tolerance)
        )
        assertTrue(
            !SkillEventLogic.isWithinSnapshotTolerance(boundary.minus(Duration.ofDays(1)), boundary, tolerance)
        )
    }

    @Test
    fun testCalculateXpGain() {
        assertEquals(
            SkillEventLogic.XpGainResult.Gained(500.0),
            SkillEventLogic.calculateXpGain(1000.0, 1500.0)
        )

        assertEquals(
            SkillEventLogic.XpGainResult.Gained(0.0),
            SkillEventLogic.calculateXpGain(1000.0, 1000.0)
        )

        assertEquals(
            SkillEventLogic.XpGainResult.MissingStartingXp,
            SkillEventLogic.calculateXpGain(null, 1500.0)
        )

        assertEquals(
            SkillEventLogic.XpGainResult.MissingEndingXp,
            SkillEventLogic.calculateXpGain(1000.0, null)
        )

        assertEquals(
            SkillEventLogic.XpGainResult.MissingStartingXp,
            SkillEventLogic.calculateXpGain(null, null)
        )

        assertEquals(
            SkillEventLogic.XpGainResult.NegativeGain(-500.0),
            SkillEventLogic.calculateXpGain(1500.0, 1000.0)
        )
    }

    @Test
    fun testResolveStartProfileId() {
        val owner = UUID.randomUUID()
        val preferred = UUID.randomUUID()
        val selected = UUID.randomUUID()
        val other = UUID.randomUUID()

        val profiles = SkyblockProfiles(
            owner,
            listOf(
                profile(preferred, selected = false),
                profile(selected, selected = true),
                profile(other, selected = false)
            )
        )

        // the preferred profile wins when it exists
        assertEquals(preferred, SkillEventLogic.resolveStartProfileId(profiles, preferred))

        // otherwise the selected profile is used
        assertEquals(selected, SkillEventLogic.resolveStartProfileId(profiles, UUID.randomUUID()))
        assertEquals(selected, SkillEventLogic.resolveStartProfileId(profiles, null))

        // without a selected profile the first one is used
        val noSelection = SkyblockProfiles(owner, listOf(profile(other, selected = false)))
        assertEquals(other, SkillEventLogic.resolveStartProfileId(noSelection, null))

        // players without profiles have no starting profile
        assertNull(SkillEventLogic.resolveStartProfileId(SkyblockProfiles(owner, emptyList()), null))
    }

    @Test
    fun testExtractSkillXp() {
        val owner = UUID.randomUUID()
        val profileId = UUID.randomUUID()
        val otherProfileId = UUID.randomUUID()

        val member = currentMember(
            owner,
            mapOf(KnownSkill.Farming to 1234.5, KnownSkill.Mining to 42.0)
        )

        val profiles = SkyblockProfiles(
            owner,
            listOf(profile(profileId, members = listOf(member), selected = true))
        )

        assertEquals(1234.5, SkillEventLogic.extractSkillXp(profiles, profileId, owner, KnownSkill.Farming))
        assertEquals(42.0, SkillEventLogic.extractSkillXp(profiles, profileId, owner, KnownSkill.Mining))

        // a skill without an entry counts as 0 XP
        assertEquals(0.0, SkillEventLogic.extractSkillXp(profiles, profileId, owner, KnownSkill.Combat))

        // missing profile or missing member means missing data, not zero XP
        assertNull(SkillEventLogic.extractSkillXp(profiles, otherProfileId, owner, KnownSkill.Farming))
        assertNull(SkillEventLogic.extractSkillXp(profiles, profileId, UUID.randomUUID(), KnownSkill.Farming))
    }

    @Test
    fun testRankParticipants() {
        val participants = listOf(
            participant(userId = 1, gainedXp = 100.0, status = SkillEventResultStatus.OK),
            participant(userId = 2, gainedXp = 300.0, status = SkillEventResultStatus.OK),
            participant(userId = 3, gainedXp = 300.0, status = SkillEventResultStatus.OK),
            participant(userId = 4, gainedXp = null, status = SkillEventResultStatus.INCOMPLETE),
            participant(userId = 5, gainedXp = (-50.0), status = SkillEventResultStatus.INVALID),
            participant(userId = 6, gainedXp = null, status = SkillEventResultStatus.PENDING)
        )

        val result = SkillEventLogic.rankParticipants(participants)

        // sorted by gained XP descending, ties broken deterministically by user id
        assertEquals(listOf(2L, 3L, 1L), result.ranked.map { it.participant.user.id })
        assertEquals(listOf(1, 2, 3), result.ranked.map { it.rank })

        // incomplete, invalid and pending participants are not ranked
        assertEquals(listOf(4L, 5L, 6L), result.notRanked.map { it.user.id }.sorted())
    }

    @Test
    fun testRankParticipantsEmpty() {
        val result = SkillEventLogic.rankParticipants(emptyList())

        assertTrue(result.ranked.isEmpty())
        assertTrue(result.notRanked.isEmpty())
    }

    private fun profile(
        profileId: UUID,
        members: List<CurrentMember> = emptyList(),
        selected: Boolean = false
    ): SkyblockProfile {
        return SkyblockProfile(
            profileId,
            members,
            null,
            null,
            null,
            selected,
            ProfileGameMode.Default
        )
    }

    private fun currentMember(uuid: UUID, experience: Map<KnownSkill, Double>): CurrentMember {
        val mutableExperience = mutableMapOf<Skill, Double>()
        experience.forEach { (skill, xp) -> mutableExperience[skill] = xp }

        return CurrentMember(
            uuid,
            MemberProfileData(null, null, null, null, false),
            MemberLeveling(0),
            MemberPlayerData(mutableExperience, null, null),
            null,
            null,
            emptyMap(),
            emptyMap(),
            null,
            null,
            null,
            null,
            null,
            null
        )
    }

    private fun participant(
        userId: Long,
        gainedXp: Double?,
        status: SkillEventResultStatus
    ): SkillEventParticipantModel {
        return SkillEventParticipantModel(
            id = userId,
            event = SkillEventModel(
                id = 1,
                discordServer = DiscordServerModel(1),
                name = "Test Event",
                skill = "Farming",
                status = net.dungeonhub.enums.SkillEventStatus.FINISHED,
                createdAt = now,
                startAt = now,
                endAt = now,
                createdBy = 1,
                channelId = 1,
                discordMessageId = null,
                discordEventId = null
            ),
            user = DiscordUserModel(userId, null, null),
            uuid = UUID.randomUUID(),
            preferredProfileId = null,
            joinedAt = now,
            startingXp = gainedXp,
            startingSnapshotAt = null,
            startingProfileId = null,
            endingXp = gainedXp,
            endingSnapshotAt = null,
            gainedXp = gainedXp,
            resultStatus = status,
            resultReason = null
        )
    }
}
