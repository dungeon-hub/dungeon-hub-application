package net.dungeonhub.application.listener

import dev.kord.common.entity.Snowflake
import dev.kord.core.entity.Attachment
import dev.kord.core.entity.Message
import dev.kord.core.event.message.MessageCreateEvent
import dev.kord.gateway.Intent
import dev.kord.gateway.PrivilegedIntent
import dev.kordex.core.extensions.Extension
import dev.kordex.core.extensions.event
import dev.kordex.core.utils.dm
import dev.kordex.core.utils.scheduling.Scheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.dungeonhub.application.connection.DiscordConnection
import net.dungeonhub.application.enums.EmbedColor
import net.dungeonhub.application.loader.LoadExtension
import net.dungeonhub.application.misc.DctHash
import net.dungeonhub.application.misc.DhScheduler
import net.dungeonhub.application.misc.DifferenceHash
import net.dungeonhub.application.misc.HashAlgorithm
import net.dungeonhub.application.misc.ImageHash
import net.dungeonhub.application.service.buildEmbed
import net.dungeonhub.application.service.color
import okhttp3.OkHttpClient
import okhttp3.Request
import org.slf4j.LoggerFactory
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

@LoadExtension
class AttachmentListener : Extension() {
    private lateinit var scheduler: Scheduler

    companion object {
        private val logger = LoggerFactory.getLogger(AttachmentListener::class.java)
        private val httpClient = OkHttpClient()

        private val hashAlgorithms = listOf<HashAlgorithm>(DifferenceHash, DctHash)

        private const val SCAM_REPORTER_ID = 356134481452597250L
        private const val SCAM_SIMILARITY_THRESHOLD = 0.9

        //TODO make configurable by server owners at one point
        private val knownBadHashes = mapOf(
            DifferenceHash to setOf(
                ImageHash.fromHex("3c8028a155d90aa3371480dad18f92c5a5198c408b4e4d66410039a0c1488d98"),
                ImageHash.fromHex("eaa5d999a739c9a12e87d716a2aaaa2bd8297a23b3ba6b225b79b369f2226325"),
                ImageHash.fromHex("52e91d531cd0a6a529d8972bc2aa68c9daa111a337c0af1046e830c2e8948125"),
                ImageHash.fromHex("96acc695941a834a25ed15ece9ad558d2d2fa94fdd4e994d59453dd5a9af88f5")
            ),
            DctHash to setOf(
                ImageHash.fromHex("355ef7094ab14e3b6ae95ae40f1f91c69b66a5deb1e8c49fb290730946164a70"),
                ImageHash.fromHex("99894f6786c71bc9e97ab198c32ce4124a6db4da3858cc34d7836a2d795934db"),
                ImageHash.fromHex("c787e80cb82c03633cdecedc99f01773c2fe3dfc07e11b01e736c41ff4320702"),
                ImageHash.fromHex("673393c869b37a7fcc2ec2688aad1fd01c48acb463de8cbeb494497e625d6128")
            )
        )

        internal fun findKnownBadMatch(hash: ImageHash, algorithm: HashAlgorithm): ImageHash? {
            return knownBadHashes[algorithm]
                ?.firstOrNull { hash.similarity(it) >= SCAM_SIMILARITY_THRESHOLD }
        }

        private fun displayName(algorithm: HashAlgorithm): String {
            return when (algorithm) {
                DifferenceHash -> "dHash"
                DctHash -> "pHash"
                else -> algorithm.javaClass.simpleName
            }
        }

        private fun messageLink(message: Message): String? {
            val guildId = message.data.guildId.value ?: return null

            return "https://discord.com/channels/${guildId.value}/${message.channel.id.value}/${message.id.value}"
        }

        suspend fun downloadImage(attachment: Attachment): BufferedImage? {
            val url = attachment.proxyUrl ?: attachment.url ?: return null

            return withContext(Dispatchers.IO) {
                try {
                    val request = Request.Builder()
                        .url(url)
                        .build()

                    httpClient.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            logger.warn("Failed to download attachment {} ({}): {}", attachment.filename, response.code, response.message)
                            return@use null
                        }

                        val bytes = response.body?.bytes()

                        if (bytes == null) {
                            logger.warn("Attachment {} has no content", attachment.filename)
                            return@use null
                        }

                        ImageIO.read(ByteArrayInputStream(bytes))
                    }
                } catch (exception: Exception) {
                    logger.warn("Failed to download or decode attachment {}", attachment.filename, exception)
                    null
                }
            }
        }
    }

    override val name = "attachment-listener"

    @OptIn(PrivilegedIntent::class)
    override val intents = mutableSetOf<Intent>(Intent.MessageContent)

    override suspend fun setup() {
        scheduler = DhScheduler()

        event<MessageCreateEvent> {
            action {
                scheduler.launch {
                    hashAttachments(event)
                }
            }
        }
    }

    override suspend fun unload() {
        scheduler.cancel("Extension shutting down.")
    }

    private suspend fun hashAttachments(event: MessageCreateEvent) {
        for (attachment in event.message.attachments) {
            val contentType = attachment.contentType

            if (contentType != null && !contentType.startsWith("image/")) {
                continue
            }

            val image = downloadImage(attachment) ?: continue

            for (algorithm in hashAlgorithms) {
                checkAttachment(event.message, algorithm.hash(image), algorithm)
            }
        }
    }

    private suspend fun checkAttachment(message: Message, hash: ImageHash, algorithm: HashAlgorithm) {
        val matched = findKnownBadMatch(hash, algorithm) ?: return

        reportKnownBadAttachment(message, hash, algorithm, matched)
    }

    private suspend fun reportKnownBadAttachment(message: Message, hash: ImageHash, algorithm: HashAlgorithm, matched: ImageHash) {
        val reporter = DiscordConnection.bot.kordRef.getUser(Snowflake(SCAM_REPORTER_ID))

        if (reporter == null) {
            logger.warn("Couldn't load scam reporter {} to report a matching attachment.", SCAM_REPORTER_ID)
            return
        }

        val link = messageLink(message)

        reporter.dm {
            content = "<@$SCAM_REPORTER_ID> possible crypto-scam image detected."

            val embed = buildEmbed {
                color(EmbedColor.Negative)
                title = "Possible crypto-scam image"

                description = "An attachment similar to a known crypto-scam image was posted.\n" +
                        "**Algorithm:** ${displayName(algorithm)}\n" +
                        "**Matched hash:** `${matched}`\n" +
                        "**Similarity:** ${"%.1f".format(hash.similarity(matched) * 100)}%\n" +
                        "**Author:** ${message.author?.mention ?: "unknown"}" +
                        (link?.let { "\n**Message:** $it" } ?: "")
            }

            embeds = mutableListOf(embed)
        }

        logger.info("Reported a possible crypto-scam attachment in channel {} (similarity to {} hash: {})",
            message.channel.id.value, displayName(algorithm), hash.similarity(matched))
    }
}
