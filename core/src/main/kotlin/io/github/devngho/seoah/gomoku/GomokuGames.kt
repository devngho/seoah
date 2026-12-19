package io.github.devngho.seoah.gomoku

import io.github.devngho.seoah.config.ConfigProvider
import io.github.devngho.seoah.tool.Conversation
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * seoah's games, played through the engine: it suggests moves and seoah picks one of them.
 * Shared by every conversation, so a game is always named by its id. Games live only in memory, like the engine's.
 *
 * The opponent moves either through seoah (she passes on what they say) or on the web UI's page, which shows the
 * latest game. A move made on the page is posted to the conversation that started the game.
 */
class GomokuGames(
    private val engine: GomokuEngine,
    private val configProvider: ConfigProvider,
    private val pollInterval: Duration = 500.milliseconds,
) {
    private class Game(val seoah: Stone, val post: (suspend (String) -> Unit)?) {
        /** What the engine suggested for seoah's current turn; empty when it is not her turn. */
        var suggestions: List<Candidate> = emptyList()

        /** Held while a move is checked and made, so seoah, the chat and the page take turns. */
        val lock = Mutex()

        /** Waits for the opponent to move on the page. */
        var watcher: Job? = null
    }

    private val logger = KotlinLogging.logger {}
    private val games = ConcurrentHashMap<String, Game>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun start(seoah: Stone): Map<String, Any?> {
        val state = engine.create(opponent = seoah.opponent)
        val game = Game(seoah, currentCoroutineContext()[Conversation]?.post)
        games[state.gameId] = game

        val result = game.lock.withLock {
            if (state.turn == seoah.code) suggestFor(game, state.gameId)
            else report(game, state).also { watch(state.gameId, game, state.history.size) }
        }
        // a page that fails to start must not stop the game: it can still be played through chat
        val page = try {
            engine.hasPage()
        } catch (e: Exception) {
            if (e is CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            logger.warn(e) { "The gomoku page is not available" }
            false
        }
        return if (page) result + ("boardPage" to true) else result
    }

    /** Places the opponent's [move] and, unless that ended the game, asks the engine for seoah's options. */
    suspend fun opponentMove(gameId: String, move: String): Map<String, Any?> {
        val game = find(gameId)
        val (row, col) = Notation.parse(move)

        return game.lock.withLock {
            val before = engine.state(gameId)
            if (before.status != PLAYING) return@withLock over(game, before)
            check(before.turn != game.seoah.code) {
                "It is your (seoah's) turn, not the opponent's (they may have played on the board page): " +
                    "pick one of the suggestions with $PLAY_TOOL."
            }

            val after = engine.move(gameId, row, col)
            if (after.status == PLAYING) suggestFor(game, gameId) else report(game, after)
        }
    }

    /**
     * Places seoah's [move], which must be one the engine suggested.
     * If it is her turn but there are no suggestions (asking for them failed earlier), it returns fresh ones instead.
     */
    suspend fun play(gameId: String, move: String): Map<String, Any?> {
        val game = find(gameId)
        val (row, col) = Notation.parse(move)

        return game.lock.withLock {
            // the engine places a stone for whoever is to move, so make sure that is seoah
            val before = engine.state(gameId)
            if (before.status != PLAYING) return@withLock over(game, before)
            check(before.turn == game.seoah.code) {
                game.suggestions = emptyList()
                "It is not your turn: wait for the opponent's move."
            }

            val suggestions = game.suggestions
            if (suggestions.isEmpty()) {
                return@withLock suggestFor(game, gameId) +
                    ("next" to "Nothing was played: pick one of these suggestions with $PLAY_TOOL.")
            }
            check(suggestions.any { it.y == row && it.x == col }) {
                "${Notation.format(row, col)} is not one of the suggestions: choose from " +
                    suggestions.joinToString { Notation.format(it.y, it.x) } + "."
            }

            val state = engine.move(gameId, row, col)
            game.suggestions = emptyList()
            if (state.status == PLAYING) watch(gameId, game, state.history.size)
            report(game, state)
        }
    }

    /** The game ended before the move, e.g. on time: nothing was played. */
    private fun over(game: Game, state: GameState): Map<String, Any?> =
        report(game, state) + ("next" to "The game was already over, so nothing was played.")

    private fun find(gameId: String): Game =
        games[gameId] ?: error("No game $gameId: it is over or was lost on a restart. Start a new one.")

    private suspend fun suggestFor(game: Game, gameId: String): Map<String, Any?> {
        val result = engine.suggest(gameId, configProvider.config.gomoku.candidates)
        game.suggestions = result.candidates
        return report(game, result.toState(), result)
    }

    /**
     * Waits for the opponent's move after the [seen] moves so far. One made on the page is posted to the
     * conversation, with seoah's suggestions; one passed on through chat already reached her, so nothing is.
     */
    private fun watch(gameId: String, game: Game, seen: Int) {
        val post = game.post ?: return
        game.watcher?.cancel()
        game.watcher = scope.launch {
            val deadline = TimeSource.Monotonic.markNow() + WATCH_LIMIT
            var failures = 0

            while (deadline.hasNotPassedNow()) {
                delay(pollInterval)
                val note = try {
                    game.lock.withLock { pageMove(gameId, game, seen) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // e.g. the engine restarted and lost the game
                    if (++failures < MAX_FAILURES) continue
                    logger.warn(e) { "Stopped watching gomoku game $gameId" }
                    games.remove(gameId, game)
                    return@launch
                }
                failures = 0
                if (note == null) continue
                if (note.isNotEmpty()) post(note)
                return@launch
            }
            logger.info { "Gave up on gomoku game $gameId: nobody moved for $WATCH_LIMIT" }
            games.remove(gameId, game)
        }
    }

    /** Null while the opponent has yet to move; else what to tell seoah, empty if she already knows. */
    private suspend fun pageMove(gameId: String, game: Game, seen: Int): String? {
        if (games[gameId] !== game) return "" // ended in chat
        val state = engine.state(gameId)

        return when {
            state.status != PLAYING -> describe(report(game, state), moved = state.history.size > seen)
            state.history.size <= seen -> null
            state.turn != game.seoah.code -> null
            game.suggestions.isNotEmpty() -> "" // passed on through chat
            else -> describe(suggestFor(game, gameId))
        }
    }

    /** A move made on the page, or the end of the game while seoah waited for one, written for seoah. */
    private fun describe(result: Map<String, Any?>, moved: Boolean = true): String = buildString {
        append("[gomoku game ${result["gameId"]}] ")
        if (moved) append("Your opponent played ${(result["lastMove"] as String).substringBefore(' ')} on the board page. ")
        else append("The game ended on the board page. ")
        append("Status: ${result["status"]}.")
        result["yourTimeLeft"]?.let { append(" Your clock: $it left, running now.") }
        append("\n")
        append(result["board"])
        @Suppress("UNCHECKED_CAST")
        (result["suggestions"] as List<Map<String, Any?>>?)?.let { suggestions ->
            append("\nSuggestions, best first: ")
            append(suggestions.joinToString { "${it["move"]} (${it["outcome"] ?: "score ${it["score"]}"})" })
        }
        result["next"]?.let { append("\n").append(it) }
    }

    private fun report(game: Game, state: GameState, suggestions: Suggestions? = null): Map<String, Any?> {
        val seoahToMove = state.status == PLAYING && state.turn == game.seoah.code
        if (state.status != PLAYING) games.remove(state.gameId)

        return buildMap {
            put("gameId", state.gameId)
            put("yourColor", game.seoah.name.lowercase())
            put("status", when (state.status) {
                PLAYING -> if (seoahToMove) "your turn" else "opponent's turn"
                "draw" -> "draw"
                TIMEOUT -> if (state.winner == game.seoah.code) "you won: your opponent ran out of time"
                    else "you lost: you ran out of time"
                else -> if (state.winner == game.seoah.code) "you won" else "you lost"
            })
            if (state.timed && state.status == PLAYING) {
                put("yourTimeLeft", String.format(Locale.ROOT, "%.1f seconds", state.timeLeftMs(game.seoah) / 1000.0))
            }
            state.history.lastOrNull()?.let { last ->
                put("lastMove", Notation.format(last.row, last.col) + if (last.color == game.seoah.code) " (you)" else " (opponent)")
            }
            put("board", Notation.board(state.board))
            if (suggestions != null && seoahToMove) {
                put("suggestions", suggestions.candidates.map { c ->
                    buildMap {
                        put("move", Notation.format(c.y, c.x))
                        put("score", c.score)
                        c.mate?.let { put("outcome", if (it == "win") "forced win" else "forced loss") }
                    }
                })
                put("next", "Pick one of the suggestions and play it with $PLAY_TOOL.")
            } else if (state.status == PLAYING) {
                put("next", "Wait for the opponent's move, then pass it to $OPPONENT_TOOL.")
            }
        }
    }

    companion object {
        private const val PLAYING = "playing"
        private const val TIMEOUT = "timeout"
        private const val MAX_FAILURES = 20
        private val WATCH_LIMIT = 3.hours
        const val START_TOOL = "start_gomoku_game"
        const val OPPONENT_TOOL = "gomoku_opponent_move"
        const val PLAY_TOOL = "gomoku_play_move"
    }
}

/**
 * Points are written as a column letter and a row number, e.g. "H8": columns A to O from the left,
 * rows 1 to 15 from the top, as [board] labels them. The engine counts both from 0.
 */
object Notation {
    private const val SIZE = 15
    private val POINT = Regex("""([A-Oa-o])\s*(\d{1,2})""")

    fun format(row: Int, col: Int): String = "${'A' + col}${row + 1}"

    /** (row, col) for a point such as "H8". */
    fun parse(point: String): Pair<Int, Int> {
        val match = POINT.matchEntire(point.trim()) ?: error("\"$point\" is not a point: write it like H8 (column A-O, row 1-15).")
        val col = match.groupValues[1].uppercase()[0] - 'A'
        val row = match.groupValues[2].toInt() - 1
        require(row in 0 until SIZE) { "Row ${row + 1} is off the board: rows go from 1 to 15." }
        return row to col
    }

    /** The board as text: X black, O white, . empty. */
    fun board(cells: List<List<Int>>): String = buildString {
        append("   ")
        append((0 until SIZE).joinToString(" ") { "${'A' + it}" })
        cells.forEachIndexed { row, line ->
            append('\n')
            append((row + 1).toString().padStart(2))
            line.forEach { append(' ').append(when (it) { 1 -> 'X'; 2 -> 'O'; else -> '.' }) }
        }
    }
}
