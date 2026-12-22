package com.autochess.chess

enum class GameStatus {
    IN_PROGRESS,
    WHITE_WINS_CHECKMATE,
    BLACK_WINS_CHECKMATE,
    DRAW_STALEMATE,
    DRAW_FIFTY_MOVE,
    DRAW_INSUFFICIENT_MATERIAL,
    DRAW_THREEFOLD_REPETITION
}

/**
 * Full, strictly validated Chess rules implementation.
 * Supports castling, en passant, promotions, pins, checks, FEN I/O, and draw detection.
 */
class ChessGame private constructor(
    val board: IntArray,
    var sideToMove: PieceColor,
    var castlingRights: Int,
    var enPassantSquare: Int,
    var halfMoveClock: Int,
    var fullMoveNumber: Int,
    private val moveHistoryList: MutableList<Move>,
    private val positionCounts: MutableMap<String, Int>,
    val initialFen: String
) {
    val moveHistory: List<Move> get() = moveHistoryList

    companion object {
        const val CASTLE_WK = 1
        const val CASTLE_WQ = 2
        const val CASTLE_BK = 4
        const val CASTLE_BQ = 8

        const val START_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"

        private val KNIGHT_OFFSETS = arrayOf(
            intArrayOf(-2, -1), intArrayOf(-2, 1),
            intArrayOf(-1, -2), intArrayOf(-1, 2),
            intArrayOf(1, -2), intArrayOf(1, 2),
            intArrayOf(2, -1), intArrayOf(2, 1)
        )

        private val BISHOP_DIRS = arrayOf(
            intArrayOf(-1, -1), intArrayOf(-1, 1),
            intArrayOf(1, -1), intArrayOf(1, 1)
        )

        private val ROOK_DIRS = arrayOf(
            intArrayOf(-1, 0), intArrayOf(1, 0),
            intArrayOf(0, -1), intArrayOf(0, 1)
        )

        private val QUEEN_DIRS = BISHOP_DIRS + ROOK_DIRS

        private val PROMO_TYPES = arrayOf(
            PieceType.QUEEN, PieceType.ROOK, PieceType.BISHOP, PieceType.KNIGHT
        )

        fun startPosition(): ChessGame = fromFen(START_FEN)

        fun fromFen(fen: String): ChessGame {
            val parts = fen.trim().split(Regex("\\s+"))
            require(parts.size >= 4) { "Invalid FEN: $fen" }

            val board = IntArray(64)
            val ranks = parts[0].split('/')
            require(ranks.size == 8) { "Invalid FEN board: ${parts[0]}" }

            for (r in 0..7) {
                val chessRank = 7 - r
                var file = 0
                for (c in ranks[r]) {
                    if (c in '1'..'8') {
                        file += (c - '0')
                    } else {
                        require(file < 8) { "FEN rank overflow: ${ranks[r]}" }
                        val piece = Piece.fromFenChar(c)
                        require(piece != Piece.EMPTY) { "Unknown FEN piece: $c" }
                        board[Square.of(file, chessRank)] = piece
                        file++
                    }
                }
                require(file == 8) { "FEN rank width != 8: ${ranks[r]}" }
            }

            val side = when (parts[1]) {
                "w" -> PieceColor.WHITE
                "b" -> PieceColor.BLACK
                else -> throw IllegalArgumentException("Invalid side to move: ${parts[1]}")
            }

            var castling = 0
            if (parts[2] != "-") {
                if ('K' in parts[2]) castling = castling or CASTLE_WK
                if ('Q' in parts[2]) castling = castling or CASTLE_WQ
                if ('k' in parts[2]) castling = castling or CASTLE_BK
                if ('q' in parts[2]) castling = castling or CASTLE_BQ
            }

            val ep = if (parts[3] == "-") -1 else Square.fromAlgebraic(parts[3])
            val half = parts.getOrNull(4)?.toIntOrNull() ?: 0
            val full = parts.getOrNull(5)?.toIntOrNull() ?: 1

            val game = ChessGame(
                board = board,
                sideToMove = side,
                castlingRights = castling,
                enPassantSquare = ep,
                halfMoveClock = half,
                fullMoveNumber = full,
                moveHistoryList = mutableListOf(),
                positionCounts = mutableMapOf(),
                initialFen = fen.trim()
            )
            val key = game.positionKey()
            game.positionCounts[key] = 1
            return game
        }
    }

    fun copy(): ChessGame = ChessGame(
        board = board.copyOf(),
        sideToMove = sideToMove,
        castlingRights = castlingRights,
        enPassantSquare = enPassantSquare,
        halfMoveClock = halfMoveClock,
        fullMoveNumber = fullMoveNumber,
        moveHistoryList = moveHistoryList.toMutableList(),
        positionCounts = positionCounts.toMutableMap(),
        initialFen = initialFen
    )

    fun toFen(): String {
        val sb = StringBuilder(80)
        for (rank in 7 downTo 0) {
            var empty = 0
            for (file in 0..7) {
                val p = board[Square.of(file, rank)]
                if (p == Piece.EMPTY) {
                    empty++
                } else {
                    if (empty > 0) {
                        sb.append(empty)
                        empty = 0
                    }
                    sb.append(Piece.toFenChar(p))
                }
            }
            if (empty > 0) sb.append(empty)
            if (rank > 0) sb.append('/')
        }
        sb.append(' ')
        sb.append(if (sideToMove == PieceColor.WHITE) 'w' else 'b')
        sb.append(' ')
        if (castlingRights == 0) {
            sb.append('-')
        } else {
            if ((castlingRights and CASTLE_WK) != 0) sb.append('K')
            if ((castlingRights and CASTLE_WQ) != 0) sb.append('Q')
            if ((castlingRights and CASTLE_BK) != 0) sb.append('k')
            if ((castlingRights and CASTLE_BQ) != 0) sb.append('q')
        }
        sb.append(' ')
        sb.append(if (enPassantSquare == -1) "-" else Square.toAlgebraic(enPassantSquare))
        sb.append(' ')
        sb.append(halfMoveClock)
        sb.append(' ')
        sb.append(fullMoveNumber)
        return sb.toString()
    }

    private fun hasLegalEnPassantCapture(): Boolean {
        if (enPassantSquare == -1) return false
        val epFile = Square.fileOf(enPassantSquare)
        val epRank = Square.rankOf(enPassantSquare)
        val pawnRank = if (sideToMove == PieceColor.WHITE) epRank - 1 else epRank + 1
        if (pawnRank !in 0..7) return false
        val ourPawn = if (sideToMove == PieceColor.WHITE) Piece.WP else Piece.BP

        var candidateExists = false
        if (epFile > 0 && board[Square.of(epFile - 1, pawnRank)] == ourPawn) candidateExists = true
        if (epFile < 7 && board[Square.of(epFile + 1, pawnRank)] == ourPawn) candidateExists = true
        if (!candidateExists) return false

        // Must verify legality (e.g., exclude horizontally pinned en passant captures)
        return generateLegalMoves().any { it.isEnPassant }
    }

    private fun positionKey(): String {
        val sb = StringBuilder(72)
        for (rank in 7 downTo 0) {
            var empty = 0
            for (file in 0..7) {
                val p = board[Square.of(file, rank)]
                if (p == Piece.EMPTY) {
                    empty++
                } else {
                    if (empty > 0) {
                        sb.append(empty)
                        empty = 0
                    }
                    sb.append(Piece.toFenChar(p))
                }
            }
            if (empty > 0) sb.append(empty)
            if (rank > 0) sb.append('/')
        }
        sb.append(' ')
        sb.append(if (sideToMove == PieceColor.WHITE) 'w' else 'b')
        sb.append(' ')
        if (castlingRights == 0) {
            sb.append('-')
        } else {
            if ((castlingRights and CASTLE_WK) != 0) sb.append('K')
            if ((castlingRights and CASTLE_WQ) != 0) sb.append('Q')
            if ((castlingRights and CASTLE_BK) != 0) sb.append('k')
            if ((castlingRights and CASTLE_BQ) != 0) sb.append('q')
        }
        sb.append(' ')
        sb.append(if (hasLegalEnPassantCapture()) Square.toAlgebraic(enPassantSquare) else "-")
        return sb.toString()
    }

    fun repetitionCount(): Int = positionCounts[positionKey()] ?: 0

    fun isThreefoldRepetition(): Boolean = repetitionCount() >= 3

    fun uciMoves(): List<String> = moveHistoryList.map { it.toUci() }

    fun findKingSquare(color: PieceColor): Int {
        val target = if (color == PieceColor.WHITE) Piece.WK else Piece.BK
        for (sq in 0..63) {
            if (board[sq] == target) return sq
        }
        return -1
    }

    fun isInCheck(color: PieceColor = sideToMove): Boolean {
        val kingSq = findKingSquare(color)
        if (kingSq == -1) return false
        return isSquareAttackedBy(kingSq, color.opposite())
    }

    fun isSquareAttackedBy(sq: Int, attacker: PieceColor): Boolean {
        val f = Square.fileOf(sq)
        val r = Square.rankOf(sq)

        // Pawn attacks
        val pawnPiece = if (attacker == PieceColor.WHITE) Piece.WP else Piece.BP
        val pawnRank = if (attacker == PieceColor.WHITE) r - 1 else r + 1
        if (pawnRank in 0..7) {
            if (f > 0 && board[Square.of(f - 1, pawnRank)] == pawnPiece) return true
            if (f < 7 && board[Square.of(f + 1, pawnRank)] == pawnPiece) return true
        }

        // Knight attacks
        val knightPiece = if (attacker == PieceColor.WHITE) Piece.WN else Piece.BN
        for (d in KNIGHT_OFFSETS) {
            val nf = f + d[0]
            val nr = r + d[1]
            if (nf in 0..7 && nr in 0..7 && board[Square.of(nf, nr)] == knightPiece) return true
        }

        // King attacks
        val kingPiece = if (attacker == PieceColor.WHITE) Piece.WK else Piece.BK
        for (df in -1..1) {
            for (dr in -1..1) {
                if (df == 0 && dr == 0) continue
                val kf = f + df
                val kr = r + dr
                if (kf in 0..7 && kr in 0..7 && board[Square.of(kf, kr)] == kingPiece) return true
            }
        }

        // Diagonal sliders (Bishop / Queen)
        val bishopPiece = if (attacker == PieceColor.WHITE) Piece.WB else Piece.BB
        val queenPiece = if (attacker == PieceColor.WHITE) Piece.WQ else Piece.BQ
        for (d in BISHOP_DIRS) {
            var cf = f + d[0]
            var cr = r + d[1]
            while (cf in 0..7 && cr in 0..7) {
                val p = board[Square.of(cf, cr)]
                if (p != Piece.EMPTY) {
                    if (p == bishopPiece || p == queenPiece) return true
                    break
                }
                cf += d[0]
                cr += d[1]
            }
        }

        // Orthogonal sliders (Rook / Queen)
        val rookPiece = if (attacker == PieceColor.WHITE) Piece.WR else Piece.BR
        for (d in ROOK_DIRS) {
            var cf = f + d[0]
            var cr = r + d[1]
            while (cf in 0..7 && cr in 0..7) {
                val p = board[Square.of(cf, cr)]
                if (p != Piece.EMPTY) {
                    if (p == rookPiece || p == queenPiece) return true
                    break
                }
                cf += d[0]
                cr += d[1]
            }
        }

        return false
    }

    fun generateLegalMoves(): List<Move> {
        val pseudo = generatePseudoLegalMoves()
        val legal = ArrayList<Move>(pseudo.size)
        val us = sideToMove
        for (m in pseudo) {
            val savedBoard = board.copyOf()
            val savedSide = sideToMove
            val savedCastling = castlingRights
            val savedEp = enPassantSquare
            val savedHalf = halfMoveClock
            val savedFull = fullMoveNumber

            applyMoveUnchecked(m, recordHistory = false)
            val leavesInCheck = isInCheck(us)

            System.arraycopy(savedBoard, 0, board, 0, 64)
            sideToMove = savedSide
            castlingRights = savedCastling
            enPassantSquare = savedEp
            halfMoveClock = savedHalf
            fullMoveNumber = savedFull

            if (!leavesInCheck) {
                legal.add(m)
            }
        }
        return legal
    }

    private fun generatePseudoLegalMoves(): List<Move> {
        val moves = ArrayList<Move>(48)
        val us = sideToMove
        val them = us.opposite()

        for (sq in 0..63) {
            val p = board[sq]
            if (p == Piece.EMPTY || !Piece.isColor(p, us)) continue

            val f = Square.fileOf(sq)
            val r = Square.rankOf(sq)

            when (Piece.typeOf(p)) {
                PieceType.PAWN -> generatePawnMoves(sq, f, r, us, them, moves)
                PieceType.KNIGHT -> {
                    for (d in KNIGHT_OFFSETS) {
                        val nf = f + d[0]
                        val nr = r + d[1]
                        if (nf in 0..7 && nr in 0..7) {
                            val to = Square.of(nf, nr)
                            val target = board[to]
                            if (target == Piece.EMPTY || Piece.isColor(target, them)) {
                                moves.add(Move(sq, to, isCapture = target != Piece.EMPTY))
                            }
                        }
                    }
                }
                PieceType.BISHOP -> generateSliderMoves(sq, f, r, BISHOP_DIRS, them, moves)
                PieceType.ROOK -> generateSliderMoves(sq, f, r, ROOK_DIRS, them, moves)
                PieceType.QUEEN -> generateSliderMoves(sq, f, r, QUEEN_DIRS, them, moves)
                PieceType.KING -> generateKingMoves(sq, f, r, us, them, moves)
                null -> Unit
            }
        }
        return moves
    }

    private fun generatePawnMoves(
        sq: Int, f: Int, r: Int, us: PieceColor, them: PieceColor, moves: MutableList<Move>
    ) {
        val dir = if (us == PieceColor.WHITE) 1 else -1
        val startRank = if (us == PieceColor.WHITE) 1 else 6
        val promoRank = if (us == PieceColor.WHITE) 7 else 0

        val oneStepRank = r + dir
        if (oneStepRank in 0..7) {
            val oneStepSq = Square.of(f, oneStepRank)
            if (board[oneStepSq] == Piece.EMPTY) {
                if (oneStepRank == promoRank) {
                    for (pt in PROMO_TYPES) {
                        moves.add(Move(sq, oneStepSq, promotion = pt))
                    }
                } else {
                    moves.add(Move(sq, oneStepSq))
                    if (r == startRank) {
                        val twoStepSq = Square.of(f, r + 2 * dir)
                        if (board[twoStepSq] == Piece.EMPTY) {
                            moves.add(Move(sq, twoStepSq, isDoublePawnPush = true))
                        }
                    }
                }
            }

            // Diagonal captures & en passant
            for (df in intArrayOf(-1, 1)) {
                val cf = f + df
                if (cf !in 0..7) continue
                val capSq = Square.of(cf, oneStepRank)
                val target = board[capSq]
                if (target != Piece.EMPTY && Piece.isColor(target, them)) {
                    if (oneStepRank == promoRank) {
                        for (pt in PROMO_TYPES) {
                            moves.add(Move(sq, capSq, promotion = pt, isCapture = true))
                        }
                    } else {
                        moves.add(Move(sq, capSq, isCapture = true))
                    }
                } else if (capSq == enPassantSquare) {
                    moves.add(Move(sq, capSq, isCapture = true, isEnPassant = true))
                }
            }
        }
    }

    private fun generateSliderMoves(
        sq: Int, f: Int, r: Int, dirs: Array<IntArray>, them: PieceColor, moves: MutableList<Move>
    ) {
        for (d in dirs) {
            var cf = f + d[0]
            var cr = r + d[1]
            while (cf in 0..7 && cr in 0..7) {
                val to = Square.of(cf, cr)
                val target = board[to]
                if (target == Piece.EMPTY) {
                    moves.add(Move(sq, to))
                } else {
                    if (Piece.isColor(target, them)) {
                        moves.add(Move(sq, to, isCapture = true))
                    }
                    break
                }
                cf += d[0]
                cr += d[1]
            }
        }
    }

    private fun generateKingMoves(
        sq: Int, f: Int, r: Int, us: PieceColor, them: PieceColor, moves: MutableList<Move>
    ) {
        for (df in -1..1) {
            for (dr in -1..1) {
                if (df == 0 && dr == 0) continue
                val nf = f + df
                val nr = r + dr
                if (nf in 0..7 && nr in 0..7) {
                    val to = Square.of(nf, nr)
                    val target = board[to]
                    if (target == Piece.EMPTY || Piece.isColor(target, them)) {
                        moves.add(Move(sq, to, isCapture = target != Piece.EMPTY))
                    }
                }
            }
        }

        // Castling
        if (us == PieceColor.WHITE && sq == Square.E1) {
            if ((castlingRights and CASTLE_WK) != 0 &&
                board[Square.F1] == Piece.EMPTY &&
                board[Square.G1] == Piece.EMPTY &&
                board[Square.H1] == Piece.WR &&
                !isSquareAttackedBy(Square.E1, them) &&
                !isSquareAttackedBy(Square.F1, them) &&
                !isSquareAttackedBy(Square.G1, them)
            ) {
                moves.add(Move(Square.E1, Square.G1, isCastleKingside = true))
            }
            if ((castlingRights and CASTLE_WQ) != 0 &&
                board[Square.D1] == Piece.EMPTY &&
                board[Square.C1] == Piece.EMPTY &&
                board[Square.B1] == Piece.EMPTY &&
                board[Square.A1] == Piece.WR &&
                !isSquareAttackedBy(Square.E1, them) &&
                !isSquareAttackedBy(Square.D1, them) &&
                !isSquareAttackedBy(Square.C1, them)
            ) {
                moves.add(Move(Square.E1, Square.C1, isCastleQueenside = true))
            }
        } else if (us == PieceColor.BLACK && sq == Square.E8) {
            if ((castlingRights and CASTLE_BK) != 0 &&
                board[Square.F8] == Piece.EMPTY &&
                board[Square.G8] == Piece.EMPTY &&
                board[Square.H8] == Piece.BR &&
                !isSquareAttackedBy(Square.E8, them) &&
                !isSquareAttackedBy(Square.F8, them) &&
                !isSquareAttackedBy(Square.G8, them)
            ) {
                moves.add(Move(Square.E8, Square.G8, isCastleKingside = true))
            }
            if ((castlingRights and CASTLE_BQ) != 0 &&
                board[Square.D8] == Piece.EMPTY &&
                board[Square.C8] == Piece.EMPTY &&
                board[Square.B8] == Piece.EMPTY &&
                board[Square.A8] == Piece.BR &&
                !isSquareAttackedBy(Square.E8, them) &&
                !isSquareAttackedBy(Square.D8, them) &&
                !isSquareAttackedBy(Square.C8, them)
            ) {
                moves.add(Move(Square.E8, Square.C8, isCastleQueenside = true))
            }
        }
    }

    fun findLegalMoveByUci(uci: String): Move? {
        val cleaned = uci.trim().lowercase()
        if (cleaned.length < 4) return null
        return generateLegalMoves().firstOrNull { it.toUci() == cleaned }
    }

    fun makeMoveUci(uci: String): Move? {
        val legal = findLegalMoveByUci(uci) ?: return null
        makeMove(legal)
        return legal
    }

    fun makeMove(move: Move) {
        val matching = generateLegalMoves().firstOrNull {
            it.from == move.from && it.to == move.to && it.promotion == move.promotion
        } ?: throw IllegalArgumentException("Illegal move: $move in position ${toFen()}")
        applyMoveUnchecked(matching, recordHistory = true)
    }

    private fun applyMoveUnchecked(move: Move, recordHistory: Boolean) {
        val us = sideToMove
        val movingPiece = board[move.from]
        val capturedPiece = board[move.to]

        board[move.from] = Piece.EMPTY

        if (move.isEnPassant) {
            val capRank = if (us == PieceColor.WHITE) Square.rankOf(move.to) - 1 else Square.rankOf(move.to) + 1
            board[Square.of(Square.fileOf(move.to), capRank)] = Piece.EMPTY
        }

        if (move.promotion != null) {
            board[move.to] = Piece.of(us, move.promotion)
        } else {
            board[move.to] = movingPiece
        }

        if (move.isCastleKingside) {
            if (us == PieceColor.WHITE) {
                board[Square.H1] = Piece.EMPTY
                board[Square.F1] = Piece.WR
            } else {
                board[Square.H8] = Piece.EMPTY
                board[Square.F8] = Piece.BR
            }
        } else if (move.isCastleQueenside) {
            if (us == PieceColor.WHITE) {
                board[Square.A1] = Piece.EMPTY
                board[Square.D1] = Piece.WR
            } else {
                board[Square.A8] = Piece.EMPTY
                board[Square.D8] = Piece.BR
            }
        }

        // Update castling rights
        if (movingPiece == Piece.WK) castlingRights = castlingRights and (CASTLE_WK or CASTLE_WQ).inv()
        if (movingPiece == Piece.BK) castlingRights = castlingRights and (CASTLE_BK or CASTLE_BQ).inv()
        if (move.from == Square.A1 || move.to == Square.A1) castlingRights = castlingRights and CASTLE_WQ.inv()
        if (move.from == Square.H1 || move.to == Square.H1) castlingRights = castlingRights and CASTLE_WK.inv()
        if (move.from == Square.A8 || move.to == Square.A8) castlingRights = castlingRights and CASTLE_BQ.inv()
        if (move.from == Square.H8 || move.to == Square.H8) castlingRights = castlingRights and CASTLE_BK.inv()

        // Update en passant target
        enPassantSquare = if (move.isDoublePawnPush) {
            val midRank = (Square.rankOf(move.from) + Square.rankOf(move.to)) / 2
            Square.of(Square.fileOf(move.from), midRank)
        } else {
            -1
        }

        // Halfmove clock
        val isPawnMove = movingPiece == Piece.WP || movingPiece == Piece.BP
        halfMoveClock = if (isPawnMove || capturedPiece != Piece.EMPTY || move.isEnPassant) 0 else halfMoveClock + 1

        if (us == PieceColor.BLACK) {
            fullMoveNumber++
        }
        sideToMove = us.opposite()

        if (recordHistory) {
            moveHistoryList.add(move)
            val key = positionKey()
            positionCounts[key] = (positionCounts[key] ?: 0) + 1
        }
    }

    fun getStatus(): GameStatus {
        val legal = generateLegalMoves()
        if (legal.isEmpty()) {
            return if (isInCheck(sideToMove)) {
                if (sideToMove == PieceColor.WHITE) GameStatus.BLACK_WINS_CHECKMATE
                else GameStatus.WHITE_WINS_CHECKMATE
            } else {
                GameStatus.DRAW_STALEMATE
            }
        }
        if (halfMoveClock >= 100) return GameStatus.DRAW_FIFTY_MOVE
        if ((positionCounts[positionKey()] ?: 0) >= 3) return GameStatus.DRAW_THREEFOLD_REPETITION
        if (isInsufficientMaterial()) return GameStatus.DRAW_INSUFFICIENT_MATERIAL
        return GameStatus.IN_PROGRESS
    }

    fun isGameOver(): Boolean = getStatus() != GameStatus.IN_PROGRESS

    private fun isInsufficientMaterial(): Boolean {
        var minorCount = 0
        var lastMinorSq = -1
        var lastMinorType: PieceType? = null
        for (sq in 0..63) {
            val p = board[sq]
            if (p == Piece.EMPTY || p == Piece.WK || p == Piece.BK) continue
            val t = Piece.typeOf(p)
            if (t == PieceType.PAWN || t == PieceType.ROOK || t == PieceType.QUEEN) return false
            minorCount++
            if (minorCount > 2) return false
            if (minorCount == 2) {
                // Only K+B vs K+B on same color squares is strictly dead draw
                if (t == PieceType.BISHOP && lastMinorType == PieceType.BISHOP) {
                    val c1 = (Square.fileOf(lastMinorSq) + Square.rankOf(lastMinorSq)) and 1
                    val c2 = (Square.fileOf(sq) + Square.rankOf(sq)) and 1
                    if (c1 == c2) continue
                }
                return false
            }
            lastMinorSq = sq
            lastMinorType = t
        }
        return true
    }

    /**
     * Returns the simplified occupancy state of each square:
     * 0 = EMPTY, 1 = WHITE piece, 2 = BLACK piece.
     */
    fun occupancyMap(): IntArray {
        val occ = IntArray(64)
        for (sq in 0..63) {
            val p = board[sq]
            occ[sq] = when {
                Piece.isWhite(p) -> 1
                Piece.isBlack(p) -> 2
                else -> 0
            }
        }
        return occ
    }
}
