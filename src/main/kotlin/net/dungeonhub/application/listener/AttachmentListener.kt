package net.dungeonhub.application.listener

import dev.kord.core.entity.Attachment
import dev.kord.core.event.message.MessageCreateEvent
import dev.kord.gateway.Intent
import dev.kord.gateway.PrivilegedIntent
import dev.kordex.core.extensions.Extension
import dev.kordex.core.extensions.event
import dev.kordex.core.utils.scheduling.Scheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.dungeonhub.application.loader.LoadExtension
import net.dungeonhub.application.misc.DhScheduler
import net.dungeonhub.application.misc.DifferenceHash
import net.dungeonhub.application.misc.HashAlgorithm
import net.dungeonhub.application.misc.ImageHash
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

        private val hashAlgorithm: HashAlgorithm = DifferenceHash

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

            checkAttachment(hashAlgorithm.hash(image))
        }
    }

    private suspend fun checkAttachment(hash: ImageHash) {
    }
}
