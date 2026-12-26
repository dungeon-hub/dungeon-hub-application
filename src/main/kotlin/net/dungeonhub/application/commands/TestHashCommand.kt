package net.dungeonhub.application.commands

import dev.kordex.core.commands.Arguments
import dev.kordex.core.commands.converters.impl.attachment
import dev.kordex.core.extensions.Extension
import dev.kordex.core.extensions.publicSlashCommand
import net.dungeonhub.application.enums.EmbedColor
import net.dungeonhub.application.listener.AttachmentListener
import net.dungeonhub.application.loader.LoadExtension
import net.dungeonhub.application.misc.DctHash
import net.dungeonhub.application.misc.DifferenceHash
import net.dungeonhub.application.misc.HashAlgorithm
import net.dungeonhub.application.misc.ImageHash
import net.dungeonhub.application.service.ApplicationService
import net.dungeonhub.i18n.Translations
import java.awt.image.BufferedImage
import kotlin.time.Duration
import kotlin.time.TimeSource

@LoadExtension
class TestHashCommand : Extension() {
    override val name = "test-hash-command"
    private val allowedUsers = listOf(
        356134481452597250,
        574048571364605992
    )

    override suspend fun setup() {
        publicSlashCommand(::TestHashArguments) {
            name = Translations.Command.TestHash.name
            description = Translations.Command.TestHash.description
            allowInDms = false
            check {
                failIfNot("You aren't allowed to use this command.") {
                    allowedUsers.contains(event.interaction.user.id.value.toLong())
                }
            }

            action {
                respond {
                    val firstImage = AttachmentListener.downloadImage(arguments.first)
                    val secondImage = AttachmentListener.downloadImage(arguments.second)

                    if (firstImage == null || secondImage == null) {
                        val embed = ApplicationService.errorEmbed
                        embed.description = "Couldn't read both attachments as images."
                        embeds = mutableListOf(embed)
                        return@respond
                    }

                    val embed = ApplicationService.embed
                    embed.title = "Hash comparison"
                    embed.color = EmbedColor.Information.color

                    embed.field("dHash", true) { describe(arguments.first.filename, arguments.second.filename, DifferenceHash, firstImage, secondImage) }
                    embed.field("pHash", true) { describe(arguments.first.filename, arguments.second.filename, DctHash, firstImage, secondImage) }

                    embeds = mutableListOf(embed)
                }
            }
        }
    }

    private fun describe(firstName: String, secondName: String, algorithm: HashAlgorithm, first: BufferedImage, second: BufferedImage): String {
        val firstResult = timed(algorithm, first)
        val secondResult = timed(algorithm, second)

        return "**Files:** $firstName / $secondName\n" +
                "**Difference:** ${firstResult.hash.hammingDistance(secondResult.hash)} / ${ImageHash.BIT_COUNT} bits\n" +
                "**Similarity:** ${"%.1f".format(firstResult.hash.similarity(secondResult.hash) * 100)}%\n" +
                "**Time:** ${firstResult.duration} / ${secondResult.duration}\n" +
                "**First:** `${firstResult.hash}`\n" +
                "**Second:** `${secondResult.hash}`"
    }

    private fun timed(algorithm: HashAlgorithm, image: BufferedImage): TimedHash {
        val mark = TimeSource.Monotonic.markNow()
        val hash = algorithm.hash(image)

        return TimedHash(hash, mark.elapsedNow())
    }

    private class TimedHash(val hash: ImageHash, val duration: Duration)

    class TestHashArguments : Arguments() {
        val first by attachment {
            name = Translations.Command.TestHash.Arguments.First.name
            description = Translations.Command.TestHash.Arguments.First.description
        }

        val second by attachment {
            name = Translations.Command.TestHash.Arguments.Second.name
            description = Translations.Command.TestHash.Arguments.Second.description
        }
    }
}
