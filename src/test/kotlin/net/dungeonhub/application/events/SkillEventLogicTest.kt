package net.dungeonhub.application.events

import net.dungeonhub.enums.SkillEventResultStatus
import net.dungeonhub.enums.SkillEventType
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
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SkillEventLogicTest {
    private val now: Instant = Instant.parse("2025-01-01T12:00:00Z")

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
    fun testResolveProfileId() {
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

        // the selected profile wins when it exists
        assertEquals(selected, SkillEventLogic.resolveProfileId(profiles, selected, preferred))
        assertEquals(other, SkillEventLogic.resolveProfileId(profiles, other, preferred))

        // otherwise the primary profile of the linked account is used
        assertEquals(preferred, SkillEventLogic.resolveProfileId(profiles, UUID.randomUUID(), preferred))
        assertEquals(selected, SkillEventLogic.resolveProfileId(profiles, null, UUID.randomUUID()))

        // without a primary profile the selected profile is used
        assertEquals(selected, SkillEventLogic.resolveProfileId(profiles, null, null))

        // without a selected profile the first one is used
        val noSelection = SkyblockProfiles(owner, listOf(profile(other, selected = false)))
        assertEquals(other, SkillEventLogic.resolveProfileId(noSelection, null, null))

        // players without profiles have no profile to choose
        assertNull(SkillEventLogic.resolveProfileId(SkyblockProfiles(owner, emptyList()), null, null))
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

        assertEquals(1234.5, SkillEventLogic.extractSkillXp(profiles, profileId, owner, SkillEventType.FarmingSkill))
        assertEquals(42.0, SkillEventLogic.extractSkillXp(profiles, profileId, owner, SkillEventType.MiningSkill))

        // a skill without an entry counts as 0 XP
        assertEquals(0.0, SkillEventLogic.extractSkillXp(profiles, profileId, owner, SkillEventType.CombatSkill))

        // missing profile or missing member means missing data, not zero XP
        assertNull(SkillEventLogic.extractSkillXp(profiles, otherProfileId, owner, SkillEventType.FarmingSkill))
        assertNull(SkillEventLogic.extractSkillXp(profiles, profileId, UUID.randomUUID(), SkillEventType.FarmingSkill))
    }

    @Test
    fun testRankParticipants() {
        val participants = listOf(
            participant(userId = 1, gainedXp = 100.0, status = SkillEventResultStatus.Ok),
            participant(userId = 2, gainedXp = 300.0, status = SkillEventResultStatus.Ok),
            participant(userId = 3, gainedXp = 300.0, status = SkillEventResultStatus.Ok),
            participant(userId = 4, gainedXp = null, status = SkillEventResultStatus.Incomplete),
            participant(userId = 5, gainedXp = (-50.0), status = SkillEventResultStatus.Invalid),
            participant(userId = 6, gainedXp = null, status = SkillEventResultStatus.Pending)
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
                skill = net.dungeonhub.enums.SkillEventType.FarmingSkill,
                status = net.dungeonhub.enums.SkillEventStatus.Finished,
                createdAt = now,
                startAt = now,
                endAt = now,
                createdBy = 1,
                channelId = 1,
                discordEventId = null
            ),
            user = DiscordUserModel(userId, null, null),
            uuid = UUID.randomUUID(),
            selectedProfileId = null,
            joinedAt = now,
            startingXp = gainedXp?.let { 1000.0 },
            startingSnapshotAt = null,
            endingXp = gainedXp?.let { 1000.0 + it },
            endingSnapshotAt = null,
            resultStatus = status,
            resultReason = null
        )
    }
}
