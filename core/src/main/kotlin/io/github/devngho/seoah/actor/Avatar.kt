package io.github.devngho.seoah.actor

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.BindException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.math.sqrt

/** Optional loopback feed for avatar/live.py. Neither the model nor JDA waits for the receiver. */
internal class Avatar(
    private var channelId: Long? = null,
    private val port: Int = 39572,
) {
    private var sequence = 0L

    @Volatile private var resetId = 0L
    private val events = Channel<Pending>(32, BufferOverflow.DROP_OLDEST)

    @Serializable
    internal data class Event(
        val id: Long,
        val type: String,
        val text: String? = null,
        val rms: Int? = null,
    )

    private data class Pending(
        val event: Event,
        val audio: ByteArray? = null,
    )

    /** Select exactly one channel, or turn off when repeated there. */
    @Synchronized
    fun toggle(channel: Long): Boolean {
        channelId = if (channelId == channel) null else channel
        resetId = ++sequence
        events.trySend(Pending(Event(resetId, "reset")))
        return channelId != null
    }

    @Synchronized
    fun prepare(
        channel: Long,
        sentence: String,
    ): Cue? {
        if (channel != channelId) return null
        val id = ++sequence
        events.trySend(Pending(Event(id, "prepare", text = sentence.take(1000))))
        return Cue(id)
    }

    inner class Cue(
        private val id: Long,
    ) {
        private val frame = Event(id, "frame")

        fun audio(bytes: ByteArray) {
            if (id > resetId) events.trySend(Pending(frame, bytes))
        }

        fun textDelivered() {
            events.trySend(Pending(Event(id, "text")))
        }

        fun stop() {
            events.trySend(Pending(Event(id, "stop")))
        }
    }

    private suspend fun nextEvent(): Event {
        val (event, audio) = events.receive()
        if (audio == null) return event
        // The two channels are identical. Only send a scalar, never the audio itself.
        var sum = 0.0
        for (i in audio.indices step 4) {
            val sample = (audio[i].toInt() shl 8) or (audio[i + 1].toInt() and 255)
            sum += sample.toDouble() * sample
        }
        return event.copy(rms = sqrt(sum / (audio.size / 4)).toInt())
    }

    /** Keep a single bridge alongside the bot. Never stop an externally started receiver. */
    suspend fun runBridge(command: List<String>) {
        val logger = KotlinLogging.logger {}
        val runtime = Runtime.getRuntime()
        val address = InetAddress.getByName("127.0.0.1")
        while (true) {
            try {
                // Don't load another classifier while a standalone bridge owns the port.
                try {
                    DatagramSocket(port, address).close()
                } catch (_: BindException) {
                    delay(2000)
                    continue
                }
                logger.info { "Starting avatar bridge on port $port" }
                val child =
                    ProcessBuilder(command)
                        .directory(File(".."))
                        .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start()
                val shutdown = Thread { child.destroy() }
                try {
                    runtime.addShutdownHook(shutdown)
                    val exit = child.onExit().await().exitValue()
                    logger.warn { "Avatar bridge exited ($exit); retrying in 5 seconds" }
                } finally {
                    child.destroy()
                    runCatching { runtime.removeShutdownHook(shutdown) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(e) { "Cannot start avatar bridge; check discord.avatarCommand" }
                return
            }
            delay(5000)
        }
    }

    suspend fun run() {
        try {
            val address = InetAddress.getByName("127.0.0.1")
            DatagramSocket().use { socket ->
                while (true) {
                    val event = nextEvent()
                    // A previous channel may still be playing or waiting on a Discord send.
                    if (event.id < resetId) continue
                    val data = Json.encodeToString(event).encodeToByteArray()
                    socket.send(DatagramPacket(data, data.size, address, port))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            KotlinLogging.logger {}.warn(e) { "Avatar output disabled" }
        } finally {
            events.cancel()
        }
    }
}
