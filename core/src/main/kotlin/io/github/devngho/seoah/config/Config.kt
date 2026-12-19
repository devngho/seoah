package io.github.devngho.seoah.config

import io.github.oshai.kotlinlogging.Level
import kotlinx.serialization.Serializable

@Serializable
data class Config(
    val logging: LoggingConfig,
    val lmConfig: LMConfig,
    val discord: DiscordConfig,
    val asr: ASRConfig = ASRConfig(),
    val tts: TTSConfig = TTSConfig(),
    val gomoku: GomokuConfig = GomokuConfig(),
    val broadcast: BroadcastConfig = BroadcastConfig(),
    val chzzk: ChzzkConfig = ChzzkConfig(),
    val director: DirectorConfig = DirectorConfig(),
)

@Serializable
data class DirectorConfig(
    val idleSeconds: Long = 20,
    val maxTurns: Int = 9,
    val topics: List<String> = listOf("게임할 때 나오는 버릇", "오목에서 한 수 무르기", "야식 취향"),
) {
    init {
        require(idleSeconds in 5L..3600L && maxTurns in 1..100) { "Invalid director timing or turn limit" }
        require(topics.isNotEmpty() && topics.none { it.isBlank() }) { "Set at least one director topic" }
    }
}

@Serializable
data class ChzzkConfig(
    val enabled: Boolean = false,
    val batchMs: Long = 3000,
    val maxMessages: Int = 20,
) {
    init {
        require(batchMs in 250L..60000L && maxMessages in 1..100) { "Invalid CHZZK batch limits" }
    }
}

@Serializable
data class BroadcastConfig(
    val enabled: Boolean = false,
    val channelId: Long = 0,
    val sink: String = "seoah_obs",
    val mirrorDiscord: Boolean = false,
) {
    init {
        require(!enabled || channelId > 0) { "Set broadcast.channelId before enabling broadcast audio" }
        require(sink.matches(Regex("[a-zA-Z0-9_.-]+"))) { "Expected a named broadcast sink" }
    }

    fun selects(channel: Long) = enabled && channelId == channel
}

@Serializable
data class LoggingConfig(
    val level: Level,
)

@Serializable
data class LMConfig(
    val provider: String,
    val apiKey: String,
    val model: String,
    val prompt: String = "You are a helpful assistant.",
    val etc: Map<String, String> = emptyMap(),
)

@Serializable
data class ASRConfig(
    /** "gemini", "whisper", or "koasr". */
    val provider: String = "gemini",
    /** Whisper/KoASR: where a server that is already running takes uploads. Unused when [server] is set. */
    val url: String = "http://127.0.0.1:8080/inference",
    /** Whisper/KoASR: optional local server launch command. */
    val server: ServerConfig? = null,
    /** Whisper only: a language code such as "ko", or "auto" to detect it. */
    val language: String = "auto",
    /** Whisper only: the model name, for servers that serve several. */
    val model: String? = null,
)

@Serializable
data class TTSConfig(
    /** "none", or "cosyvoice-cpp" for a local cosyvoice.cpp server. */
    val provider: String = "none",
    /** cosyvoice.cpp only: the address of a server that is already running. Unused when [server] is set. */
    val url: String = "http://127.0.0.1:8080",
    /** cosyvoice.cpp only: that server's `--api-key`, if it has one. */
    val apiKey: String? = null,
    /** cosyvoice.cpp only: how to start `cosyvoice-server` ourselves. */
    val server: ServerConfig? = null,
    /** cosyvoice.cpp only: the server's `--served-model-name`. */
    val model: String = "seoah-v3",
    /** cosyvoice.cpp only: a voice the server was given with `--voice-prompt`. */
    val voice: String = "seoah",
    /**
     * cosyvoice.cpp only: play audio while it is still being synthesized. Streaming costs the server several
     * times the work, so turn it off where synthesis is slower than speech: the audio then arrives whole.
     */
    val stream: Boolean = true,
)

/** A server for the bot to start itself. It adds `--host` and `--port` to [command]. */
@Serializable
data class ServerConfig(
    /** The program and its arguments, e.g. the model to load. A leading `~/` is the home directory. */
    val command: List<String>,
    val workingDir: String? = null,
    val startupTimeoutSeconds: Int = 120,
    /** The address it listens on; "0.0.0.0" lets other machines reach it. */
    val host: String = "127.0.0.1",
    /** A fixed port, for an address people open themselves. Otherwise the bot picks a free one. */
    val port: Int? = null,
)

@Serializable
data class DiscordConfig(
    val token: String,
    val debounceMs: Long = 2500,
    /** Optional startup selection; [seoah avatar] toggles the current channel at runtime. */
    val avatarChannelId: Long? = null,
    /** Optional bridge launched from the repository root, alongside the bot. */
    val avatarCommand: List<String> = emptyList(),
)

@Serializable
data class GomokuConfig(
    /** Where a gomoku-engine API server that is already running listens. Unused when [server] is set. */
    val url: String = "http://127.0.0.1:8090",
    /** How to start gomoku-engine's API server ourselves, when the bot starts. */
    val server: ServerConfig? = null,
    /** How to start the web UI's dev server (`gomoku`) ourselves, after the engine. Give it a fixed port. */
    val web: ServerConfig? = null,
    /** How many moves the engine suggests for seoah to choose from. */
    val candidates: Int = 5,
    /** seoah's games' clock: each side starts with this much time, in seconds. 0 or less plays without a clock. */
    val initialSeconds: Int = 120,
    /** Seconds added to a side's clock after each of its moves. */
    val incrementSeconds: Int = 5,
)
