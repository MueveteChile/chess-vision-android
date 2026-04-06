package com.muevetechilete.chessvision.lichess

/**
 * Lichess API data models.
 * These correspond to the NDJSON stream events for /api/board/game/stream/{gameId}
 * and related endpoints.
 */

/** Wrapper returned by GET /api/account/playing */
data class AccountPlayingResponse(
    val nowPlaying: List<PlayingGame>
)

/** One entry in the nowPlaying list */
data class PlayingGame(
    val gameId: String,
    val fullId: String,
    val color: String,           // "white" | "black"
    val fen: String,
    val lastMove: String?,
    val variant: Variant,
    val speed: String,
    val perf: String,
    val rated: Boolean,
    val hasMoved: Boolean,
    val opponent: Player,
    val isMyTurn: Boolean,
    val secondsLeft: Int?
)

data class Variant(
    val key: String,
    val name: String
)

data class Player(
    val id: String?,
    val username: String,
    val rating: Int?,
    val ai: Int?          // non-null if computer opponent
)

/** First event in the game stream: "gameFull" type */
data class GameFull(
    val type: String,                // "gameFull"
    val id: String,
    val variant: Variant,
    val clock: Clock?,
    val speed: String,
    val perf: GamePerf,
    val rated: Boolean,
    val createdAt: Long,
    val white: GamePlayer,
    val black: GamePlayer,
    val initialFen: String,          // "startpos" or a FEN string
    val state: GameState
)

data class Clock(
    val initial: Int,
    val increment: Int
)

data class GamePerf(
    val name: String
)

data class GamePlayer(
    val aiLevel: Int?,
    val id: String?,
    val name: String?,
    val title: String?,
    val rating: Int?,
    val provisional: Boolean?
)

/** Emitted as the second event and on every move: "gameState" type */
data class GameState(
    val type: String,                // "gameState"
    val moves: String,               // space-separated UCI moves, e.g. "e2e4 e7e5 g1f3"
    val wtime: Long,
    val btime: Long,
    val winc: Long,
    val binc: Long,
    val status: String,              // "started" | "mate" | "resign" | "draw" | …
    val winner: String?              // "white" | "black" | null
)

/** Chat line event (we ignore these but must parse the discriminator) */
data class ChatLine(
    val type: String,                // "chatLine"
    val room: String,
    val username: String,
    val text: String
)

/**
 * Discriminator wrapper used to detect the "type" field before full parsing.
 */
data class StreamEvent(val type: String)
