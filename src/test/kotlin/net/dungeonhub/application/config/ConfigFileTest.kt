package net.dungeonhub.application.config

import dev.kordex.core.commands.application.slash.converters.ChoiceEnum
import dev.kordex.core.i18n.toKey
import dev.kordex.core.utils.scheduling.Scheduler
import dev.kordex.i18n.Key
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.*
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.TestMethodOrder

/**
 * The scheduler-cancel test mutates the state of the scheduler shared by all [ConfigFile]s,
 * so it must run last and not influence the other tests.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class ConfigFileTest {
    private enum class TestProperty(override val readableName: Key) : ChoiceEnum {
        TOKEN("test.token".toKey()),
        URL("test.url".toKey()),
        NEW_PROPERTY("test.new-property".toKey())
    }

    /**
     * Simulates a full disk: once [diskFull] is set, every write puts only a part of the content on the disk
     * and then fails, just like a real write would when running out of space.
     */
    private class TestConfigFile(
        override val configFile: File,
        override val possibleProperties: Set<TestProperty> = TestProperty.entries.toSet()
    ) : ConfigFile<TestProperty>() {
        var diskFull = false
        var writes = 0

        override fun writeFully(path: Path, content: ByteArray) {
            writes++

            if (diskFull) {
                Files.write(path, content.copyOf(content.size / 3))
                throw IOException("No space left on device")
            }

            super.writeFully(path, content)
        }

        suspend fun reload() = reloadConfig()
    }

    /**
     * Simulates a slow write: the write blocks until [releaseWrite] completes, so the test can
     * cancel the caller while the write is still running.
     */
    private class CancellableTestConfigFile(
        override val configFile: File,
        override val possibleProperties: Set<TestProperty> = TestProperty.entries.toSet()
    ) : ConfigFile<TestProperty>() {
        val writeStarted = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()

        override fun writeFully(path: Path, content: ByteArray) {
            super.writeFully(path, content)
            writeStarted.complete(Unit)
            runBlocking { releaseWrite.await() }
        }
    }

    /**
     * Queues dispatched blocks without running them, so the test can cancel the caller after the
     * write was dispatched to the scheduler but before it was executed, and then run the queued
     * block itself.
     */
    private class QueuingDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        val dispatched = CompletableDeferred<Unit>()

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = true

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
            dispatched.complete(Unit)
        }

        fun runQueued() {
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
            }
        }
    }

    private class ControlledScheduler(private val dispatcher: CoroutineDispatcher) : Scheduler() {
        override val coroutineContext = dispatcher + SupervisorJob()
    }

    private lateinit var directory: Path
    private lateinit var file: File

    @BeforeTest
    fun setUp() {
        directory = createTempDirectory("config-file-test")
        file = directory.resolve("config.properties").toFile()
    }

    @AfterTest
    fun tearDown() {
        directory.toFile().deleteRecursively()
    }

    private fun writeConfig(vararg values: Pair<TestProperty, String>) {
        val properties = Properties()
        values.forEach { (property, value) -> properties.setProperty(property.readableName.key, value) }
        file.bufferedWriter().use { properties.store(it, null) }
    }

    private fun readConfig(): Properties {
        return Properties().also { properties -> file.bufferedReader().use { properties.load(it) } }
    }

    private fun assertNoTemporaryFilesLeft() {
        assertEquals(listOf(file.name), directory.toFile().list()!!.toList())
    }

    @Test
    fun `config file survives a full disk while saving`() = runBlocking {
        writeConfig(TestProperty.TOKEN to "secret-token", TestProperty.URL to "https://dungeon-hub.net")

        val config = TestConfigFile(file)
        config.reload()
        val originalContent = file.readBytes()

        config.diskFull = true
        config.setConfig(TestProperty.URL, "https://example.com")

        assertTrue(originalContent.contentEquals(file.readBytes()), "The config file must not be modified")
        assertNoTemporaryFilesLeft()

        // The bot keeps working with the new value in memory.
        assertEquals("https://example.com", config.getConfig(TestProperty.URL))
        assertEquals("secret-token", config.getConfig(TestProperty.TOKEN))
    }

    @Test
    fun `config file survives a full disk while reloading`() = runBlocking {
        // A missing property forces the reload to write the file.
        writeConfig(TestProperty.TOKEN to "secret-token", TestProperty.URL to "https://dungeon-hub.net")
        val originalContent = file.readBytes()

        val config = TestConfigFile(file)
        config.diskFull = true
        config.reload()

        assertTrue(originalContent.contentEquals(file.readBytes()), "The config file must not be modified")
        assertNoTemporaryFilesLeft()
        assertEquals("secret-token", config.getConfig(TestProperty.TOKEN))
    }

    @Test
    fun `config survives a restart after the disk was full`() = runBlocking {
        writeConfig(TestProperty.TOKEN to "secret-token", TestProperty.URL to "https://dungeon-hub.net")

        val config = TestConfigFile(file)
        config.reload()
        config.diskFull = true
        config.setConfig(TestProperty.URL, "https://example.com")
        config.reload()

        val restartedConfig = TestConfigFile(file)
        restartedConfig.reload()

        assertEquals("secret-token", restartedConfig.getConfig(TestProperty.TOKEN))
        assertEquals("https://dungeon-hub.net", restartedConfig.getConfig(TestProperty.URL))
    }

    @Test
    fun `changes that failed to save are written once space is available again`() = runBlocking {
        writeConfig(
            TestProperty.TOKEN to "secret-token",
            TestProperty.URL to "https://dungeon-hub.net",
            TestProperty.NEW_PROPERTY to ""
        )

        val config = TestConfigFile(file)
        config.reload()
        config.diskFull = true
        config.setConfig(TestProperty.URL, "https://example.com")

        config.diskFull = false
        config.reload()

        assertEquals("https://example.com", readConfig().getProperty(TestProperty.URL.readableName.key))
        assertEquals("secret-token", readConfig().getProperty(TestProperty.TOKEN.readableName.key))
        assertNoTemporaryFilesLeft()
    }

    @Test
    fun `reload does not write the file if nothing changed`() = runBlocking {
        writeConfig(
            TestProperty.TOKEN to "secret-token",
            TestProperty.URL to "https://dungeon-hub.net",
            TestProperty.NEW_PROPERTY to ""
        )

        val config = TestConfigFile(file)
        config.reload()
        config.reload()

        assertEquals(0, config.writes)
    }

    @Test
    fun `reload adds missing properties without losing existing values`() = runBlocking {
        writeConfig(TestProperty.TOKEN to "secret-token")

        TestConfigFile(file).reload()

        val properties = readConfig()
        assertEquals("secret-token", properties.getProperty(TestProperty.TOKEN.readableName.key))
        assertEquals("", properties.getProperty(TestProperty.URL.readableName.key))
        assertEquals("", properties.getProperty(TestProperty.NEW_PROPERTY.readableName.key))
    }

    @Test
    fun `missing config file is created`() = runBlocking {
        val nestedFile = directory.resolve("nested").resolve("config.properties").toFile()

        TestConfigFile(nestedFile).reload()

        assertTrue(nestedFile.exists())
        val properties = Properties().also { properties -> nestedFile.bufferedReader().use { properties.load(it) } }
        assertEquals(TestProperty.entries.map { it.readableName.key }.toSet(), properties.stringPropertyNames())
    }

    @Test
    fun `values in memory are restored if the file got lost`() = runBlocking {
        writeConfig(TestProperty.TOKEN to "secret-token")

        val config = TestConfigFile(file)
        config.reload()

        file.writeText("")
        config.reload()

        assertEquals("secret-token", config.getConfig(TestProperty.TOKEN))
        assertEquals("secret-token", readConfig().getProperty(TestProperty.TOKEN.readableName.key))

        assertTrue(file.delete())
        config.reload()

        assertEquals("secret-token", readConfig().getProperty(TestProperty.TOKEN.readableName.key))
    }

    @Test
    fun `concurrent saves do not corrupt the config file`() = runBlocking {
        val config = TestConfigFile(file)
        config.reload()

        val jobs = (1..50).map { index ->
            launch(Dispatchers.Default) {
                config.setConfig(TestProperty.URL, "https://example.com/$index")
            }
        }
        jobs.forEach { it.join() }
        config.setConfig(TestProperty.TOKEN, "secret-token")

        val properties = readConfig()
        assertEquals("secret-token", properties.getProperty(TestProperty.TOKEN.readableName.key))
        assertEquals(config.getConfig(TestProperty.URL), properties.getProperty(TestProperty.URL.readableName.key))
        assertNoTemporaryFilesLeft()
    }

    @Test
    fun `saving does not leave a temporary file behind`() = runBlocking {
        val config = TestConfigFile(file)
        config.reload()
        config.setConfig(TestProperty.TOKEN, "secret-token")

        assertEquals("secret-token", readConfig().getProperty(TestProperty.TOKEN.readableName.key))
        assertNoTemporaryFilesLeft()
        assertFalse(File(file.path + ".tmp").exists())
    }

    @Test
    fun `saving is cancelled when the caller is cancelled`() = runBlocking {
        val config = CancellableTestConfigFile(file)

        val callerJob = Job()
        val outcome = CompletableDeferred<Throwable?>()

        launch(callerJob) {
            try {
                config.saveProperties()
                outcome.complete(null)
            } catch (e: CancellationException) {
                outcome.complete(e)
            }
        }

        config.writeStarted.await()
        callerJob.cancel()
        config.releaseWrite.complete(Unit)

        // The blocking write itself cannot be interrupted, but the cancellation must still
        // surface to the caller instead of the save completing normally.
        val thrown = outcome.await()
        assertTrue(
            thrown is CancellationException,
            "Saving must be cancelled with the caller, but it completed normally: $thrown"
        )
    }

    @Test
    fun `saving is skipped when the caller is cancelled before the write starts`() = runBlocking {
        val config = TestConfigFile(file)

        val callerJob = Job()
        val outcome = CompletableDeferred<Throwable?>()

        launch(callerJob) {
            // Cancel while the save is still queued: the write must never be started at all.
            callerJob.cancel()
            try {
                config.saveProperties()
                outcome.complete(null)
            } catch (e: CancellationException) {
                outcome.complete(e)
            }
        }

        val thrown = outcome.await()
        assertTrue(
            thrown is CancellationException,
            "Saving must be cancelled with the caller, but it completed normally: $thrown"
        )
        assertEquals(0, config.writes, "A cancelled caller must not cause a write")
        assertFalse(file.exists(), "A cancelled caller must not write the config file")
    }

    @Test
    fun `saving is skipped when the caller is cancelled while the write is queued`() = runBlocking {
        val dispatcher = QueuingDispatcher()
        val originalScheduler = ConfigFile.scheduler
        ConfigFile.scheduler = ControlledScheduler(dispatcher)

        try {
            val config = TestConfigFile(file)

            val callerJob = Job()
            val outcome = CompletableDeferred<Throwable?>()

            launch(callerJob) {
                try {
                    config.saveProperties()
                    outcome.complete(null)
                } catch (e: CancellationException) {
                    outcome.complete(e)
                }
            }

            // Wait until the write was dispatched to the scheduler, then cancel the caller while
            // the write is still queued, and only afterwards let the queued write run.
            dispatcher.dispatched.await()
            callerJob.cancel()
            dispatcher.runQueued()

            val thrown = outcome.await()
            assertTrue(
                thrown is CancellationException,
                "Saving must be cancelled with the caller, but it completed normally: $thrown"
            )
            assertEquals(0, config.writes, "A queued write must not run when the caller is cancelled")
            assertFalse(file.exists(), "A queued write must not create the config file")
        } finally {
            ConfigFile.scheduler = originalScheduler
        }
    }

    @Test
    @Order(Int.MAX_VALUE)
    fun `saving still works after the scheduler was cancelled`() = runBlocking {
        val config = TestConfigFile(file)

        // Simulates a shutdown/restart that cancels the scheduler's job. The config I/O must not be
        // attached to the scheduler's SupervisorJob, otherwise every save and reload from now on
        // would throw a CancellationException.
        (ConfigFile.scheduler.coroutineContext[Job] as CompletableJob).cancel()

        config.setConfig(TestProperty.TOKEN, "secret-token")

        assertEquals("secret-token", readConfig().getProperty(TestProperty.TOKEN.readableName.key))
        assertNoTemporaryFilesLeft()
    }
}
