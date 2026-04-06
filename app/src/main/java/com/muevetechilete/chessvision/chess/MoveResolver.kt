package com.muevetechilete.chessvision.chess

import android.util.Log

/**
 * Self-contained chess logic module.
 *
 * Responsibilities:
 * - Parse FEN strings into board state
 * - Generate ALL legal moves (with proper check/pin detection)
 * - Apply moves and produce new FEN
 * - Convert FEN → expected occupancy grid (8×8 Boolean)
 * - Match a visual occupancy diff to a legal move (UCI)
 *
 * Special cases handled: castling, en passant, promotion (always queen).
 * Works with any starting position (not just startpos).
 */
class MoveResolver {

    companion object {
        private const val TAG = "MoveResolver"

        // Debounce: require this many consecutive identical detections before sending
        const val DEBOUNCE_REQUIRED = 2

        // Piece constants (uppercase = White, lowercase = Black)
        const val EMPTY = '.'
        const val W_PAWN = 'P'; const val B_PAWN = 'p'
        const val W_KNIGHT = 'N'; const val B_KNIGHT = 'n'
        const val W_BISHOP = 'B'; const val B_BISHOP = 'b'
        const val W_ROOK = 'R'; const val B_ROOK = 'r'
        const val W_QUEEN = 'Q'; const val B_QUEEN = 'q'
        const val W_KING = 'K'; const val B_KING = 'k'
    }

    // ---------------------------------------------------------------------------
    // Data structures
    // ---------------------------------------------------------------------------

    data class BoardState(
        /** 64-element array, index = rank*8 + file (rank 0 = rank 1, file 0 = a) */
        val board: CharArray = CharArray(64) { EMPTY },
        val whiteToMove: Boolean = true,
        /** Castling rights: KQkq flags */
        val castleWK: Boolean = true,
        val castleWQ: Boolean = true,
        val castleBK: Boolean = true,
        val castleBQ: Boolean = true,
        /** En passant target square index, or -1 */
        val enPassantSq: Int = -1,
        val halfMoveClock: Int = 0,
        val fullMoveNumber: Int = 1
    ) {
        fun copy(
            board: CharArray = this.board.copyOf(),
            whiteToMove: Boolean = this.whiteToMove,
            castleWK: Boolean = this.castleWK,
            castleWQ: Boolean = this.castleWQ,
            castleBK: Boolean = this.castleBK,
            castleBQ: Boolean = this.castleBQ,
            enPassantSq: Int = this.enPassantSq,
            halfMoveClock: Int = this.halfMoveClock,
            fullMoveNumber: Int = this.fullMoveNumber
        ) = BoardState(board, whiteToMove, castleWK, castleWQ, castleBK, castleBQ,
            enPassantSq, halfMoveClock, fullMoveNumber)
    }

    data class Move(
        val from: Int,
        val to: Int,
        val promotion: Char = EMPTY   // 'q', 'r', 'b', 'n' or EMPTY
    ) {
        fun toUci(): String {
            val fromAlg = squareToAlg(from)
            val toAlg = squareToAlg(to)
            return if (promotion != EMPTY) "$fromAlg$toAlg$promotion" else "$fromAlg$toAlg"
        }
    }

    // ---------------------------------------------------------------------------
    // Debounce state
    // ---------------------------------------------------------------------------

    private var lastDetectedMove: String? = null
    private var debounceCount: Int = 0

    /**
     * Process a newly detected move candidate.
     * Returns the move only after [DEBOUNCE_REQUIRED] consecutive identical detections.
     */
    fun debounce(move: String?): String? {
        if (move == null) {
            lastDetectedMove = null
            debounceCount = 0
            return null
        }
        if (move == lastDetectedMove) {
            debounceCount++
        } else {
            lastDetectedMove = move
            debounceCount = 1
        }
        return if (debounceCount >= DEBOUNCE_REQUIRED) {
            debounceCount = 0
            move
        } else {
            null
        }
    }

    // ---------------------------------------------------------------------------
    // FEN utilities
    // ---------------------------------------------------------------------------

    /**
     * Parse a FEN string into a [BoardState].
     * Accepts "startpos" as a shorthand for the standard opening position.
     */
    fun parseFen(fen: String): BoardState {
        val actualFen = if (fen == "startpos") {
            "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
        } else fen

        val parts = actualFen.trim().split(" ")
        if (parts.size < 4) {
            Log.w(TAG, "Short FEN string: $actualFen")
        }

        val board = CharArray(64) { EMPTY }
        val ranks = parts[0].split("/")
        for (rankIdx in 0 until 8) {
            val rankStr = ranks[rankIdx]
            var file = 0
            for (ch in rankStr) {
                if (ch.isDigit()) {
                    file += ch.digitToInt()
                } else {
                    // ranks[0] = rank 8, ranks[7] = rank 1
                    val rank = 7 - rankIdx
                    board[rank * 8 + file] = ch
                    file++
                }
            }
        }

        val activeColor = if (parts.size > 1) parts[1] else "w"
        val castling = if (parts.size > 2) parts[2] else "-"
        val enPassant = if (parts.size > 3) parts[3] else "-"
        val halfMove = if (parts.size > 4) parts[4].toIntOrNull() ?: 0 else 0
        val fullMove = if (parts.size > 5) parts[5].toIntOrNull() ?: 1 else 1

        val epSq = if (enPassant != "-") algToSquare(enPassant) else -1

        return BoardState(
            board = board,
            whiteToMove = activeColor == "w",
            castleWK = 'K' in castling,
            castleWQ = 'Q' in castling,
            castleBK = 'k' in castling,
            castleBQ = 'q' in castling,
            enPassantSq = epSq,
            halfMoveClock = halfMove,
            fullMoveNumber = fullMove
        )
    }

    /**
     * Convert [BoardState] back to a FEN string.
     */
    fun toFen(state: BoardState): String {
        val sb = StringBuilder()

        // Piece placement
        for (rankIdx in 7 downTo 0) {
            var empty = 0
            for (file in 0 until 8) {
                val piece = state.board[rankIdx * 8 + file]
                if (piece == EMPTY) {
                    empty++
                } else {
                    if (empty > 0) { sb.append(empty); empty = 0 }
                    sb.append(piece)
                }
            }
            if (empty > 0) sb.append(empty)
            if (rankIdx > 0) sb.append('/')
        }

        sb.append(' ')
        sb.append(if (state.whiteToMove) 'w' else 'b')
        sb.append(' ')

        val castle = buildString {
            if (state.castleWK) append('K')
            if (state.castleWQ) append('Q')
            if (state.castleBK) append('k')
            if (state.castleBQ) append('q')
            if (isEmpty()) append('-')
        }
        sb.append(castle)
        sb.append(' ')
        sb.append(if (state.enPassantSq < 0) "-" else squareToAlg(state.enPassantSq))
        sb.append(' ')
        sb.append(state.halfMoveClock)
        sb.append(' ')
        sb.append(state.fullMoveNumber)

        return sb.toString()
    }

    /**
     * Build a FEN string by replaying [uciMoves] (space-separated) from [startFen].
     */
    fun fenAfterMoves(startFen: String, uciMoves: String): String {
        var state = parseFen(startFen)
        if (uciMoves.isBlank()) return toFen(state)
        for (uci in uciMoves.trim().split(" ")) {
            val move = parseUci(uci) ?: continue
            state = applyMove(state, move)
        }
        return toFen(state)
    }

    // ---------------------------------------------------------------------------
    // Occupancy helpers
    // ---------------------------------------------------------------------------

    /**
     * Return an 8×8 Boolean grid where `true` means occupied.
     * [row][col] where row=0 is rank 1 (White's back rank), col=0 is the a-file.
     */
    fun fenToOccupancy(fen: String): Array<BooleanArray> {
        val state = parseFen(fen)
        return boardToOccupancy(state.board)
    }

    private fun boardToOccupancy(board: CharArray): Array<BooleanArray> {
        return Array(8) { rank ->
            BooleanArray(8) { file ->
                board[rank * 8 + file] != EMPTY
            }
        }
    }

    // ---------------------------------------------------------------------------
    // Move finding (core)
    // ---------------------------------------------------------------------------

    /**
     * Given:
     * - [expectedOccupancy]: what Lichess says the board looks like (from FEN before the move)
     * - [visualOccupancy]: what the camera detected
     * - [fen]: the FEN corresponding to [expectedOccupancy]
     *
     * Returns the matching legal move in UCI notation, or null if no unique match.
     */
    fun findMove(
        expectedOccupancy: Array<BooleanArray>,
        visualOccupancy: Array<BooleanArray>,
        fen: String
    ): String? {
        val state = parseFen(fen)
        val legal = generateLegalMoves(state)

        // Squares that CHANGED between expected and visual
        val becameEmpty = mutableListOf<Int>()
        val becameOccupied = mutableListOf<Int>()

        for (rank in 0 until 8) {
            for (file in 0 until 8) {
                val sq = rank * 8 + file
                val wasOccupied = expectedOccupancy[rank][file]
                val isOccupied = visualOccupancy[rank][file]
                when {
                    wasOccupied && !isOccupied -> becameEmpty.add(sq)
                    !wasOccupied && isOccupied -> becameOccupied.add(sq)
                }
            }
        }

        Log.d(TAG, "Visual diff – empty: ${becameEmpty.map(::squareToAlg)}, occupied: ${becameOccupied.map(::squareToAlg)}")

        if (becameEmpty.isEmpty() && becameOccupied.isEmpty()) return null

        val candidates = mutableListOf<Move>()
        for (move in legal) {
            if (moveMatchesDiff(state, move, becameEmpty, becameOccupied)) {
                candidates.add(move)
            }
        }

        return when (candidates.size) {
            1 -> {
                Log.i(TAG, "Unique move matched: ${candidates[0].toUci()}")
                candidates[0].toUci()
            }
            0 -> {
                Log.d(TAG, "No legal move matches the visual diff")
                null
            }
            else -> {
                Log.d(TAG, "Ambiguous match: ${candidates.map { it.toUci() }}")
                null
            }
        }
    }

    // ---------------------------------------------------------------------------
    // Move diff matching
    // ---------------------------------------------------------------------------

    private fun moveMatchesDiff(
        state: BoardState,
        move: Move,
        becameEmpty: List<Int>,
        becameOccupied: List<Int>
    ): Boolean {
        val from = move.from
        val to = move.to
        val piece = state.board[from]
        val captured = state.board[to]

        val empty = mutableSetOf<Int>()
        val occupied = mutableSetOf<Int>()

        // Origin always becomes empty
        empty.add(from)

        // Destination becomes occupied (even captures replace)
        occupied.add(to)

        // En passant: captured pawn square also becomes empty
        val isEnPassant = (piece == W_PAWN || piece == B_PAWN) &&
                to == state.enPassantSq && state.enPassantSq >= 0
        if (isEnPassant) {
            val capturedPawnRank = if (state.whiteToMove) rankOf(to) - 1 else rankOf(to) + 1
            empty.add(capturedPawnRank * 8 + fileOf(to))
        }

        // Castling: rook also moves
        if (piece == W_KING) {
            when (to) {
                6 -> { empty.add(7);  occupied.add(5)  }  // O-O
                2 -> { empty.add(0);  occupied.add(3)  }  // O-O-O
            }
        }
        if (piece == B_KING) {
            when (to) {
                62 -> { empty.add(63); occupied.add(61) }  // o-o
                58 -> { empty.add(56); occupied.add(59) }  // o-o-o
            }
        }

        // Normal captures: destination was occupied → it does NOT become empty
        // (the piece there is replaced), so nothing extra to add for empty.

        // If the captured square was also in expected-occupied, visual shows it as now occupied
        // (the moving piece replaced it). No change needed.

        // Check if the computed sets match the visual diff (within tolerance for camera noise)
        val computedEmpty = empty.toSortedSet()
        val computedOccupied = occupied.toSortedSet()
        val visualEmpty = becameEmpty.toSortedSet()
        val visualOccupied = becameOccupied.toSortedSet()

        // Allow the visual to be a SUBSET of the computed diff (some squares may not
        // register due to debounce / partial detection), but not have extra squares.
        return computedEmpty.containsAll(visualEmpty) &&
                computedOccupied.containsAll(visualOccupied) &&
                visualEmpty.isNotEmpty() &&
                (visualEmpty.contains(from) || visualOccupied.contains(to))
    }

    // ---------------------------------------------------------------------------
    // Legal move generation
    // ---------------------------------------------------------------------------

    fun getLegalMoves(fen: String): List<Move> = generateLegalMoves(parseFen(fen))

    private fun generateLegalMoves(state: BoardState): List<Move> {
        val pseudoLegal = generatePseudoLegalMoves(state)
        return pseudoLegal.filter { move ->
            val next = applyMove(state, move)
            !isInCheck(next, state.whiteToMove)
        }
    }

    private fun generatePseudoLegalMoves(state: BoardState): List<Move> {
        val moves = mutableListOf<Move>()
        val board = state.board
        val white = state.whiteToMove

        for (sq in 0 until 64) {
            val piece = board[sq]
            if (piece == EMPTY) continue
            val isWhitePiece = piece.isUpperCase()
            if (isWhitePiece != white) continue

            when (piece.lowercaseChar()) {
                'p' -> generatePawnMoves(state, sq, moves)
                'n' -> generateKnightMoves(state, sq, moves)
                'b' -> generateSlidingMoves(state, sq, moves, BISHOP_DIRS)
                'r' -> generateSlidingMoves(state, sq, moves, ROOK_DIRS)
                'q' -> {
                    generateSlidingMoves(state, sq, moves, BISHOP_DIRS)
                    generateSlidingMoves(state, sq, moves, ROOK_DIRS)
                }
                'k' -> generateKingMoves(state, sq, moves)
            }
        }
        return moves
    }

    private fun generatePawnMoves(state: BoardState, sq: Int, moves: MutableList<Move>) {
        val white = state.whiteToMove
        val dir = if (white) 1 else -1
        val startRank = if (white) 1 else 6
        val promoRank = if (white) 7 else 0
        val rank = rankOf(sq)
        val file = fileOf(sq)

        // Single push
        val oneAhead = sq + dir * 8
        if (oneAhead in 0 until 64 && state.board[oneAhead] == EMPTY) {
            if (rankOf(oneAhead) == promoRank) {
                for (p in listOf('q', 'r', 'b', 'n')) moves.add(Move(sq, oneAhead, p))
            } else {
                moves.add(Move(sq, oneAhead))
            }
            // Double push from start rank
            if (rank == startRank) {
                val twoAhead = sq + dir * 16
                if (state.board[twoAhead] == EMPTY) {
                    moves.add(Move(sq, twoAhead))
                }
            }
        }

        // Captures (including en passant)
        for (df in listOf(-1, 1)) {
            val newFile = file + df
            if (newFile !in 0..7) continue
            val capSq = sq + dir * 8 + df
            if (capSq !in 0 until 64) continue
            val target = state.board[capSq]
            val isCapture = target != EMPTY && target.isUpperCase() != white
            val isEp = capSq == state.enPassantSq && state.enPassantSq >= 0
            if (isCapture || isEp) {
                if (rankOf(capSq) == promoRank) {
                    for (p in listOf('q', 'r', 'b', 'n')) moves.add(Move(sq, capSq, p))
                } else {
                    moves.add(Move(sq, capSq))
                }
            }
        }
    }

    private fun generateKnightMoves(state: BoardState, sq: Int, moves: MutableList<Move>) {
        val white = state.whiteToMove
        val rank = rankOf(sq); val file = fileOf(sq)
        for ((dr, df) in KNIGHT_DELTAS) {
            val r2 = rank + dr; val f2 = file + df
            if (r2 !in 0..7 || f2 !in 0..7) continue
            val to = r2 * 8 + f2
            val target = state.board[to]
            if (target == EMPTY || target.isUpperCase() != white) {
                moves.add(Move(sq, to))
            }
        }
    }

    private fun generateSlidingMoves(
        state: BoardState,
        sq: Int,
        moves: MutableList<Move>,
        dirs: List<Pair<Int, Int>>
    ) {
        val white = state.whiteToMove
        val rank = rankOf(sq); val file = fileOf(sq)
        for ((dr, df) in dirs) {
            var r = rank + dr; var f = file + df
            while (r in 0..7 && f in 0..7) {
                val to = r * 8 + f
                val target = state.board[to]
                if (target == EMPTY) {
                    moves.add(Move(sq, to))
                } else {
                    if (target.isUpperCase() != white) moves.add(Move(sq, to))
                    break
                }
                r += dr; f += df
            }
        }
    }

    private fun generateKingMoves(state: BoardState, sq: Int, moves: MutableList<Move>) {
        val white = state.whiteToMove
        val rank = rankOf(sq); val file = fileOf(sq)

        for ((dr, df) in KING_DELTAS) {
            val r2 = rank + dr; val f2 = file + df
            if (r2 !in 0..7 || f2 !in 0..7) continue
            val to = r2 * 8 + f2
            val target = state.board[to]
            if (target == EMPTY || target.isUpperCase() != white) {
                moves.add(Move(sq, to))
            }
        }

        // Castling
        if (white && sq == 4) {
            // King-side: e1→g1 (sq 4→6)
            if (state.castleWK &&
                state.board[5] == EMPTY && state.board[6] == EMPTY &&
                !isSquareAttacked(state, 4, false) &&
                !isSquareAttacked(state, 5, false) &&
                !isSquareAttacked(state, 6, false)
            ) {
                moves.add(Move(4, 6))
            }
            // Queen-side: e1→c1 (sq 4→2)
            if (state.castleWQ &&
                state.board[3] == EMPTY && state.board[2] == EMPTY && state.board[1] == EMPTY &&
                !isSquareAttacked(state, 4, false) &&
                !isSquareAttacked(state, 3, false) &&
                !isSquareAttacked(state, 2, false)
            ) {
                moves.add(Move(4, 2))
            }
        }
        if (!white && sq == 60) {
            // King-side: e8→g8 (sq 60→62)
            if (state.castleBK &&
                state.board[61] == EMPTY && state.board[62] == EMPTY &&
                !isSquareAttacked(state, 60, true) &&
                !isSquareAttacked(state, 61, true) &&
                !isSquareAttacked(state, 62, true)
            ) {
                moves.add(Move(60, 62))
            }
            // Queen-side: e8→c8 (sq 60→58)
            if (state.castleBQ &&
                state.board[59] == EMPTY && state.board[58] == EMPTY && state.board[57] == EMPTY &&
                !isSquareAttacked(state, 60, true) &&
                !isSquareAttacked(state, 59, true) &&
                !isSquareAttacked(state, 58, true)
            ) {
                moves.add(Move(60, 58))
            }
        }
    }

    // ---------------------------------------------------------------------------
    // Move application
    // ---------------------------------------------------------------------------

    fun applyMove(state: BoardState, move: Move): BoardState {
        val board = state.board.copyOf()
        val from = move.from; val to = move.to
        val piece = board[from]
        val white = state.whiteToMove

        var newEpSq = -1
        var newHalf = state.halfMoveClock + 1
        var castleWK = state.castleWK
        var castleWQ = state.castleWQ
        var castleBK = state.castleBK
        var castleBQ = state.castleBQ

        val isCapture = board[to] != EMPTY
        if (isCapture || piece == W_PAWN || piece == B_PAWN) newHalf = 0

        // En passant capture
        val isEp = (piece == W_PAWN || piece == B_PAWN) &&
                to == state.enPassantSq && state.enPassantSq >= 0
        if (isEp) {
            val capturedRank = if (white) rankOf(to) - 1 else rankOf(to) + 1
            board[capturedRank * 8 + fileOf(to)] = EMPTY
        }

        // Double pawn push → set EP square
        if ((piece == W_PAWN || piece == B_PAWN) && kotlin.math.abs(rankOf(to) - rankOf(from)) == 2) {
            newEpSq = (from + to) / 2
        }

        // Move piece
        board[to] = if (move.promotion != EMPTY) {
            if (white) move.promotion.uppercaseChar() else move.promotion
        } else piece
        board[from] = EMPTY

        // Castling rook moves
        if (piece == W_KING) {
            castleWK = false; castleWQ = false
            when (to) {
                6 -> { board[7] = EMPTY; board[5] = W_ROOK }
                2 -> { board[0] = EMPTY; board[3] = W_ROOK }
            }
        }
        if (piece == B_KING) {
            castleBK = false; castleBQ = false
            when (to) {
                62 -> { board[63] = EMPTY; board[61] = B_ROOK }
                58 -> { board[56] = EMPTY; board[59] = B_ROOK }
            }
        }

        // Revoke castling rights when rook moves or is captured
        if (from == 7 || to == 7) castleWK = false
        if (from == 0 || to == 0) castleWQ = false
        if (from == 63 || to == 63) castleBK = false
        if (from == 56 || to == 56) castleBQ = false

        val fullMove = state.fullMoveNumber + if (!white) 1 else 0

        return state.copy(
            board = board,
            whiteToMove = !white,
            castleWK = castleWK,
            castleWQ = castleWQ,
            castleBK = castleBK,
            castleBQ = castleBQ,
            enPassantSq = newEpSq,
            halfMoveClock = newHalf,
            fullMoveNumber = fullMove
        )
    }

    // ---------------------------------------------------------------------------
    // Check detection
    // ---------------------------------------------------------------------------

    private fun isInCheck(state: BoardState, whiteKing: Boolean): Boolean {
        val kingChar = if (whiteKing) W_KING else B_KING
        val kingSq = state.board.indexOfFirst { it == kingChar }
        if (kingSq < 0) return false
        return isSquareAttacked(state, kingSq, whiteKing)
    }

    /**
     * Return true if [sq] is attacked by the opponent of [whiteOccupies].
     */
    private fun isSquareAttacked(state: BoardState, sq: Int, whiteOccupies: Boolean): Boolean {
        val board = state.board
        val rank = rankOf(sq); val file = fileOf(sq)

        // Attacked by knight?
        for ((dr, df) in KNIGHT_DELTAS) {
            val r2 = rank + dr; val f2 = file + df
            if (r2 !in 0..7 || f2 !in 0..7) continue
            val attacker = board[r2 * 8 + f2]
            if (attacker == EMPTY) continue
            val isWhiteAttacker = attacker.isUpperCase()
            if (isWhiteAttacker == whiteOccupies) continue  // same side
            if (attacker.lowercaseChar() == 'n') return true
        }

        // Attacked by sliding pieces (bishop/queen diagonals, rook/queen straights)
        for ((dr, df) in BISHOP_DIRS) {
            var r = rank + dr; var f = file + df
            while (r in 0..7 && f in 0..7) {
                val attacker = board[r * 8 + f]
                if (attacker != EMPTY) {
                    val isWhiteAttacker = attacker.isUpperCase()
                    if (isWhiteAttacker != whiteOccupies) {
                        val lc = attacker.lowercaseChar()
                        if (lc == 'b' || lc == 'q') return true
                    }
                    break
                }
                r += dr; f += df
            }
        }
        for ((dr, df) in ROOK_DIRS) {
            var r = rank + dr; var f = file + df
            while (r in 0..7 && f in 0..7) {
                val attacker = board[r * 8 + f]
                if (attacker != EMPTY) {
                    val isWhiteAttacker = attacker.isUpperCase()
                    if (isWhiteAttacker != whiteOccupies) {
                        val lc = attacker.lowercaseChar()
                        if (lc == 'r' || lc == 'q') return true
                    }
                    break
                }
                r += dr; f += df
            }
        }

        // Attacked by pawn?
        val pawnDir = if (whiteOccupies) 1 else -1
        for (df in listOf(-1, 1)) {
            val r2 = rank + pawnDir; val f2 = file + df
            if (r2 !in 0..7 || f2 !in 0..7) continue
            val attacker = board[r2 * 8 + f2]
            if (attacker == EMPTY) continue
            val isWhiteAttacker = attacker.isUpperCase()
            if (isWhiteAttacker != whiteOccupies && attacker.lowercaseChar() == 'p') return true
        }

        // Attacked by king?
        for ((dr, df) in KING_DELTAS) {
            val r2 = rank + dr; val f2 = file + df
            if (r2 !in 0..7 || f2 !in 0..7) continue
            val attacker = board[r2 * 8 + f2]
            if (attacker == EMPTY) continue
            val isWhiteAttacker = attacker.isUpperCase()
            if (isWhiteAttacker != whiteOccupies && attacker.lowercaseChar() == 'k') return true
        }

        return false
    }

    // ---------------------------------------------------------------------------
    // Coordinate helpers
    // ---------------------------------------------------------------------------

    private fun rankOf(sq: Int) = sq / 8
    private fun fileOf(sq: Int) = sq % 8

    private fun algToSquare(alg: String): Int {
        if (alg.length < 2) return -1
        val file = alg[0] - 'a'
        val rank = alg[1] - '1'
        if (file !in 0..7 || rank !in 0..7) return -1
        return rank * 8 + file
    }

    private fun parseUci(uci: String): Move? {
        if (uci.length < 4) return null
        val from = algToSquare(uci.substring(0, 2))
        val to = algToSquare(uci.substring(2, 4))
        if (from < 0 || to < 0) return null
        val promo = if (uci.length == 5) uci[4] else EMPTY
        return Move(from, to, promo)
    }

    companion object {
        fun squareToAlg(sq: Int): String {
            val file = sq % 8
            val rank = sq / 8
            return "${('a' + file)}${rank + 1}"
        }

        private val KNIGHT_DELTAS = listOf(
            Pair(-2, -1), Pair(-2, 1), Pair(-1, -2), Pair(-1, 2),
            Pair(1, -2), Pair(1, 2), Pair(2, -1), Pair(2, 1)
        )
        private val BISHOP_DIRS = listOf(Pair(1, 1), Pair(1, -1), Pair(-1, 1), Pair(-1, -1))
        private val ROOK_DIRS   = listOf(Pair(1, 0), Pair(-1, 0), Pair(0, 1), Pair(0, -1))
        private val KING_DELTAS = listOf(
            Pair(1, 0), Pair(-1, 0), Pair(0, 1), Pair(0, -1),
            Pair(1, 1), Pair(1, -1), Pair(-1, 1), Pair(-1, -1)
        )
    }
}
