package io.github.devngho.seoah.actor

import io.github.devngho.seoah.audio.TTSProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** One pacat stream per sentence. Never open a device or block on IO on JDA's audio thread. */
internal class BroadcastAudio(
    private val sink: String,
    private val start: () -> Process = {
        ProcessBuilder(
            "pacat",
            "--playback",
            "--raw",
            "--device=$sink",
            "--client-name=Seoah",
            "--property=node.dont-fallback=true",
            "--property=node.dont-reconnect=true",
            "--format=s16be",
            "--channels=2",
            "--rate=${TTSProvider.SAMPLE_RATE}",
            "--latency-msec=40",
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    },
) {
    suspend fun play(
        speech: Flow<ByteArray>,
        mirror: DiscordVoice? = null,
        observe: ((ByteArray) -> Unit)? = null,
    ): Boolean =
        withContext(Dispatchers.IO) {
            var process: Process? = null
            var next = TimeSource.Monotonic.markNow()
            try {
                // TTS may deliver a whole sentence at once. Pace the avatar and optional mirror
                // by frame deadlines, resetting after a synthesis stall instead of catching up.
                val playback =
                    DiscordVoice.speechFrames(speech).onEach { frame ->
                        val player = process ?: start().also { process = it }
                        if (next.hasPassedNow()) next = TimeSource.Monotonic.markNow()
                        delay(-next.elapsedNow())
                        next += 20.milliseconds
                        player.outputStream.write(frame)
                        player.outputStream.flush()
                        observe?.invoke(frame)
                    }
                if (mirror != null) mirror.playFrames(playback) else playback.collect()
                val player = process ?: return@withContext false
                player.outputStream.close() // EOF lets pacat drain the last frame.
                check(runInterruptible { player.waitFor(2, TimeUnit.SECONDS) } && player.exitValue() == 0) {
                    "Playback to $sink failed; check the PipeWire sink and pacat"
                }
                true
            } finally {
                process?.let { if (it.isAlive) it.toHandle().destroyForcibly() }
            }
        }
}
