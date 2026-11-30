package off.kys.tictactoe

/*
 * =============================================================================
 *  Enterprise Tic-Tac-Toe Engine
 * -----------------------------------------------------------------------------
 *  A pure, immutable domain core + an async Minimax/Alpha-Beta AI engine,
 *  wired together with an event-driven controller exposing StateFlow /
 *  SharedFlow streams and a serializable DTO protocol layer.
 *
 *  Zero external dependencies beyond the Kotlin standard library and
 *  kotlinx.coroutines.
 * =============================================================================
 *
 *  Core Enhancements applied:
 *   1. Solved Terminal/Heuristic Score Overlap by increasing terminal base to 10000.
 *   2. Replaced Naive Heuristic with Advanced exponential threat analyzer and
 *      positional weights (center/corner).
 *   3. Integrated accurate Mate Distance recovery and normalized win probability sigmoid.
 *
 * =============================================================================
 */

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

// =============================================================================
// SECTION 1 — PURE DOMAIN CORE
// =============================================================================

/** A single cell's occupancy state. */
enum class CellState {
    X, O, EMPTY;

    fun isEmpty(): Boolean = this == EMPTY
}

/** The two players that can occupy the board. Sealed-free enum is sufficient
 *  since a player is a closed, data-less concept. */
enum class Player {
    X, O;

    /** The opposing player — used heavily by the AI engine and turn logic. */
    fun opponent(): Player = if (this == X) O else X

    fun toCellState(): CellState = if (this == X) CellState.X else CellState.O
}

/** A board coordinate. Row/Col are zero-indexed. */
typealias Coordinate = Pair<Int, Int>

/**
 * Outcome of evaluating a board. Sealed so consumers get exhaustive `when`.
 */
sealed class GameStatus {
    object NotStarted : GameStatus()
    object InProgress : GameStatus()
    data class Won(val winner: Player, val line: List<Coordinate>) : GameStatus()
    object Draw : GameStatus()

    val isTerminal: Boolean get() = this is Won || this is Draw
}

/**
 * Immutable NxN board. All mutation operations return a *new* Board instance;
 * the original is never modified, which makes the type trivially safe to
 * share across coroutines, undo stacks, and the AI search tree.
 */
class Board private constructor(
    val size: Int,
    private val cells: List<CellState>
) {
    init {
        require(size >= 3) { "Board size must be at least 3." }
        require(cells.size == size * size) { "Cell buffer does not match board size." }
    }

    /** Returns the mark occupying [row]/[col]. */
    fun get(row: Int, col: Int): CellState {
        require(row in 0 until size && col in 0 until size) { "Coordinate ($row,$col) out of bounds." }
        return cells[row * size + col]
    }

    fun get(coordinate: Coordinate): CellState = get(coordinate.first, coordinate.second)

    fun isCellEmpty(row: Int, col: Int): Boolean = get(row, col).isEmpty()

    fun isFull(): Boolean = cells.none { it.isEmpty() }

    /** All currently empty coordinates, in row-major order. */
    fun availableMoves(): List<Coordinate> =
        cells.withIndex()
            .filter { it.value.isEmpty() }
            .map { (idx, _) -> idx / size to idx % size }

    /**
     * Pure move application. Returns a new [Board] with [player]'s mark placed
     * at ([row], [col]). Throws [IllegalArgumentException] if the cell is
     * occupied or out of range — callers in the controller layer translate
     * this into an [EngineError.InvalidMove] event instead of letting it crash.
     */
    fun placeMark(row: Int, col: Int, player: Player): Board {
        require(row in 0 until size && col in 0 until size) { "Coordinate ($row,$col) out of bounds." }
        require(cells[row * size + col].isEmpty()) { "Cell ($row,$col) is already occupied." }
        val next = cells.toMutableList()
        next[row * size + col] = player.toCellState()
        return Board(size, next)
    }

    /**
     * Editor-mode mutation. Sets a cell to any state regardless of current contents.
     */
    fun setCell(row: Int, col: Int, state: CellState): Board {
        require(row in 0 until size && col in 0 until size) { "Coordinate ($row,$col) out of bounds." }
        val next = cells.toMutableList()
        next[row * size + col] = state
        return Board(size, next)
    }

    /** Compact, lossless serialization: row-major chars, '.' for empty. */
    fun serialize(): String = buildString {
        append(size)
        append(':')
        cells.forEach { cell ->
            append(
                when (cell) {
                    CellState.X -> 'X'
                    CellState.O -> 'O'
                    CellState.EMPTY -> '.'
                }
            )
        }
    }

    override fun toString(): String = buildString {
        for (r in 0 until size) {
            append((0 until size).joinToString(" | ") { c ->
                when (get(r, c)) {
                    CellState.X -> "X"
                    CellState.O -> "O"
                    CellState.EMPTY -> " "
                }
            })
            append('\n')
            if (r != size - 1) append("-".repeat(size * 4 - 1)).append('\n')
        }
    }

    companion object {
        /** Builds an empty board of the given [size] (defaults to classic 3x3). */
        fun empty(size: Int = 3): Board = Board(size, List(size * size) { CellState.EMPTY })

        /** Inverse of [serialize]. */
        fun deserialize(raw: String): Board {
            val (sizePart, cellsPart) = raw.split(':', limit = 2)
            val size = sizePart.toInt()
            require(cellsPart.length == size * size) { "Corrupt board payload." }
            val cells = cellsPart.map { c ->
                when (c) {
                    'X' -> CellState.X
                    'O' -> CellState.O
                    '.' -> CellState.EMPTY
                    else -> error("Unrecognized cell token '$c'.")
                }
            }
            return Board(size, cells)
        }
    }
}

/**
 * Pure functions for win/draw detection and line enumeration. Generalized to
 * NxN boards: a "win" is `size` consecutive marks along a row, column, or
 * either diagonal.
 */
object BoardEvaluator {

    /** All candidate winning lines for a board of the given [size]. */
    fun winningLines(size: Int): List<List<Coordinate>> {
        val lines = mutableListOf<List<Coordinate>>()
        for (r in 0 until size) lines += (0 until size).map { c -> r to c }
        for (c in 0 until size) lines += (0 until size).map { r -> r to c }
        lines += (0 until size).map { i -> i to i }
        lines += (0 until size).map { i -> i to (size - 1 - i) }
        return lines
    }

    /** Evaluates terminal/non-terminal status purely from board contents. */
    fun checkStatus(board: Board): GameStatus {
        for (line in winningLines(board.size)) {
            val marks = line.map { board.get(it) }
            val first = marks.first()
            if (first != CellState.EMPTY && marks.all { it == first }) {
                val winner = if (first == CellState.X) Player.X else Player.O
                return GameStatus.Won(winner, line)
            }
        }
        return if (board.isFull()) GameStatus.Draw else GameStatus.InProgress
    }
}

// =============================================================================
// SECTION 2 — AI ENGINE (Minimax + Alpha-Beta)
// =============================================================================

enum class DifficultyLevel { EASY, MEDIUM, HARD, UNBEATABLE, CUSTOM }

/**
 * Fine-grained configuration for a single player's AI behavior.
 *
 * @param maxDepth caps how many plies the search explores before falling back
 *   to [heuristicEval]. `Int.MAX_VALUE` (the default) means "search to the
 *   end of the game" — safe for tic-tac-toe's tiny state space.
 * @param randomnessFactor in `[0.0, 1.0]`. `0.0` = always plays an
 *   optimal move; `1.0` = ignores evaluation entirely and plays uniformly at
 *   random among legal moves. Values in between blend the two.
 * @param heuristicEval scores a non-terminal board from [Player]'s
 *   perspective when the search is depth-capped. Defaults to an advanced
 *   NxN threat analyzer if null.
 */
data class EngineConfig(
    val difficultyLevel: DifficultyLevel = DifficultyLevel.UNBEATABLE,
    val maxDepth: Int = Int.MAX_VALUE,
    val randomnessFactor: Double = 0.0,
    val heuristicEval: ((Board, Player) -> Int)? = null
) {
    init {
        require(randomnessFactor in 0.0..1.0) { "randomnessFactor must be within [0.0, 1.0]." }
        require(maxDepth >= 1) { "maxDepth must be at least 1." }
    }

    companion object {
        fun forDifficulty(level: DifficultyLevel): EngineConfig = when (level) {
            DifficultyLevel.EASY -> EngineConfig(level, maxDepth = 1, randomnessFactor = 0.85)
            DifficultyLevel.MEDIUM -> EngineConfig(level, maxDepth = 3, randomnessFactor = 0.4)
            DifficultyLevel.HARD -> EngineConfig(level, maxDepth = 6, randomnessFactor = 0.1)
            DifficultyLevel.UNBEATABLE -> EngineConfig(
                level,
                maxDepth = Int.MAX_VALUE,
                randomnessFactor = 0.0
            )

            DifficultyLevel.CUSTOM -> EngineConfig(level)
        }
    }
}

/** Abstraction over "something that can pick a move for a player". */
interface AiEngine {
    /**
     * Computes the best move for [player] on [board] given [config].
     * Returns `null` only if [board] has no legal moves remaining.
     */
    suspend fun computeBestMove(board: Board, player: Player, config: EngineConfig): Coordinate?

    /**
     * Runs a full-strength (uncapped, deterministic) analysis of [board] from
     * [perspective]'s point of view, given that [activePlayer] is next to
     * move — independent of any [EngineConfig] a seat is actually configured
     * with. This is the "always analyze at full engine strength" behavior
     * chess engines use for evaluation bars and post-game review, regardless
     * of how strong the bot that actually played the move was.
     */
    suspend fun evaluatePosition(
        board: Board,
        activePlayer: Player,
        perspective: Player
    ): PositionEvaluation

    /**
     * Full-strength (never difficulty-limited) score for every legal move on
     * [board] if [activePlayer] were to play it, from [activePlayer]'s own
     * perspective. Used for objective move-quality grading — independent of
     * whatever [EngineConfig] a seat is actually configured with.
     */
    suspend fun analyzeCandidateMoves(board: Board, activePlayer: Player): List<ScoredCandidate>
}

/** One legal move's full-strength evaluation, as produced by [AiEngine.analyzeCandidateMoves]. */
data class ScoredCandidate(val move: Coordinate, val score: Int)

/**
 * Minimax with alpha-beta pruning. Runs on [Dispatchers.Default] to keep the
 * search off whichever thread/coroutine called it (UI thread, controller
 * mutex owner, etc.).
 */
class MinimaxAiEngine(
    private val random: Random = Random.Default
) : AiEngine {

    private data class ScoredMove(val move: Coordinate, val score: Int)

    override suspend fun computeBestMove(
        board: Board,
        player: Player,
        config: EngineConfig
    ): Coordinate? =
        withContext(Dispatchers.Default) {
            val legalMoves = board.availableMoves()
            if (legalMoves.isEmpty()) return@withContext null

            // Full randomness short-circuits the search entirely.
            if (config.randomnessFactor >= 1.0) {
                return@withContext legalMoves[random.nextInt(legalMoves.size)]
            }

            val scored = legalMoves.map { move ->
                val resultingBoard = board.placeMark(move.first, move.second, player)
                val score = minimax(
                    board = resultingBoard,
                    depth = 1,
                    maxDepth = config.maxDepth,
                    maximizing = false,
                    self = player,
                    opponent = player.opponent(),
                    alpha = Int.MIN_VALUE,
                    beta = Int.MAX_VALUE,
                    config = config
                )
                ScoredMove(move, score)
            }

            val best = scored.maxByOrNull { it.score }!!.score
            val bestMoves = scored.filter { it.score == best }.map { it.move }

            // randomnessFactor blends "always pick optimal" with "pick uniformly
            // among ALL legal moves" (not just the optimal ones) so lower
            // difficulties genuinely play worse, not just "randomly optimal".
            if (config.randomnessFactor > 0.0 && random.nextDouble() < config.randomnessFactor) {
                legalMoves[random.nextInt(legalMoves.size)]
            } else {
                bestMoves[random.nextInt(bestMoves.size)]
            }
        }

    override suspend fun analyzeCandidateMoves(
        board: Board,
        activePlayer: Player
    ): List<ScoredCandidate> =
        withContext(Dispatchers.Default) {
            val opponent = activePlayer.opponent()
            board.availableMoves().map { move ->
                val next = board.placeMark(move.first, move.second, activePlayer)
                val score = minimax(
                    board = next,
                    depth = 1,
                    maxDepth = Int.MAX_VALUE,
                    maximizing = false,
                    self = activePlayer,
                    opponent = opponent,
                    alpha = Int.MIN_VALUE,
                    beta = Int.MAX_VALUE,
                    config = FULL_STRENGTH_ANALYSIS_CONFIG
                )
                ScoredCandidate(move, score)
            }
        }

    override suspend fun evaluatePosition(
        board: Board,
        activePlayer: Player,
        perspective: Player
    ): PositionEvaluation =
        withContext(Dispatchers.Default) {
            val opponent = perspective.opponent()
            val maximizing = activePlayer == perspective
            val score = minimax(
                board = board,
                depth = 0,
                maxDepth = Int.MAX_VALUE,
                maximizing = maximizing,
                self = perspective,
                opponent = opponent,
                alpha = Int.MIN_VALUE,
                beta = Int.MAX_VALUE,
                config = FULL_STRENGTH_ANALYSIS_CONFIG
            )
            // Enhanced terminal score parser recovers exact mate distance by looking for large base.
            val mateIn = when {
                score >= 9000 -> 10000 - score
                score <= -9000 -> 10000 + score
                else -> null
            }
            // Sign-aware probability normalization
            val normalizedProb = if (score >= 9000) 1.0
            else if (score <= -9000) 0.0
            else 1.0 / (1.0 + exp(-score / WIN_PROBABILITY_SCALE))

            val pv = principalVariationSync(
                board,
                activePlayer,
                perspective,
                maxPlies = board.size * board.size
            )
            PositionEvaluation(score, perspective, pv, mateIn, normalizedProb)
        }

    /** Best move (and its score) for [activePlayer] to play at [board], evaluated from [perspective]. */
    private fun bestMoveForPerspective(
        board: Board,
        activePlayer: Player,
        perspective: Player,
        config: EngineConfig = FULL_STRENGTH_ANALYSIS_CONFIG
    ): ScoredMove? {
        val moves = board.availableMoves()
        if (moves.isEmpty()) return null
        val opponent = perspective.opponent()
        val maximizingHere = activePlayer == perspective
        var best: ScoredMove? = null
        for (move in moves) {
            val next = board.placeMark(move.first, move.second, activePlayer)
            val nextMaximizing = activePlayer.opponent() == perspective
            val score = minimax(
                next,
                1,
                config.maxDepth,
                nextMaximizing,
                perspective,
                opponent,
                Int.MIN_VALUE,
                Int.MAX_VALUE,
                config
            )
            if (best == null ||
                (maximizingHere && score > best.score) ||
                (!maximizingHere && score < best.score)
            ) {
                best = ScoredMove(move, score)
            }
        }
        return best
    }

    /** Greedily walks the game tree following each side's best response, up to [maxPlies]. */
    private fun principalVariationSync(
        board: Board,
        activePlayer: Player,
        perspective: Player,
        maxPlies: Int
    ): List<Coordinate> {
        val pv = mutableListOf<Coordinate>()
        var currentBoard = board
        var currentPlayer = activePlayer
        while (pv.size < maxPlies && !BoardEvaluator.checkStatus(currentBoard).isTerminal) {
            val move =
                bestMoveForPerspective(currentBoard, currentPlayer, perspective)?.move ?: break
            pv.add(move)
            currentBoard = currentBoard.placeMark(move.first, move.second, currentPlayer)
            currentPlayer = currentPlayer.opponent()
        }
        return pv
    }

    private fun minimax(
        board: Board,
        depth: Int,
        maxDepth: Int,
        maximizing: Boolean,
        self: Player,
        opponent: Player,
        alpha: Int,
        beta: Int,
        config: EngineConfig
    ): Int {
        // Handle proven wins/losses with large scores distinctly above heuristic bounds.
        when (val status = BoardEvaluator.checkStatus(board)) {
            is GameStatus.Won -> return if (status.winner == self) 10000 - depth else depth - 10000
            GameStatus.Draw -> return 0
            else -> Unit
        }

        if (depth >= maxDepth) {
            return evaluateHeuristic(board, self, config)
        }

        val activePlayer = if (maximizing) self else opponent
        val moves = board.availableMoves()
        var currentAlpha = alpha
        var currentBeta = beta

        return if (maximizing) {
            var value = Int.MIN_VALUE
            for (move in moves) {
                val next = board.placeMark(move.first, move.second, activePlayer)
                value = max(
                    value,
                    minimax(
                        next,
                        depth + 1,
                        maxDepth,
                        false,
                        self,
                        opponent,
                        currentAlpha,
                        currentBeta,
                        config
                    )
                )
                currentAlpha = max(currentAlpha, value)
                if (currentBeta <= currentAlpha) break // beta cutoff
            }
            value
        } else {
            var value = Int.MAX_VALUE
            for (move in moves) {
                val next = board.placeMark(move.first, move.second, activePlayer)
                value = min(
                    value,
                    minimax(
                        next,
                        depth + 1,
                        maxDepth,
                        true,
                        self,
                        opponent,
                        currentAlpha,
                        currentBeta,
                        config
                    )
                )
                currentBeta = min(currentBeta, value)
                if (currentBeta <= currentAlpha) break // alpha cutoff
            }
            value
        }
    }

    /**
     * Advanced heuristic: Evaluates imminent threats via exponential line scoring
     * and bakes in positional weights for center/corner control. Used only when
     * search is depth-capped. Callers may override via [EngineConfig.heuristicEval].
     */
    private fun evaluateHeuristic(board: Board, self: Player, config: EngineConfig): Int {
        config.heuristicEval?.let { return it(board, self) }

        val opponent = self.opponent()
        var score = 0
        val size = board.size

        // 1. Exponential Line Analysis for NxN board generalization
        for (line in BoardEvaluator.winningLines(size)) {
            val marks = line.map { board.get(it) }
            val selfCount = marks.count { it == self.toCellState() }
            val oppCount = marks.count { it == opponent.toCellState() }

            // A contested line is a dead line. It offers zero win probability.
            if (selfCount > 0 && oppCount > 0) continue

            if (selfCount > 0) {
                score += 10.0.pow(selfCount).toInt()
                // Critical threat multiplier: one move away from winning
                if (selfCount == size - 1) score += 500
            } else if (oppCount > 0) {
                score -= 10.0.pow(oppCount).toInt()
                // Critical block mandate: opponent is one move away from winning
                if (oppCount == size - 1) score -= 500
            }
        }

        // 2. Positional Control (Crucial for tactical anchoring on NxN boards)
        val center = size / 2
        val isEven = size % 2 == 0

        for (r in 0 until size) {
            for (c in 0 until size) {
                val state = board.get(r, c)
                if (state.isEmpty()) continue

                var positionalBonus = 0

                // Center control yields the most intersecting lines
                if (!isEven && r == center && c == center) {
                    positionalBonus += 10
                }
                // Corner control is the secondary tactical anchor
                else if ((r == 0 || r == size - 1) && (c == 0 || c == size - 1)) {
                    positionalBonus += 4
                }

                if (state == self.toCellState()) score += positionalBonus
                else score -= positionalBonus
            }
        }

        return score
    }

    companion object {
        /** Deterministic, uncapped config always used for [evaluatePosition]/PV analysis. */
        private val FULL_STRENGTH_ANALYSIS_CONFIG =
            EngineConfig(
                difficultyLevel = DifficultyLevel.UNBEATABLE,
                maxDepth = Int.MAX_VALUE,
                randomnessFactor = 0.0
            )

        /** Controls how sharply score differences translate into win-probability swings. */
        private const val WIN_PROBABILITY_SCALE = 150.0 // Adjusted for advanced heuristic range
    }
}

// =============================================================================
// SECTION 3 — POSITION EVALUATION, MOVE ANNOTATION & RATING SYSTEM
// -----------------------------------------------------------------------------
// Chess-engine-style tooling layered on top of the AI engine: a live
// evaluation ("eval bar") with a principal variation, per-move quality
// annotations (Best / Blunder / etc., mirroring Stockfish-style game review),
// a 0-100 game accuracy score per player, and an Elo rating ledger that
// updates automatically after every completed match.
// =============================================================================

/** Approximate Elo strength associated with each preset difficulty, used to
 *  seed a new AI participant's rating the first time it plays. */
val DifficultyLevel.approximateRating: Double
    get() = when (this) {
        DifficultyLevel.EASY -> 800.0
        DifficultyLevel.MEDIUM -> 1400.0
        DifficultyLevel.HARD -> 1800.0
        DifficultyLevel.UNBEATABLE -> 2400.0
        DifficultyLevel.CUSTOM -> 1200.0
    }

/**
 * A full-strength engine analysis of a single position, from [perspective]'s
 * point of view — analogous to a chess engine's "eval bar" readout.
 *
 * @param score positive favors [perspective], negative favors the opponent,
 *   `0` is a theoretically drawn position. Scores ±9000+ represent proven mates.
 * @param mateIn plies until the forced result if the position is a proven
 *   win or loss for [perspective]; `null` on a theoretical draw or unproven line.
 * @param winProbability a sigmoid-smoothed estimate in `[0.0, 1.0]` of
 *   [perspective]'s chances. Guaranteed 0.0 or 1.0 for proven mate scores.
 * @param principalVariation the engine's expected best-play line from this
 *   position onward.
 */
data class PositionEvaluation(
    val score: Int,
    val perspective: Player,
    val principalVariation: List<Coordinate>,
    val mateIn: Int?,
    val winProbability: Double
) {
    /** Human-readable summary, e.g. "+45" for a score edge or "#3" for a forced mate-in-3. */
    fun toDisplayString(): String = when {
        mateIn != null && score > 0 -> "#$mateIn"
        mateIn != null && score < 0 -> "#-$mateIn"
        else -> if (score >= 0) "+$score" else "$score"
    }
}

/** Move-quality classification, mirroring the vocabulary used by Stockfish game review. */
enum class MoveAnnotation(val symbol: String) {
    BRILLIANT("!!"),
    BEST("★"),
    EXCELLENT("!"),
    GOOD(""),
    INACCURACY("?!"),
    MISTAKE("?"),
    BLUNDER("??")
}

/** A single annotated move within a [GameReport]. */
data class MoveRecord(
    val ply: Int,
    val player: Player,
    val position: Coordinate,
    val annotation: MoveAnnotation,
    val evalBeforeMove: Int,
    val evalAfterMove: Int,
    val evalLoss: Int,
    val accuracy: Double
)

/** Post-game summary, mirroring a chess engine's "game review" output. */
data class GameReport(
    val moveRecords: List<MoveRecord>,
    val playerXAccuracy: Double,
    val playerOAccuracy: Double,
    val finalStatus: GameStatus
)

/**
 * Converts an evaluation loss into a 0-100 accuracy score and categorical annotation.
 */
object MoveQualityAnalyzer {

    /** Loss decays smoothly toward 0 accuracy. 10,000 mate range capped at 200 loss. */
    fun accuracyFor(evalLoss: Int): Double {
        val cappedLoss = evalLoss.coerceAtMost(200)
        val loss = cappedLoss.coerceAtLeast(0).toDouble()
        val raw = 103.1668 * exp(-0.02 * loss) - 3.1669 // Tuned exponential decay
        return raw.coerceIn(0.0, 100.0)
    }

    /** Classifies a move given eval loss and tactical uniqueness. */
    fun classify(
        evalBeforeMove: Int,
        evalAfterMove: Int,
        wasUniqueBestMove: Boolean
    ): MoveAnnotation {
        val loss = (evalBeforeMove - evalAfterMove).coerceAtLeast(0)

        // Mate-range special logic: losing mate priority is catastrophic
        val lossCapped = if (evalBeforeMove >= 9000 && evalAfterMove < 9000) {
            (10000 - evalBeforeMove) * 100 // Scale large penalty for blunder off mate
        } else loss

        return when {
            lossCapped == 0 && wasUniqueBestMove -> MoveAnnotation.BRILLIANT
            lossCapped == 0 -> MoveAnnotation.BEST
            lossCapped <= 2 -> MoveAnnotation.EXCELLENT
            lossCapped <= 10 -> MoveAnnotation.GOOD
            lossCapped <= 25 -> MoveAnnotation.INACCURACY
            lossCapped <= 50 -> MoveAnnotation.MISTAKE
            else -> MoveAnnotation.BLUNDER
        }
    }
}

// ---- Elo rating system -----------------------------------------------------

/** A participant's persistent rating record. */
data class RatingProfile(val id: String, val rating: Double, val gamesPlayed: Int)

/** The result of a single rating update, useful for UI display ("+8" / "-8" deltas). */
data class RatingUpdateResult(val before: RatingProfile, val after: RatingProfile) {
    val delta: Double get() = after.rating - before.rating
}

/** Standard Elo expected-score / update formulas. */
object EloCalculator {
    /** Probability [ratingA] scores against [ratingB] (`1.0` = win, `0.5` = draw). */
    fun expectedScore(ratingA: Double, ratingB: Double): Double =
        1.0 / (1.0 + 10.0.pow((ratingB - ratingA) / 400.0))

    /** Applies single result. [actualScoreA] is `1.0`/`0.5`/`0.0`. Returns updated pair. */
    fun applyResult(
        ratingA: Double,
        ratingB: Double,
        actualScoreA: Double,
        kFactor: Double
    ): Pair<Double, Double> {
        val expectedA = expectedScore(ratingA, ratingB)
        val expectedB = 1.0 - expectedA
        val actualB = 1.0 - actualScoreA
        val newA = ratingA + kFactor * (actualScoreA - expectedA)
        val newB = ratingB + kFactor * (actualB - expectedB)
        return newA to newB
    }
}

/** Thread-safe, in-memory Elo rating ledger. */
class RatingLedger(private val kFactor: Double = 32.0, private val defaultRating: Double = 1200.0) {
    private val mutex = Mutex()
    private val profiles = mutableMapOf<String, RatingProfile>()

    suspend fun profileOf(id: String, seedRating: Double = defaultRating): RatingProfile =
        mutex.withLock {
            profiles.getOrPut(id) { RatingProfile(id, seedRating, gamesPlayed = 0) }
        }

    suspend fun recordResult(
        idA: String,
        idB: String,
        actualScoreA: Double,
        seedRatingA: Double = defaultRating,
        seedRatingB: Double = defaultRating
    ): Pair<RatingUpdateResult, RatingUpdateResult> = mutex.withLock {
        val beforeA = profiles.getOrPut(idA) { RatingProfile(idA, seedRatingA, 0) }
        val beforeB = profiles.getOrPut(idB) { RatingProfile(idB, seedRatingB, 0) }
        val (newRatingA, newRatingB) = EloCalculator.applyResult(
            beforeA.rating,
            beforeB.rating,
            actualScoreA,
            kFactor
        )
        val afterA = RatingProfile(idA, newRatingA, beforeA.gamesPlayed + 1)
        val afterB = RatingProfile(idB, newRatingB, beforeB.gamesPlayed + 1)
        profiles[idA] = afterA
        profiles[idB] = afterB
        RatingUpdateResult(beforeA, afterA) to RatingUpdateResult(beforeB, afterB)
    }
}

// =============================================================================
// SECTION 4 — EVENTS & ERRORS
// =============================================================================

/** Whether a seat is driven by a human submitting moves, or the AI engine. */
enum class PlayerType { HUMAN, AI }

/** Immutable, exportable snapshot of everything the controller knows. */
data class GameSnapshot(
    val board: Board,
    val status: GameStatus,
    val currentPlayer: Player,
    val playerXType: PlayerType,
    val playerOType: PlayerType,
    val playerXId: String,
    val playerOId: String,
    val moveCount: Int,
    val isAiThinking: Boolean = false,
    val canRedo: Boolean = false
)

/** Structured, typed failures emitted as [GameEvent.ErrorOccurred]. */
sealed class EngineError(val message: String) {
    data class InvalidMove(val row: Int, val col: Int) :
        EngineError("Move ($row,$col) is invalid or targets an occupied cell.")

    data class OutOfTurnMove(val expected: Player, val attempted: Player) :
        EngineError("Expected a move from $expected but received one from $attempted.")

    object GameAlreadyEnded :
        EngineError("The game has already terminated; no further moves are accepted.")

    data class AiComputationFailed(val reason: String) :
        EngineError("AI computation failed: $reason")
}

/** All events broadcast by [GameController] over its shared events stream. */
sealed class GameEvent {
    data class StateChanged(val newState: GameSnapshot) : GameEvent()
    data class MoveExecuted(val player: Player, val position: Coordinate, val board: Board) :
        GameEvent()

    data class TurnStarted(val activePlayer: Player, val isAi: Boolean) : GameEvent()
    data class GameTerminated(val status: GameStatus) : GameEvent()
    data class ErrorOccurred(val error: EngineError) : GameEvent()

    /** Fired after every move — a live "eval bar" readout of the resulting position. */
    data class EvaluationUpdated(val evaluation: PositionEvaluation) : GameEvent()

    /** Fired when an AI finishes analyzing a human's move for post-game review. */
    data class MoveAnnotated(val record: MoveRecord) : GameEvent()

    /** Fired when a move is reverted. */
    data class UndoExecuted(val lastMoveRecord: MoveRecord?) : GameEvent()

    /** Fired when a full-game review is finished. */
    data class AnalysisCompleted(val report: GameReport) : GameEvent()

    /** Fired when Elo ratings are calculated after a match. */
    data class RatingsUpdated(val playerX: RatingUpdateResult, val playerO: RatingUpdateResult) :
        GameEvent()
}

// =============================================================================
// SECTION 5 — SERIALIZATION (DTO)
// =============================================================================

/**
 * Cross-platform compatible, flat string representation of a game state.
 * Used for deep-linking, QR sharing, and long-term persistence.
 */
data class GameStateDto(
    val boardData: String,
    val currentPlayer: Player,
    val playerXType: PlayerType,
    val playerOType: PlayerType,
    val playerXId: String,
    val playerOId: String,
    val status: GameStatus
) {
    /** format: board:player:pXType:pOType:pXId:pOId:status */
    fun toRawString(): String = buildString {
        append(boardData).append('|')
        append(currentPlayer.name).append('|')
        append(playerXType.name).append('|')
        append(playerOType.name).append('|')
        append(playerXId).append('|')
        append(playerOId).append('|')
        append(serializeStatus(status))
    }

    companion object {
        fun fromRawString(raw: String): GameStateDto {
            val parts = raw.split('|')
            return GameStateDto(
                boardData = parts[0],
                currentPlayer = Player.valueOf(parts[1]),
                playerXType = PlayerType.valueOf(parts[2]),
                playerOType = PlayerType.valueOf(parts[3]),
                playerXId = parts[4],
                playerOId = parts[5],
                status = deserializeStatus(parts[6])
            )
        }

        private fun serializeStatus(status: GameStatus): String = when (status) {
            GameStatus.NotStarted -> "NS"
            GameStatus.InProgress -> "IP"
            GameStatus.Draw -> "DR"
            is GameStatus.Won -> "W:${status.winner.name}:${status.line.joinToString(",") { "${it.first},${it.second}" }}"
        }

        private fun deserializeStatus(raw: String): GameStatus {
            if (raw == "NS") return GameStatus.NotStarted
            if (raw == "IP") return GameStatus.InProgress
            if (raw == "DR") return GameStatus.Draw
            if (raw.startsWith("W:")) {
                val parts = raw.split(':')
                val winner = Player.valueOf(parts[1])
                val coords = parts[2].split(',').chunked(2).map { it[0].toInt() to it[1].toInt() }
                return GameStatus.Won(winner, coords)
            }
            return GameStatus.NotStarted
        }
    }
}
