package io.github.devngho.seoah.tool

import io.github.devngho.seoah.gomoku.GomokuGames
import io.github.devngho.seoah.gomoku.Stone
import kotlinx.coroutines.currentCoroutineContext

private val POINT_HELP = "A point is a column letter and a row number such as H8: columns A-O from the left, " +
    "rows 1-15 from the top, as the board in the results is labeled."

private fun Map<String, Any?>.string(name: String): String =
    this[name] as? String ?: error("Missing argument: $name")

class StartGomokuGame(private val games: GomokuGames) : Tool {
    override val name = GomokuGames.START_TOOL
    override val description =
        "Start a game of Gomoku (renju rules) against someone you are talking with. You must call this to play. " +
            "A game engine suggests your moves and you choose among them; black moves first. " +
            "Results show the board (X black, O white) and, on your turn, the engine's suggestions, best first: " +
            "a higher score is better for you, and an outcome means the engine sees a forced win or loss. " +
            "You may pick a weaker suggestion on purpose, e.g. to go easy on a beginner. " +
            "If the result has boardPage, your opponent can see the board on the board page and play by clicking, " +
            "and their moves there reach you as messages; they can also just tell you their moves. " +
            "Never say a web address or link for the board page: your words are read aloud. Just call it the board page. " +
            "Keep the gameId: the other gomoku tools need it."
    override val parameters = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "color" to mapOf(
                "type" to "string",
                "enum" to listOf("black", "white"),
                "description" to "Your color. Black moves first.",
            ),
        ),
        "required" to listOf("color"),
    )

    override suspend fun call(args: Map<String, Any?>): Map<String, Any?> {
        val color = Stone.entries.find { it.name.equals(args.string("color"), ignoreCase = true) }
            ?: error("color must be \"black\" or \"white\"")
        return games.start(color)
    }
}

class GomokuOpponentMove(private val games: GomokuGames) : Tool {
    override val name = GomokuGames.OPPONENT_TOOL
    override val description =
        "Play your Gomoku opponent's move, as they told you, on their turn (not for moves made on the board page: " +
            "those are already played). " +
            "Returns the board and, unless the game ended, the engine's suggestions for your reply. $POINT_HELP"
    override val parameters = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "gameId" to mapOf("type" to "string"),
            "move" to mapOf("type" to "string", "description" to "The opponent's point, e.g. H8."),
        ),
        "required" to listOf("gameId", "move"),
    )

    override suspend fun call(args: Map<String, Any?>): Map<String, Any?> =
        games.opponentMove(args.string("gameId"), args.string("move"))
}

class GomokuPlayMove(private val games: GomokuGames) : Tool {
    override val name = GomokuGames.PLAY_TOOL
    override val description =
        "Play your own Gomoku move on your turn. It must be one of the points the engine last suggested. " +
            "Your game clock runs until you call this, so call it right away and keep what you say short " +
            "(a sentence or so); you can talk while the opponent thinks. Tell your opponent where you played. $POINT_HELP"
    override val parameters = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "gameId" to mapOf("type" to "string"),
            "move" to mapOf("type" to "string", "description" to "One of the suggested points, e.g. H8."),
        ),
        "required" to listOf("gameId", "move"),
    )

    override suspend fun call(args: Map<String, Any?>): Map<String, Any?> =
        games.play(args.string("gameId"), args.string("move"))
}
