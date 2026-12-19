package io.github.devngho.seoah.gomoku

import io.github.devngho.seoah.audio.LocalServer
import io.github.devngho.seoah.config.ConfigProvider
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Stone colors as the engine numbers them. */
enum class Stone(val code: Int) {
    BLACK(1), WHITE(2);

    val opponent get() = if (this == BLACK) WHITE else BLACK

    companion object {
        fun of(code: Int): Stone? = entries.find { it.code == code }
    }
}

@Serializable
data class MoveRecord(val row: Int, val col: Int, val color: Int)

@Serializable
data class GameState(
    val gameId: String,
    /** board[row][col]: 0 empty, 1 black, 2 white. */
    val board: List<List<Int>>,
    /** The color to move. */
    val turn: Int,
    /** "playing", "win", "draw" or "timeout". */
    val status: String,
    val winner: Int = 0,
    val history: List<MoveRecord> = emptyList(),
    /** False in a game without a clock, whose times are then 0. */
    val timed: Boolean = false,
    /** Time left, as of the response. */
    val blackTimeMs: Long = 0,
    val whiteTimeMs: Long = 0,
) {
    fun timeLeftMs(stone: Stone) = if (stone == Stone.BLACK) blackTimeMs else whiteTimeMs
}

/** One of the engine's suggested moves. [score] is from the mover's side; [mate] is "win" or "loss" once decided. */
@Serializable
data class Candidate(val y: Int, val x: Int, val score: Int, val mate: String? = null)

@Serializable
data class Suggestions(
    val gameId: String,
    val board: List<List<Int>>,
    val turn: Int,
    val status: String,
    val winner: Int = 0,
    val history: List<MoveRecord> = emptyList(),
    val timed: Boolean = false,
    val blackTimeMs: Long = 0,
    val whiteTimeMs: Long = 0,
    /** Best first. Empty when the game is over. */
    val candidates: List<Candidate> = emptyList(),
    /** How deep the engine searched to score them. */
    val depth: Int = 0,
) {
    fun toState() = GameState(gameId, board, turn, status, winner, history, timed, blackTimeMs, whiteTimeMs)
}

/**
 * Client for the gomoku-engine HTTP API (`gomoku-engine/cmd/api`).
 * With `gomoku.server` set, it runs that server itself, like the TTS and ASR servers; with `gomoku.web` set,
 * it also runs the web UI (`gomoku`, a Vite dev server) and points it at the engine.
 */
class GomokuEngine(private val configProvider: ConfigProvider) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    private val json = Json { ignoreUnknownKeys = true }

    private val server by lazy { configProvider.config.gomoku.server?.let { LocalServer(it, readyPath = "/api/health") } }

    private val webLock = Mutex()
    private var web: LocalServer? = null

    private suspend fun engineUrl() = server?.url() ?: configProvider.config.gomoku.url.trimEnd('/')

    private suspend fun baseUrl() = engineUrl() + "/api/games"

    /** Starts our own servers now, rather than on the first game, if there are any to start. */
    suspend fun start() {
        engineUrl()
        webUrl()
    }

    /** The web UI's address once it is up, or null when the bot doesn't run it. */
    private suspend fun webUrl(): String? {
        val config = configProvider.config.gomoku.web ?: return null
        val web = webLock.withLock {
            // the engine's address is only known once it runs, and the web UI's proxy needs it
            web ?: LocalServer(
                config,
                readyPath = "/",
                extraArgs = listOf("--strictPort"), // the page's address is the configured one, or nothing
                environment = mapOf(ENGINE_URL_VARIABLE to engineUrl()),
            ).also { web = it }
        }
        return web.url()
    }

    /**
     * Whether there is a page (the web UI's /seoah) that shows seoah's latest game, starting it if need be.
     * Its address is never handed to seoah: her replies are read aloud, and people know where it is.
     */
    suspend fun hasPage(): Boolean = webUrl() != null

    /**
     * Starts a game on the clock set in the config (gomoku.initialSeconds and incrementSeconds): seoah's clock runs
     * while she picks a move, too. The page shows it, with its visitor playing [opponent], until a newer game starts.
     */
    suspend fun create(opponent: Stone): GameState {
        val config = configProvider.config.gomoku
        return post(baseUrl(), buildJsonObject {
            put("featuredHumanColor", opponent.code)
            put("timeControl", buildJsonObject {
                put("initialSeconds", config.initialSeconds)
                put("incrementSeconds", config.incrementSeconds)
            })
        })
    }

    suspend fun state(gameId: String): GameState = request(HttpRequest.newBuilder(URI("${baseUrl()}/$gameId")).GET())

    /** Places a stone for whoever is to move. */
    suspend fun move(gameId: String, row: Int, col: Int): GameState =
        post("${baseUrl()}/$gameId/move", buildJsonObject { put("row", row); put("col", col) })

    /** The engine's best [count] moves for whoever is to move, without placing any. */
    suspend fun suggest(gameId: String, count: Int): Suggestions =
        post("${baseUrl()}/$gameId/best-move", buildJsonObject { put("place", false); put("candidates", count) }, SEARCH_TIMEOUT)

    private suspend inline fun <reified T> post(url: String, body: JsonObject, timeout: Duration = TIMEOUT): T =
        request(
            HttpRequest.newBuilder(URI(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())),
            timeout,
        )

    private suspend inline fun <reified T> request(builder: HttpRequest.Builder, timeout: Duration = TIMEOUT): T {
        val response = http.sendAsync(builder.timeout(timeout).build(), HttpResponse.BodyHandlers.ofString()).await()
        val body = response.body()

        if (response.statusCode() !in 200..299) {
            // the engine explains refusals (occupied point, forbidden move, ...) as {"error": "..."}
            val reason = runCatching { json.parseToJsonElement(body).let { (it as JsonObject)["error"]!!.jsonPrimitive.content } }
                .getOrElse { body.take(200) }
            error(reason)
        }
        return json.decodeFromString(body)
    }

    companion object {
        /** Tells the web UI's dev server where to send its API calls (see gomoku/vite.config.ts). */
        const val ENGINE_URL_VARIABLE = "GOMOKU_ENGINE_URL"

        private val TIMEOUT = Duration.ofSeconds(10)

        /** The engine thinks up to 5 seconds in an untimed game; this leaves room for a slow machine. */
        private val SEARCH_TIMEOUT = Duration.ofSeconds(30)
    }
}
