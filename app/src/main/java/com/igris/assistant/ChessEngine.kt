package com.igris.assistant

import kotlin.math.abs

/**
 * Pure-Kotlin fair-play-safe Chess Coach Engine for Android overlay hints.
 * STRICT: Analysis / visual coaching ONLY — zero auto-click or tap automation.
 *
 * Features:
 * - Material + PeSTO-style Piece-Square Tables + checkmate (100000 - ply) / draw (0)
 * - Quiescence search (captures/promotions only) to avoid horizon blunders
 * - Zobrist hashing + fixed bounded 64K-entry Transposition Table
 * - Move ordering: TT move -> MVV-LVA captures -> Promotions -> Killers -> History
 * - Iterative deepening strictly capped at maxMillis (default 300ms)
 * - Tiny built-in opening book (first 4-6 moves: Italian, Sicilian, Ruy Lopez, London, QGD)
 * - Tactical pattern detector: Fork, Pin, Skewer, Back-rank mate threat, Discovered attack,
 *   Free piece, Mate in N, Center control, Development
 * - Hanging-piece / blunder threat alerts on user pieces
 */
object ChessEngine {

    const val PAWN = 1
    const val KNIGHT = 2
    const val BISHOP = 3
    const val ROOK = 4
    const val QUEEN = 5
    const val KING = 6

    const val MATE_SCORE = 100_000
    const val INF = 1_000_000
    private const val TT_SIZE = 1 shl 16 // 65,536 bounded entries (~1.5 MB RAM)
    private const val TT_MASK = TT_SIZE - 1
    private const val TT_EXACT = 0
    private const val TT_LOWER = 1
    private const val TT_UPPER = 2
    private const val MAX_PLY = 32

    private val MATERIAL = intArrayOf(0, 100, 320, 330, 500, 900, 0)
    private val PIECE_NAMES = arrayOf("", "Pawn", "Knight", "Bishop", "Rook", "Queen", "King")

    // Piece-Square Tables from White's perspective (index 0 = a8, 63 = h1)
    private val PST_PAWN = intArrayOf(
        0,  0,  0,  0,  0,  0,  0,  0,
       50, 50, 50, 50, 50, 50, 50, 50,
       10, 10, 20, 30, 30, 20, 10, 10,
        5,  5, 10, 28, 28, 10,  5,  5,
        0,  0,  0, 24, 24,  0,  0,  0,
        5, -5,-10,  0,  0,-10, -5,  5,
        5, 10, 10,-20,-20, 10, 10,  5,
        0,  0,  0,  0,  0,  0,  0,  0
    )
    private val PST_KNIGHT = intArrayOf(
      -50,-40,-30,-30,-30,-30,-40,-50,
      -40,-20,  0,  0,  0,  0,-20,-40,
      -30,  0, 12, 18, 18, 12,  0,-30,
      -30,  5, 18, 24, 24, 18,  5,-30,
      -30,  0, 18, 24, 24, 18,  0,-30,
      -30,  5, 12, 16, 16, 12,  5,-30,
      -40,-20,  0,  5,  5,  0,-20,-40,
      -50,-40,-30,-30,-30,-30,-40,-50
    )
    private val PST_BISHOP = intArrayOf(
      -20,-10,-10,-10,-10,-10,-10,-20,
      -10,  0,  0,  0,  0,  0,  0,-10,
      -10,  0,  8, 12, 12,  8,  0,-10,
      -10,  6,  6, 12, 12,  6,  6,-10,
      -10,  0, 12, 12, 12, 12,  0,-10,
      -10, 10, 10, 10, 10, 10, 10,-10,
      -10,  6,  0,  0,  0,  0,  6,-10,
      -20,-10,-10,-10,-10,-10,-10,-20
    )
    private val PST_ROOK = intArrayOf(
        0,  0,  0,  0,  0,  0,  0,  0,
        6, 12, 12, 12, 12, 12, 12,  6,
       -5,  0,  0,  0,  0,  0,  0, -5,
       -5,  0,  0,  0,  0,  0,  0, -5,
       -5,  0,  0,  0,  0,  0,  0, -5,
       -5,  0,  0,  0,  0,  0,  0, -5,
       -5,  0,  0,  0,  0,  0,  0, -5,
        0,  0,  2,  8,  8,  2,  0,  0
    )
    private val PST_QUEEN = intArrayOf(
      -20,-10,-10, -5, -5,-10,-10,-20,
      -10,  0,  0,  0,  0,  0,  0,-10,
      -10,  0,  6,  6,  6,  6,  0,-10,
       -5,  0,  6,  6,  6,  6,  0, -5,
        0,  0,  6,  6,  6,  6,  0, -5,
      -10,  5,  6,  6,  6,  6,  0,-10,
      -10,  0,  5,  0,  0,  0,  0,-10,
      -20,-10,-10, -5, -5,-10,-10,-20
    )
    private val PST_KING_MID = intArrayOf(
      -30,-40,-40,-50,-50,-40,-40,-30,
      -30,-40,-40,-50,-50,-40,-40,-30,
      -30,-40,-40,-50,-50,-40,-40,-30,
      -30,-40,-40,-50,-50,-40,-40,-30,
      -20,-30,-30,-40,-40,-30,-30,-20,
      -10,-20,-20,-20,-20,-20,-20,-10,
       20, 20,  0,  0,  0,  0, 20, 20,
       20, 30, 10,  0,  0, 10, 30, 20
    )
    private val PST_KING_END = intArrayOf(
      -50,-40,-30,-20,-20,-30,-40,-50,
      -30,-20,-10,  0,  0,-10,-20,-30,
      -30,-10, 20, 30, 30, 20,-10,-30,
      -30,-10, 30, 40, 40, 30,-10,-30,
      -30,-10, 30, 40, 40, 30,-10,-30,
      -30,-10, 20, 30, 30, 20,-10,-30,
      -30,-30,  0,  0,  0,  0,-30,-30,
      -50,-30,-30,-30,-30,-30,-30,-50
    )

    // Deterministic Zobrist keys via SplitMix64
    private val ZOBRIST_PIECE = Array(12) { LongArray(64) }
    private val ZOBRIST_SIDE: Long
    private val ZOBRIST_CASTLE = LongArray(16)
    private val ZOBRIST_EP = LongArray(8)

    init {
        var seed = 0x51A7F3C9B2E8D401L
        fun nextRand(): Long {
            seed += -0x61c8864680b583ebL
            var z = seed
            z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
            z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
            return z xor (z ushr 31)
        }
        for (p in 0 until 12) {
            for (s in 0 until 64) ZOBRIST_PIECE[p][s] = nextRand()
        }
        ZOBRIST_SIDE = nextRand()
        for (c in 0 until 16) ZOBRIST_CASTLE[c] = nextRand()
        for (f in 0 until 8) ZOBRIST_EP[f] = nextRand()
    }

    // Opening book keyed by piece placement + turn + castling
    private data class BookEntry(val name: String, val moves: List<Pair<String, String>>)

    private val OPENING_BOOK: Map<String, BookEntry> = mapOf(
        // Starting position
        "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq" to BookEntry(
            "Start",
            listOf("e2e4" to "Center control", "d2d4" to "Center control", "g1f3" to "Development")
        ),
        // After 1. e4
        "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq" to BookEntry(
            "King's Pawn",
            listOf("c7c5" to "Sicilian Defense", "e7e5" to "Center control", "e7e6" to "French Defense")
        ),
        // After 1. e4 e5
        "rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq" to BookEntry(
            "Open Game",
            listOf("g1f3" to "Development", "f1c4" to "Development", "b1c3" to "Development")
        ),
        // After 1. e4 e5 2. Nf3
        "rnbqkbnr/pppp1ppp/8/4p3/4P3/5N2/PPPP1PPP/RNBQKB1R b KQkq" to BookEntry(
            "Open Game",
            listOf("b8c6" to "Development", "g8f6" to "Petrov Defense", "d7d6" to "Philidor")
        ),
        // After 1. e4 e5 2. Nf3 Nc6
        "r1bqkbnr/pppp1ppp/2n5/4p3/4P3/5N2/PPPP1PPP/RNBQKB1R w KQkq" to BookEntry(
            "Italian / Ruy Lopez",
            listOf("f1c4" to "Development", "f1b5" to "Development", "d2d4" to "Center control")
        ),
        // After 1. e4 e5 2. Nf3 Nc6 3. Bc4 (Italian Game)
        "r1bqkbnr/pppp1ppp/2n5/4p3/2B1P3/5N2/PPPP1PPP/RNBQK2R b KQkq" to BookEntry(
            "Italian Game",
            listOf("f8c5" to "Development", "g8f6" to "Development", "d7d6" to "Solid")
        ),
        // After 1. e4 c5 (Sicilian)
        "rnbqkbnr/pp1ppppp/8/2p5/4P3/8/PPPP1PPP/RNBQKBNR w KQkq" to BookEntry(
            "Sicilian Defense",
            listOf("g1f3" to "Development", "b1c3" to "Development", "c2c3" to "Alapin")
        ),
        // After 1. e4 c5 2. Nf3
        "rnbqkbnr/pp1ppppp/8/2p5/4P3/5N2/PPPP1PPP/RNBQKB1R b KQkq" to BookEntry(
            "Sicilian Defense",
            listOf("d7d6" to "Center control", "b8c6" to "Development", "e7e6" to "Solid")
        ),
        // After 1. d4
        "rnbqkbnr/pppppppp/8/8/3P4/8/PPP1PPPP/RNBQKBNR b KQkq" to BookEntry(
            "Queen's Pawn",
            listOf("d7d5" to "Center control", "g8f6" to "Development", "e7e6" to "Solid")
        ),
        // After 1. d4 d5
        "rnbqkbnr/ppp1pppp/8/3p4/3P4/8/PPP1PPPP/RNBQKBNR w KQkq" to BookEntry(
            "QGD / London",
            listOf("c2c4" to "Center control", "c1f4" to "London System", "g1f3" to "Development")
        ),
        // After 1. d4 d5 2. c4 (Queen's Gambit)
        "rnbqkbnr/ppp1pppp/8/3p4/2PP4/8/PP2PPPP/RNBQKBNR b KQkq" to BookEntry(
            "Queen's Gambit",
            listOf("e7e6" to "QGD solid", "c7c6" to "Slav Defense", "d5c4" to "QGA")
        ),
        // After 1. d4 d5 2. Bf4 (London System)
        "rnbqkbnr/ppp1pppp/8/3p4/3P1B2/8/PPP1PPPP/RN1QKBNR b KQkq" to BookEntry(
            "London System",
            listOf("g8f6" to "Development", "c7c5" to "Center control", "e7e6" to "Solid")
        )
    )

    data class FenValidation(val valid: Boolean, val error: String = "")

    data class CandidateMove(
        val uci: String,
        val scoreCp: Int,
        val mateIn: Int? = null,
        val tag: String = "Solid",
        val hinglishNote: String = ""
    )

    data class ThreatInfo(
        val square: String,
        val piece: String,
        val attackerSq: String,
        val message: String
    )

    data class AnalysisResult(
        val valid: Boolean,
        val error: String = "",
        val sideToMove: String = "w",
        val fromBook: Boolean = false,
        val openingName: String = "",
        val depth: Int = 0,
        val nodes: Long = 0,
        val elapsedMs: Long = 0,
        val evalCp: Int = 0,
        val mateIn: Int? = null,
        val topMoves: List<CandidateMove> = emptyList(),
        val threats: List<ThreatInfo> = emptyList()
    )

    // Packed move representation: from(6) | to(6) << 6 | promo(3) << 12 | flags(3) << 15
    // flags: 1 = en passant, 2 = castle
    private fun packMove(from: Int, to: Int, promo: Int = 0, flags: Int = 0): Int =
        (from and 63) or ((to and 63) shl 6) or ((promo and 7) shl 12) or ((flags and 7) shl 15)

    private fun moveFrom(m: Int): Int = m and 63
    private fun moveTo(m: Int): Int = (m ushr 6) and 63
    private fun movePromo(m: Int): Int = (m ushr 12) and 7
    private fun moveFlags(m: Int): Int = (m ushr 15) and 7

    fun sqName(sq: Int): String {
        val file = sq and 7
        val rank = 8 - (sq ushr 3)
        return "${'a' + file}$rank"
    }

    fun parseSq(s: String): Int {
        if (s.length < 2) return -1
        val file = s[0].lowercaseChar() - 'a'
        val rank = s[1] - '0'
        if (file !in 0..7 || rank !in 1..8) return -1
        return (8 - rank) * 8 + file
    }

    fun moveToUci(m: Int): String {
        val base = sqName(moveFrom(m)) + sqName(moveTo(m))
        return when (movePromo(m)) {
            QUEEN -> base + "q"
            ROOK -> base + "r"
            BISHOP -> base + "b"
            KNIGHT -> base + "n"
            else -> base
        }
    }

    class Board {
        val squares = IntArray(64)
        var turn = 1 // 1 = White, -1 = Black
        var castle = 0 // 1=WK, 2=WQ, 4=BK, 8=BQ
        var epSq = -1
        var halfMove = 0
        var hash = 0L

        fun copy(): Board {
            val b = Board()
            System.arraycopy(squares, 0, b.squares, 0, 64)
            b.turn = turn
            b.castle = castle
            b.epSq = epSq
            b.halfMove = halfMove
            b.hash = hash
            return b
        }

        private fun pieceZIdx(p: Int): Int = if (p > 0) p - 1 else (6 + (-p) - 1)

        fun computeHash(): Long {
            var h = 0L
            for (sq in 0 until 64) {
                val p = squares[sq]
                if (p != 0) h = h xor ZOBRIST_PIECE[pieceZIdx(p)][sq]
            }
            if (turn == -1) h = h xor ZOBRIST_SIDE
            h = h xor ZOBRIST_CASTLE[castle and 15]
            if (epSq in 0..63) h = h xor ZOBRIST_EP[epSq and 7]
            hash = h
            return h
        }

        fun bookKey(): String {
            val sb = StringBuilder()
            for (r in 0 until 8) {
                var empty = 0
                for (f in 0 until 8) {
                    val p = squares[r * 8 + f]
                    if (p == 0) empty++ else {
                        if (empty > 0) { sb.append(empty); empty = 0 }
                        val ch = when (abs(p)) {
                            PAWN -> 'P'; KNIGHT -> 'N'; BISHOP -> 'B'; ROOK -> 'R'; QUEEN -> 'Q'; KING -> 'K'; else -> '?'
                        }
                        sb.append(if (p > 0) ch else ch.lowercaseChar())
                    }
                }
                if (empty > 0) sb.append(empty)
                if (r < 7) sb.append('/')
            }
            sb.append(if (turn == 1) " w " else " b ")
            val cs = buildString {
                if (castle and 1 != 0) append('K')
                if (castle and 2 != 0) append('Q')
                if (castle and 4 != 0) append('k')
                if (castle and 8 != 0) append('q')
            }.ifEmpty { "-" }
            sb.append(cs)
            return sb.toString()
        }

        fun findKing(side: Int): Int {
            val target = side * KING
            for (sq in 0 until 64) if (squares[sq] == target) return sq
            return -1
        }

        fun isSquareAttacked(sq: Int, bySide: Int): Boolean {
            val r = sq ushr 3
            val f = sq and 7
            // Pawn attacks
            val pDir = if (bySide == 1) 1 else -1
            val pr = r + pDir
            if (pr in 0..7) {
                if (f - 1 >= 0 && squares[pr * 8 + (f - 1)] == bySide * PAWN) return true
                if (f + 1 <= 7 && squares[pr * 8 + (f + 1)] == bySide * PAWN) return true
            }
            // Knight attacks
            val kD = KNIGHT_OFFSETS
            for (i in 0 until 8) {
                val nr = r + kD[i * 2]
                val nf = f + kD[i * 2 + 1]
                if (nr in 0..7 && nf in 0..7 && squares[nr * 8 + nf] == bySide * KNIGHT) return true
            }
            // King attacks
            for (dr in -1..1) for (df in -1..1) {
                if (dr == 0 && df == 0) continue
                val nr = r + dr; val nf = f + df
                if (nr in 0..7 && nf in 0..7 && squares[nr * 8 + nf] == bySide * KING) return true
            }
            // Orthogonal sliders (Rook/Queen)
            for (d in ORTHO_DIRS) {
                var nr = r + d[0]; var nf = f + d[1]
                while (nr in 0..7 && nf in 0..7) {
                    val p = squares[nr * 8 + nf]
                    if (p != 0) {
                        if (p == bySide * ROOK || p == bySide * QUEEN) return true
                        break
                    }
                    nr += d[0]; nf += d[1]
                }
            }
            // Diagonal sliders (Bishop/Queen)
            for (d in DIAG_DIRS) {
                var nr = r + d[0]; var nf = f + d[1]
                while (nr in 0..7 && nf in 0..7) {
                    val p = squares[nr * 8 + nf]
                    if (p != 0) {
                        if (p == bySide * BISHOP || p == bySide * QUEEN) return true
                        break
                    }
                    nr += d[0]; nf += d[1]
                }
            }
            return false
        }

        fun inCheck(side: Int): Boolean {
            val ksq = findKing(side)
            return ksq < 0 || isSquareAttacked(ksq, -side)
        }

        fun attackersOf(sq: Int, bySide: Int): List<Int> {
            val out = mutableListOf<Int>()
            val r = sq ushr 3
            val f = sq and 7
            val pDir = if (bySide == 1) 1 else -1
            val pr = r + pDir
            if (pr in 0..7) {
                if (f - 1 >= 0 && squares[pr * 8 + (f - 1)] == bySide * PAWN) out.add(pr * 8 + (f - 1))
                if (f + 1 <= 7 && squares[pr * 8 + (f + 1)] == bySide * PAWN) out.add(pr * 8 + (f + 1))
            }
            for (i in 0 until 8) {
                val nr = r + KNIGHT_OFFSETS[i * 2]
                val nf = f + KNIGHT_OFFSETS[i * 2 + 1]
                if (nr in 0..7 && nf in 0..7 && squares[nr * 8 + nf] == bySide * KNIGHT) out.add(nr * 8 + nf)
            }
            for (dr in -1..1) for (df in -1..1) {
                if (dr == 0 && df == 0) continue
                val nr = r + dr; val nf = f + df
                if (nr in 0..7 && nf in 0..7 && squares[nr * 8 + nf] == bySide * KING) out.add(nr * 8 + nf)
            }
            for (d in ORTHO_DIRS) {
                var nr = r + d[0]; var nf = f + d[1]
                while (nr in 0..7 && nf in 0..7) {
                    val p = squares[nr * 8 + nf]
                    if (p != 0) {
                        if (p == bySide * ROOK || p == bySide * QUEEN) out.add(nr * 8 + nf)
                        break
                    }
                    nr += d[0]; nf += d[1]
                }
            }
            for (d in DIAG_DIRS) {
                var nr = r + d[0]; var nf = f + d[1]
                while (nr in 0..7 && nf in 0..7) {
                    val p = squares[nr * 8 + nf]
                    if (p != 0) {
                        if (p == bySide * BISHOP || p == bySide * QUEEN) out.add(nr * 8 + nf)
                        break
                    }
                    nr += d[0]; nf += d[1]
                }
            }
            return out
        }

        data class Undo(
            val captured: Int,
            val prevCastle: Int,
            val prevEp: Int,
            val prevHalf: Int,
            val prevHash: Long
        )

        fun makeMove(m: Int): Undo {
            val from = moveFrom(m)
            val to = moveTo(m)
            val promo = movePromo(m)
            val flags = moveFlags(m)
            val moving = squares[from]
            val captured = if (flags == 1) squares[if (turn == 1) to + 8 else to - 8] else squares[to]
            val undo = Undo(captured, castle, epSq, halfMove, hash)

            // Incremental Zobrist update
            if (epSq in 0..63) hash = hash xor ZOBRIST_EP[epSq and 7]
            hash = hash xor ZOBRIST_CASTLE[castle and 15]
            hash = hash xor ZOBRIST_PIECE[pieceZIdx(moving)][from]
            if (flags == 1) {
                val capSq = if (turn == 1) to + 8 else to - 8
                hash = hash xor ZOBRIST_PIECE[pieceZIdx(captured)][capSq]
                squares[capSq] = 0
            } else if (captured != 0) {
                hash = hash xor ZOBRIST_PIECE[pieceZIdx(captured)][to]
            }

            val placed = if (promo != 0) turn * promo else moving
            squares[to] = placed
            squares[from] = 0
            hash = hash xor ZOBRIST_PIECE[pieceZIdx(placed)][to]

            if (flags == 2) {
                when (to) {
                    62 -> { // White O-O
                        val rPiece = squares[63]; squares[63] = 0; squares[61] = rPiece
                        hash = hash xor ZOBRIST_PIECE[pieceZIdx(rPiece)][63] xor ZOBRIST_PIECE[pieceZIdx(rPiece)][61]
                    }
                    58 -> { // White O-O-O
                        val rPiece = squares[56]; squares[56] = 0; squares[59] = rPiece
                        hash = hash xor ZOBRIST_PIECE[pieceZIdx(rPiece)][56] xor ZOBRIST_PIECE[pieceZIdx(rPiece)][59]
                    }
                    6 -> { // Black O-O
                        val rPiece = squares[7]; squares[7] = 0; squares[5] = rPiece
                        hash = hash xor ZOBRIST_PIECE[pieceZIdx(rPiece)][7] xor ZOBRIST_PIECE[pieceZIdx(rPiece)][5]
                    }
                    2 -> { // Black O-O-O
                        val rPiece = squares[0]; squares[0] = 0; squares[3] = rPiece
                        hash = hash xor ZOBRIST_PIECE[pieceZIdx(rPiece)][0] xor ZOBRIST_PIECE[pieceZIdx(rPiece)][3]
                    }
                }
            }

            // Update castling rights
            if (from == 60 || to == 60) castle = castle and 3.inv()
            if (from == 4 || to == 4) castle = castle and 12.inv()
            if (from == 63 || to == 63) castle = castle and 1.inv()
            if (from == 56 || to == 56) castle = castle and 2.inv()
            if (from == 7 || to == 7) castle = castle and 4.inv()
            if (from == 0 || to == 0) castle = castle and 8.inv()

            epSq = if (abs(moving) == PAWN && abs(to - from) == 16) (from + to) / 2 else -1
            halfMove = if (abs(moving) == PAWN || captured != 0) 0 else halfMove + 1
            turn = -turn
            hash = hash xor ZOBRIST_CASTLE[castle and 15]
            if (epSq in 0..63) hash = hash xor ZOBRIST_EP[epSq and 7]
            hash = hash xor ZOBRIST_SIDE
            return undo
        }

        fun unmakeMove(m: Int, u: Undo) {
            val from = moveFrom(m)
            val to = moveTo(m)
            val promo = movePromo(m)
            val flags = moveFlags(m)
            turn = -turn
            val moved = if (promo != 0) turn * PAWN else squares[to]
            squares[from] = moved
            if (flags == 1) {
                squares[to] = 0
                squares[if (turn == 1) to + 8 else to - 8] = u.captured
            } else {
                squares[to] = u.captured
            }
            if (flags == 2) {
                when (to) {
                    62 -> { squares[63] = squares[61]; squares[61] = 0 }
                    58 -> { squares[56] = squares[59]; squares[59] = 0 }
                    6 -> { squares[7] = squares[5]; squares[5] = 0 }
                    2 -> { squares[0] = squares[3]; squares[3] = 0 }
                }
            }
            castle = u.prevCastle
            epSq = u.prevEp
            halfMove = u.prevHalf
            hash = u.prevHash
        }

        fun generateLegalMoves(capturesOnly: Boolean = false): IntArray {
            val buf = IntArray(220)
            var count = 0
            val side = turn
            for (sq in 0 until 64) {
                val p = squares[sq]
                if (p == 0 || (side == 1 && p < 0) || (side == -1 && p > 0)) continue
                val type = abs(p)
                val r = sq ushr 3
                val f = sq and 7
                when (type) {
                    PAWN -> {
                        val dir = if (side == 1) -1 else 1
                        val startRank = if (side == 1) 6 else 1
                        val promoRank = if (side == 1) 0 else 7
                        val nr = r + dir
                        if (nr in 0..7) {
                            // Push
                            val one = nr * 8 + f
                            if (squares[one] == 0) {
                                if (nr == promoRank) {
                                    buf[count++] = packMove(sq, one, QUEEN)
                                    if (!capturesOnly) {
                                        buf[count++] = packMove(sq, one, ROOK)
                                        buf[count++] = packMove(sq, one, BISHOP)
                                        buf[count++] = packMove(sq, one, KNIGHT)
                                    }
                                } else if (!capturesOnly) {
                                    buf[count++] = packMove(sq, one)
                                    if (r == startRank) {
                                        val two = (r + dir * 2) * 8 + f
                                        if (squares[two] == 0) buf[count++] = packMove(sq, two)
                                    }
                                }
                            }
                            // Captures
                            for (df in intArrayOf(-1, 1)) {
                                val nf = f + df
                                if (nf !in 0..7) continue
                                val capSq = nr * 8 + nf
                                val target = squares[capSq]
                                if (target != 0 && (target * side) < 0) {
                                    if (nr == promoRank) {
                                        buf[count++] = packMove(sq, capSq, QUEEN)
                                        buf[count++] = packMove(sq, capSq, ROOK)
                                        buf[count++] = packMove(sq, capSq, BISHOP)
                                        buf[count++] = packMove(sq, capSq, KNIGHT)
                                    } else {
                                        buf[count++] = packMove(sq, capSq)
                                    }
                                } else if (capSq == epSq) {
                                    buf[count++] = packMove(sq, capSq, 0, 1)
                                }
                            }
                        }
                    }
                    KNIGHT -> {
                        for (i in 0 until 8) {
                            val nr = r + KNIGHT_OFFSETS[i * 2]
                            val nf = f + KNIGHT_OFFSETS[i * 2 + 1]
                            if (nr !in 0..7 || nf !in 0..7) continue
                            val to = nr * 8 + nf
                            val t = squares[to]
                            if (t == 0 && !capturesOnly) buf[count++] = packMove(sq, to)
                            else if (t != 0 && (t * side) < 0) buf[count++] = packMove(sq, to)
                        }
                    }
                    BISHOP, ROOK, QUEEN -> {
                        val dirs = when (type) {
                            BISHOP -> DIAG_DIRS
                            ROOK -> ORTHO_DIRS
                            else -> ALL_DIRS
                        }
                        for (d in dirs) {
                            var nr = r + d[0]; var nf = f + d[1]
                            while (nr in 0..7 && nf in 0..7) {
                                val to = nr * 8 + nf
                                val t = squares[to]
                                if (t == 0) {
                                    if (!capturesOnly) buf[count++] = packMove(sq, to)
                                } else {
                                    if ((t * side) < 0) buf[count++] = packMove(sq, to)
                                    break
                                }
                                nr += d[0]; nf += d[1]
                            }
                        }
                    }
                    KING -> {
                        for (dr in -1..1) for (df in -1..1) {
                            if (dr == 0 && df == 0) continue
                            val nr = r + dr; val nf = f + df
                            if (nr !in 0..7 || nf !in 0..7) continue
                            val to = nr * 8 + nf
                            val t = squares[to]
                            if (t == 0 && !capturesOnly) buf[count++] = packMove(sq, to)
                            else if (t != 0 && (t * side) < 0) buf[count++] = packMove(sq, to)
                        }
                        if (!capturesOnly && !inCheck(side)) {
                            if (side == 1) {
                                if ((castle and 1 != 0) && squares[61] == 0 && squares[62] == 0 &&
                                    !isSquareAttacked(61, -1) && !isSquareAttacked(62, -1)
                                ) buf[count++] = packMove(60, 62, 0, 2)
                                if ((castle and 2 != 0) && squares[59] == 0 && squares[58] == 0 && squares[57] == 0 &&
                                    !isSquareAttacked(59, -1) && !isSquareAttacked(58, -1)
                                ) buf[count++] = packMove(60, 58, 0, 2)
                            } else {
                                if ((castle and 4 != 0) && squares[5] == 0 && squares[6] == 0 &&
                                    !isSquareAttacked(5, 1) && !isSquareAttacked(6, 1)
                                ) buf[count++] = packMove(4, 6, 0, 2)
                                if ((castle and 8 != 0) && squares[3] == 0 && squares[2] == 0 && squares[1] == 0 &&
                                    !isSquareAttacked(3, 1) && !isSquareAttacked(2, 1)
                                ) buf[count++] = packMove(4, 2, 0, 2)
                            }
                        }
                    }
                }
            }
            // Filter strictly legal moves (own king not left in check)
            val legal = IntArray(count)
            var lc = 0
            for (i in 0 until count) {
                val m = buf[i]
                val u = makeMove(m)
                val ok = !inCheck(side)
                unmakeMove(m, u)
                if (ok) legal[lc++] = m
            }
            return legal.copyOf(lc)
        }

        fun evaluate(): Int {
            var score = 0
            var nonPawnMat = 0
            var wB = 0; var bB = 0
            for (sq in 0 until 64) {
                val p = squares[sq]
                if (p == 0) continue
                val t = abs(p)
                if (t in KNIGHT..QUEEN) nonPawnMat += MATERIAL[t]
                if (p == BISHOP) wB++
                if (p == -BISHOP) bB++
            }
            val endgame = nonPawnMat <= 2600
            for (sq in 0 until 64) {
                val p = squares[sq]
                if (p == 0) continue
                val t = abs(p)
                val idx = if (p > 0) sq else ((7 - (sq ushr 3)) * 8 + (sq and 7))
                val pst = when (t) {
                    PAWN -> PST_PAWN[idx]
                    KNIGHT -> PST_KNIGHT[idx]
                    BISHOP -> PST_BISHOP[idx]
                    ROOK -> PST_ROOK[idx]
                    QUEEN -> PST_QUEEN[idx]
                    KING -> if (endgame) PST_KING_END[idx] else PST_KING_MID[idx]
                    else -> 0
                }
                val v = MATERIAL[t] + pst
                if (p > 0) score += v else score -= v
            }
            if (wB >= 2) score += 28
            if (bB >= 2) score -= 28
            return if (turn == 1) score else -score
        }

        fun isInsufficientMaterial(): Boolean {
            var minors = 0
            for (sq in 0 until 64) {
                val t = abs(squares[sq])
                if (t == PAWN || t == ROOK || t == QUEEN) return false
                if (t == KNIGHT || t == BISHOP) minors++
            }
            return minors <= 1
        }
    }

    private val KNIGHT_OFFSETS = intArrayOf(-2,-1, -2,1, -1,-2, -1,2, 1,-2, 1,2, 2,-1, 2,1)
    private val ORTHO_DIRS = arrayOf(intArrayOf(-1,0), intArrayOf(1,0), intArrayOf(0,-1), intArrayOf(0,1))
    private val DIAG_DIRS = arrayOf(intArrayOf(-1,-1), intArrayOf(-1,1), intArrayOf(1,-1), intArrayOf(1,1))
    private val ALL_DIRS = ORTHO_DIRS + DIAG_DIRS

    fun validateFen(fen: String): FenValidation {
        val parts = fen.trim().split(Regex("\\s+"))
        if (parts.size < 2) return FenValidation(false, "Incomplete FEN")
        val ranks = parts[0].split("/")
        if (ranks.size != 8) return FenValidation(false, "FEN must have 8 ranks")
        var wK = 0; var bK = 0
        for (rIdx in 0 until 8) {
            var cols = 0
            for (ch in ranks[rIdx]) {
                when {
                    ch in '1'..'8' -> cols += (ch - '0')
                    ch in "pnbrqkPNBRQK" -> {
                        cols++
                        if (ch == 'K') wK++
                        if (ch == 'k') bK++
                        if ((rIdx == 0 || rIdx == 7) && (ch == 'P' || ch == 'p')) {
                            return FenValidation(false, "Pawn on rank 1 or 8")
                        }
                    }
                    else -> return FenValidation(false, "Invalid FEN char: $ch")
                }
            }
            if (cols != 8) return FenValidation(false, "Rank ${8 - rIdx} has $cols squares")
        }
        if (wK != 1 || bK != 1) return FenValidation(false, "Must have exactly 1 White King & 1 Black King")
        val turnStr = parts[1]
        if (turnStr != "w" && turnStr != "b") return FenValidation(false, "Invalid turn: $turnStr")
        val b = parseFenUnsafe(parts) ?: return FenValidation(false, "Malformed FEN")
        if (b.inCheck(-b.turn)) return FenValidation(false, "Opponent king already in check")
        return FenValidation(true)
    }

    private fun parseFenUnsafe(parts: List<String>): Board? {
        return try {
            val b = Board()
            val ranks = parts[0].split("/")
            for (r in 0 until 8) {
                var f = 0
                for (ch in ranks[r]) {
                    if (ch in '1'..'8') f += (ch - '0')
                    else {
                        val p = when (ch.lowercaseChar()) {
                            'p' -> PAWN; 'n' -> KNIGHT; 'b' -> BISHOP; 'r' -> ROOK; 'q' -> QUEEN; 'k' -> KING; else -> 0
                        }
                        if (p == 0 || f > 7) return null
                        b.squares[r * 8 + f] = if (ch.isUpperCase()) p else -p
                        f++
                    }
                }
            }
            b.turn = if (parts[1] == "w") 1 else -1
            if (parts.size >= 3) {
                val c = parts[2]
                if (c.contains('K')) b.castle = b.castle or 1
                if (c.contains('Q')) b.castle = b.castle or 2
                if (c.contains('k')) b.castle = b.castle or 4
                if (c.contains('q')) b.castle = b.castle or 8
            }
            if (parts.size >= 4 && parts[3] != "-") b.epSq = parseSq(parts[3])
            if (parts.size >= 5) b.halfMove = parts[4].toIntOrNull() ?: 0
            b.computeHash()
            b
        } catch (_: Exception) {
            null
        }
    }

    fun parseFen(fen: String): Board? {
        if (!validateFen(fen).valid) return null
        return parseFenUnsafe(fen.trim().split(Regex("\\s+")))
    }

    // Bounded fixed-size Transposition Table (64K entries)
    private class TT {
        val keys = LongArray(TT_SIZE)
        val depths = IntArray(TT_SIZE)
        val scores = IntArray(TT_SIZE)
        val flags = ByteArray(TT_SIZE)
        val moves = IntArray(TT_SIZE)

        fun probe(key: Long): Int {
            val idx = (key and TT_MASK.toLong()).toInt()
            return if (keys[idx] == key) idx else -1
        }

        fun store(key: Long, depth: Int, score: Int, flag: Int, move: Int) {
            val idx = (key and TT_MASK.toLong()).toInt()
            if (keys[idx] != key || depth >= depths[idx] || flag == TT_EXACT) {
                keys[idx] = key
                depths[idx] = depth
                scores[idx] = score
                flags[idx] = flag.toByte()
                moves[idx] = move
            }
        }
    }

    private class SearchCtx(val deadlineNs: Long) {
        val tt = TT()
        val killers = Array(MAX_PLY) { IntArray(2) }
        val history = Array(2) { Array(64) { IntArray(64) } }
        var nodes = 0L
        @Volatile var aborted = false

        fun checkTime() {
            if ((nodes and 511L) == 0L && System.nanoTime() >= deadlineNs) {
                aborted = true
            }
        }
    }

    private fun scoreMoves(b: Board, moves: IntArray, ttMove: Int, ply: Int, ctx: SearchCtx): IntArray {
        val scores = IntArray(moves.size)
        val sideIdx = if (b.turn == 1) 0 else 1
        for (i in moves.indices) {
            val m = moves[i]
            if (m == ttMove) {
                scores[i] = 1_000_000
                continue
            }
            val to = moveTo(m)
            val from = moveFrom(m)
            val cap = if (moveFlags(m) == 1) PAWN else abs(b.squares[to])
            val atk = abs(b.squares[from])
            val promo = movePromo(m)
            scores[i] = when {
                cap != 0 -> 100_000 + MATERIAL[cap] * 10 - atk
                promo != 0 -> 90_000 + MATERIAL[promo]
                ply < MAX_PLY && ctx.killers[ply][0] == m -> 80_000
                ply < MAX_PLY && ctx.killers[ply][1] == m -> 70_000
                else -> ctx.history[sideIdx][from][to]
            }
        }
        return scores
    }

    private fun pickNextMove(moves: IntArray, scores: IntArray, startIdx: Int) {
        var best = startIdx
        var bestScore = scores[startIdx]
        for (i in startIdx + 1 until moves.size) {
            if (scores[i] > bestScore) {
                bestScore = scores[i]
                best = i
            }
        }
        if (best != startIdx) {
            val tm = moves[startIdx]; moves[startIdx] = moves[best]; moves[best] = tm
            val ts = scores[startIdx]; scores[startIdx] = scores[best]; scores[best] = ts
        }
    }

    private fun quiesce(b: Board, alphaInit: Int, beta: Int, ply: Int, ctx: SearchCtx): Int {
        ctx.nodes++
        ctx.checkTime()
        if (ctx.aborted) return 0
        var alpha = alphaInit
        val standPat = b.evaluate()
        if (standPat >= beta) return beta
        if (alpha < standPat) alpha = standPat
        if (ply >= MAX_PLY - 1) return standPat

        val caps = b.generateLegalMoves(capturesOnly = true)
        val sc = scoreMoves(b, caps, 0, ply, ctx)
        for (i in caps.indices) {
            pickNextMove(caps, sc, i)
            val m = caps[i]
            val u = b.makeMove(m)
            val score = -quiesce(b, -beta, -alpha, ply + 1, ctx)
            b.unmakeMove(m, u)
            if (ctx.aborted) return 0
            if (score >= beta) return beta
            if (score > alpha) alpha = score
        }
        return alpha
    }

    private fun negamax(b: Board, depth: Int, alphaInit: Int, beta: Int, ply: Int, ctx: SearchCtx): Int {
        ctx.nodes++
        ctx.checkTime()
        if (ctx.aborted) return 0
        if (b.halfMove >= 100 || b.isInsufficientMaterial()) return 0
        if (depth <= 0) return quiesce(b, alphaInit, beta, ply, ctx)

        val origAlpha = alphaInit
        var alpha = alphaInit
        val ttIdx = ctx.tt.probe(b.hash)
        var ttMove = 0
        if (ttIdx >= 0) {
            ttMove = ctx.tt.moves[ttIdx]
            if (ctx.tt.depths[ttIdx] >= depth && ply > 0) {
                val ttScore = ctx.tt.scores[ttIdx]
                when (ctx.tt.flags[ttIdx].toInt()) {
                    TT_EXACT -> return ttScore
                    TT_LOWER -> if (ttScore > alpha) alpha = ttScore
                    TT_UPPER -> if (ttScore < beta) { if (ttScore <= alpha) return ttScore }
                }
                if (alpha >= beta) return ttScore
            }
        }

        val moves = b.generateLegalMoves(false)
        if (moves.isEmpty()) {
            return if (b.inCheck(b.turn)) -(MATE_SCORE - ply) else 0
        }

        val sc = scoreMoves(b, moves, ttMove, ply, ctx)
        var bestScore = -INF
        var bestMove = moves[0]
        val sideIdx = if (b.turn == 1) 0 else 1

        for (i in moves.indices) {
            pickNextMove(moves, sc, i)
            val m = moves[i]
            val isCap = b.squares[moveTo(m)] != 0 || moveFlags(m) == 1
            val u = b.makeMove(m)
            val score = -negamax(b, depth - 1, -beta, -alpha, ply + 1, ctx)
            b.unmakeMove(m, u)
            if (ctx.aborted) return 0
            if (score > bestScore) {
                bestScore = score
                bestMove = m
            }
            if (score > alpha) alpha = score
            if (alpha >= beta) {
                if (!isCap && ply < MAX_PLY) {
                    if (ctx.killers[ply][0] != m) {
                        ctx.killers[ply][1] = ctx.killers[ply][0]
                        ctx.killers[ply][0] = m
                    }
                    ctx.history[sideIdx][moveFrom(m)][moveTo(m)] += depth * depth
                }
                break
            }
        }

        val flag = when {
            bestScore <= origAlpha -> TT_UPPER
            bestScore >= beta -> TT_LOWER
            else -> TT_EXACT
        }
        ctx.tt.store(b.hash, depth, bestScore, flag, bestMove)
        return bestScore
    }

    fun detectHangingThreats(b: Board, side: Int = b.turn): List<ThreatInfo> {
        val threats = mutableListOf<ThreatInfo>()
        for (sq in 0 until 64) {
            val p = b.squares[sq]
            if (p == 0 || (side == 1 && p < 0) || (side == -1 && p > 0)) continue
            val pType = abs(p)
            if (pType == KING) continue
            val attackers = b.attackersOf(sq, -side)
            if (attackers.isEmpty()) continue
            val defenders = b.attackersOf(sq, side)
            val minAtkVal = attackers.minOf { MATERIAL[abs(b.squares[it])].takeIf { v -> v > 0 } ?: 1000 }
            val myVal = MATERIAL[pType]
            if (defenders.isEmpty() || minAtkVal < myVal) {
                val sqStr = sqName(sq)
                val atkStr = sqName(attackers.first())
                val pName = PIECE_NAMES[pType]
                val msg = if (defenders.isEmpty()) "⚠️ Threat on $sqStr (undefended $pName)"
                else "⚠️ Threat on $sqStr ($pName attacked by lower piece)"
                threats.add(ThreatInfo(sqStr, pName, atkStr, msg))
            }
        }
        return threats.sortedByDescending {
            when (it.piece) {
                "Queen" -> 5; "Rook" -> 4; "Bishop" -> 3; "Knight" -> 2; else -> 1
            }
        }.take(3)
    }

    private fun isBackRankMateThreat(bAfter: Board, moverSide: Int): Boolean {
        val oppSide = -moverSide
        val oppKingSq = bAfter.findKing(oppSide)
        if (oppKingSq < 0) return false
        val oppBackRank = if (oppSide == 1) 7 else 0
        if ((oppKingSq ushr 3) != oppBackRank) return false
        // Check if opp king is trapped behind own pawns/pieces on next rank
        val shieldRank = if (oppSide == 1) 6 else 1
        val kf = oppKingSq and 7
        var trapped = true
        for (df in -1..1) {
            val nf = kf + df
            if (nf !in 0..7) continue
            val sq = shieldRank * 8 + nf
            if (bAfter.squares[sq] == 0 && !bAfter.isSquareAttacked(sq, moverSide)) {
                trapped = false; break
            }
        }
        if (!trapped) return false
        // Check if mover already gives check along back rank or has Rook/Queen threatening it
        if (bAfter.inCheck(oppSide)) {
            val replies = bAfter.generateLegalMoves(false)
            if (replies.isEmpty()) return true
        }
        for (f in 0 until 8) {
            val sq = oppBackRank * 8 + f
            if (bAfter.squares[sq] == 0) {
                val atks = bAfter.attackersOf(sq, moverSide)
                if (atks.any { abs(bAfter.squares[it]) == ROOK || abs(bAfter.squares[it]) == QUEEN }) {
                    return true
                }
            }
        }
        return false
    }

    private fun detectSkewerOrPin(bAfter: Board, moverSide: Int, movedTo: Int): String? {
        val p = abs(bAfter.squares[movedTo])
        if (p != BISHOP && p != ROOK && p != QUEEN) return null
        val dirs = when (p) {
            BISHOP -> DIAG_DIRS
            ROOK -> ORTHO_DIRS
            else -> ALL_DIRS
        }
        val r = movedTo ushr 3
        val f = movedTo and 7
        val oppSide = -moverSide
        for (d in dirs) {
            var nr = r + d[0]; var nf = f + d[1]
            var firstSq = -1; var firstType = 0
            while (nr in 0..7 && nf in 0..7) {
                val sq = nr * 8 + nf
                val pc = bAfter.squares[sq]
                if (pc != 0) {
                    if (pc * oppSide > 0) {
                        if (firstSq == -1) {
                            firstSq = sq; firstType = abs(pc)
                        } else {
                            val secondType = abs(pc)
                            val firstVal = if (firstType == KING) 10_000 else MATERIAL[firstType]
                            val secondVal = if (secondType == KING) 10_000 else MATERIAL[secondType]
                            if (secondType == KING || secondVal > firstVal) return "Pin"
                            if (firstVal > secondVal && secondType != PAWN) return "Skewer"
                            break
                        }
                    } else break
                }
                nr += d[0]; nf += d[1]
            }
        }
        return null
    }

    fun detectTacticTag(bBefore: Board, m: Int, scoreCp: Int, mateIn: Int?): Pair<String, String> {
        if (mateIn != null && mateIn > 0) {
            return "Mate in $mateIn" to "Mate in $mateIn! Zabardast attack!"
        }
        val moverSide = bBefore.turn
        val oppSide = -moverSide
        val from = moveFrom(m)
        val to = moveTo(m)
        val movingType = abs(bBefore.squares[from])
        val capturedType = if (moveFlags(m) == 1) PAWN else abs(bBefore.squares[to])

        val bAfter = bBefore.copy()
        bAfter.makeMove(m)

        // Back-rank mate threat
        if (isBackRankMateThreat(bAfter, moverSide)) {
            return "Back-rank mate threat" to "Back-rank par mate ka khatra banao!"
        }

        // Free piece capture
        if (capturedType >= KNIGHT && bAfter.attackersOf(to, oppSide).isEmpty()) {
            return "Free piece" to "Muft ka ${PIECE_NAMES[capturedType]} mil raha hai!"
        }

        // Fork (attacking 2+ valuable targets: King or >= Knight/Rook/Queen)
        var valuableTargets = 0
        for (sq in 0 until 64) {
            val pc = bAfter.squares[sq]
            if (pc == 0 || pc * oppSide <= 0) continue
            val t = abs(pc)
            if (t == KING || t >= KNIGHT) {
                if (to in bAfter.attackersOf(sq, moverSide)) {
                    val undef = bAfter.attackersOf(sq, oppSide).isEmpty()
                    if (t == KING || t > movingType || undef) valuableTargets++
                }
            }
        }
        if (valuableTargets >= 2) {
            return "Fork" to "Ek chal se double attack (Fork)!"
        }

        // Pin / Skewer by moved slider
        detectSkewerOrPin(bAfter, moverSide, to)?.let { tag ->
            return if (tag == "Pin") "Pin" to "Opponent ka piece Pin ho gaya!"
            else "Skewer" to "Skewer! Aage wale piece ke peeche bada target hai!"
        }

        // Discovered attack (opponent king or queen newly attacked by another friendly piece)
        val oppKingSq = bAfter.findKing(oppSide)
        if (oppKingSq >= 0) {
            val beforeAtks = bBefore.attackersOf(oppKingSq, moverSide)
            val afterAtks = bAfter.attackersOf(oppKingSq, moverSide)
            if (afterAtks.any { it != to && it !in beforeAtks }) {
                return "Discovered attack" to "Discovered check/attack open hua!"
            }
        }
        if (capturedType != 0) {
            return "Capture" to "Accha exchange / material gain (${PIECE_NAMES[capturedType]})."
        }

        // Opening principles: center control / development
        val toFile = to and 7; val toRank = to ushr 3
        val center = (toFile in 3..4 && toRank in 3..4)
        if (movingType == PAWN && center) return "Center control" to "Center par strong control lo."
        val startRank = if (moverSide == 1) 7 else 0
        if ((movingType == KNIGHT || movingType == BISHOP) && (from ushr 3) == startRank) {
            return "Development" to "Piece ko active square par develop karo."
        }
        if (moveFlags(m) == 2) return "Development" to "King safe — castling best hai."
        return if (scoreCp >= 150) "Attack" to "Strong positional pressure!"
        else "Solid" to "Safe aur balanced chal."
    }

    fun analyzeFen(fen: String, maxMillis: Long = 300L, topN: Int = 3): AnalysisResult {
        val t0 = System.nanoTime()
        val valRes = validateFen(fen)
        if (!valRes.valid) return AnalysisResult(valid = false, error = valRes.error)
        val b = parseFenUnsafe(fen.trim().split(Regex("\\s+")))
            ?: return AnalysisResult(valid = false, error = "FEN parse error")
        val sideStr = if (b.turn == 1) "w" else "b"
        val threats = detectHangingThreats(b, b.turn)
        val legalMoves = b.generateLegalMoves(false)
        if (legalMoves.isEmpty()) {
            val isMate = b.inCheck(b.turn)
            return AnalysisResult(
                valid = true,
                sideToMove = sideStr,
                evalCp = if (isMate) -MATE_SCORE else 0,
                mateIn = if (isMate) 0 else null,
                elapsedMs = (System.nanoTime() - t0) / 1_000_000L,
                threats = threats
            )
        }

        // 1) Instant 0ms Opening Book hit
        val bk = b.bookKey()
        OPENING_BOOK[bk]?.let { entry ->
            val uciMap = legalMoves.associateBy { moveToUci(it) }
            val hits = entry.moves.mapNotNull { (u, note) ->
                uciMap[u]?.let { m ->
                    val tag = if (note.contains("Center")) "Center control" else "Development"
                    CandidateMove(u, 25, null, tag, "${entry.name}: $note")
                }
            }.take(topN)
            if (hits.isNotEmpty()) {
                return AnalysisResult(
                    valid = true,
                    sideToMove = sideStr,
                    fromBook = true,
                    openingName = entry.name,
                    depth = 0,
                    nodes = 0,
                    elapsedMs = (System.nanoTime() - t0) / 1_000_000L,
                    evalCp = 25,
                    topMoves = hits,
                    threats = threats
                )
            }
        }

        // 2) Iterative Deepening capped strictly at maxMillis
        val deadlineNs = t0 + maxMillis.coerceIn(50L, 1500L) * 1_000_000L
        val ctx = SearchCtx(deadlineNs)
        var completedDepth = 0
        var lastRanked = legalMoves.map { it to 0 }

        for (depth in 1..6) {
            if (System.nanoTime() >= deadlineNs && completedDepth > 0) break
            val scored = mutableListOf<Pair<Int, Int>>()
            var abortedHere = false
            // Order root moves from previous iteration
            val orderedMoves = if (completedDepth > 0) lastRanked.map { it.first } else legalMoves.toList()
            for (m in orderedMoves) {
                val u = b.makeMove(m)
                val sc = -negamax(b, depth - 1, -INF, INF, 1, ctx)
                b.unmakeMove(m, u)
                if (ctx.aborted) {
                    abortedHere = true
                    break
                }
                scored.add(m to sc)
            }
            if (abortedHere) break
            scored.sortByDescending { it.second }
            lastRanked = scored
            completedDepth = depth
            if (abs(scored.first().second) > MATE_SCORE - 100) break
        }

        val candidates = lastRanked.take(topN).map { (m, sc) ->
            val mateIn = if (sc > MATE_SCORE - 1000) {
                val plies = MATE_SCORE - sc
                ((plies + 1) / 2).coerceAtLeast(1)
            } else null
            val (tag, note) = detectTacticTag(b, m, sc, mateIn)
            CandidateMove(moveToUci(m), sc, mateIn, tag, note)
        }
        val best = candidates.first()
        return AnalysisResult(
            valid = true,
            sideToMove = sideStr,
            depth = completedDepth,
            nodes = ctx.nodes,
            elapsedMs = (System.nanoTime() - t0) / 1_000_000L,
            evalCp = best.scoreCp,
            mateIn = best.mateIn,
            topMoves = candidates,
            threats = threats
        )
    }

    fun formatEval(evalCp: Int, mateIn: Int?): String {
        if (mateIn != null) return if (mateIn == 0) "Mate" else "M$mateIn"
        val pawns = evalCp / 100.0
        val sign = if (pawns > 0) "+" else ""
        return "$sign${String.format(java.util.Locale.US, "%.1f", pawns)}"
    }
}
