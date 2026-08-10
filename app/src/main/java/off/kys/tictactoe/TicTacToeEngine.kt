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
 */

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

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
 *   perspective when the search is depth-capped. Defaults to a light
 *   "count open lines" heuristic if null.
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
            // Full-strength search on tic-tac-toe's tiny state space always
            // resolves to an exact terminal value, so any nonzero score is,
            // by construction of the minimax scoring below, exactly ±(100 -
            // pliesUntilResult) — letting us recover the mate distance directly.
            val mateIn = when {
                score > 0 -> 100 - score
                score < 0 -> 100 + score
                else -> null
            }
            val winProbability = 1.0 / (1.0 + exp(-score / WIN_PROBABILITY_SCALE))
            val pv = principalVariationSync(
                board,
                activePlayer,
                perspective,
                maxPlies = board.size * board.size
            )
            PositionEvaluation(score, perspective, pv, mateIn, winProbability)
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
        when (val status = BoardEvaluator.checkStatus(board)) {
            is GameStatus.Won -> return if (status.winner == self) 100 - depth else depth - 100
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

    /** Default heuristic: counts, per line, how "friendly" it is minus how
     *  "hostile" it is. Used only when a search is depth-capped and hits a
     *  non-terminal leaf. Callers may override via [EngineConfig.heuristicEval]. */
    private fun evaluateHeuristic(board: Board, self: Player, config: EngineConfig): Int {
        config.heuristicEval?.let { return it(board, self) }

        val opponent = self.opponent()
        var score = 0
        for (line in BoardEvaluator.winningLines(board.size)) {
            val marks = line.map { board.get(it) }
            val selfCount = marks.count { it == self.toCellState() }
            val oppCount = marks.count { it == opponent.toCellState() }
            if (selfCount > 0 && oppCount > 0) continue // contested line, worthless
            if (selfCount > 0) score += selfCount * selfCount
            if (oppCount > 0) score -= oppCount * oppCount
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
        private const val WIN_PROBABILITY_SCALE = 15.0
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
 *   `0` is a theoretically drawn position. Tic-tac-toe's state space is small
 *   enough to be fully solved, so this is always an exact game-theoretic
 *   value rather than a depth-limited estimate.
 * @param mateIn plies until the forced result if the position is a proven
 *   win or loss for [perspective]; `null` on a theoretical draw.
 * @param winProbability a sigmoid-smoothed estimate in `[0.0, 1.0]` of
 *   [perspective]'s chances, in the same spirit as engines that convert a
 *   centipawn score into a win/draw/loss percentage.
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
    /** Human-readable summary, e.g. "+45" for a centipawn-style edge or "#3" for a forced mate-in-3. */
    fun toDisplayString(): String = when {
        mateIn != null && score > 0 -> "#$mateIn"
        mateIn != null && score < 0 -> "#-$mateIn"
        else -> if (score >= 0) "+$score" else "$score"
    }
}

/** Move-quality classification, mirroring the annotation vocabulary used by
 *  chess engines and post-game reviewers, ordered from best to worst. */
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
 * Converts an evaluation loss — how much worse a played move was than the
 * engine's best available move, always `>= 0` — into a 0-100 accuracy score
 * and a categorical [MoveAnnotation], using a smooth decay curve in the same
 * spirit as chess.com's "accuracy" metric.
 */
object MoveQualityAnalyzer {

    /** No loss decays to ~100 accuracy; larger losses decay smoothly toward 0. */
    fun accuracyFor(evalLoss: Int): Double {
        val loss = evalLoss.coerceAtLeast(0).toDouble()
        val raw = 103.1668 * exp(-0.04354 * loss) - 3.1669
        return raw.coerceIn(0.0, 100.0)
    }

    /**
     * Classifies a move given the position's best-achievable score before it
     * was played and the resulting score after it was played (both from the
     * mover's perspective). [wasUniqueSaveMove] flags a move that was the
     * engine's sole top choice with a clearly worse runner-up, used to
     * distinguish [MoveAnnotation.BRILLIANT] from an ordinary [MoveAnnotation.BEST].
     */
    fun classify(
        evalBeforeMove: Int,
        evalAfterMove: Int,
        wasUniqueSaveMove: Boolean
    ): MoveAnnotation {
        val loss = (evalBeforeMove - evalAfterMove).coerceAtLeast(0)
        return when {
            loss == 0 && wasUniqueSaveMove -> MoveAnnotation.BRILLIANT
            loss == 0 -> MoveAnnotation.BEST
            loss <= 5 -> MoveAnnotation.EXCELLENT
            loss <= 15 -> MoveAnnotation.GOOD
            loss <= 30 -> MoveAnnotation.INACCURACY
            loss <= 60 -> MoveAnnotation.MISTAKE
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
    /** Probability [ratingA] is expected to score against [ratingB] (`1.0` = certain win, `0.5` = even). */
    fun expectedScore(ratingA: Double, ratingB: Double): Double =
        1.0 / (1.0 + 10.0.pow((ratingB - ratingA) / 400.0))

    /**
     * Applies one game's result. [actualScoreA] is `1.0` for a win, `0.5` for
     * a draw, `0.0` for a loss, from A's point of view. Returns the updated
     * `(ratingA, ratingB)` pair.
     */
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

/**
 * Thread-safe, in-memory Elo rating ledger. A single ledger can be shared
 * across many [GameController] instances (e.g. a matchmaking service tracking
 * many concurrent tables), or scoped to just one match.
 */
class RatingLedger(private val kFactor: Double = 32.0, private val defaultRating: Double = 1200.0) {
    private val mutex = Mutex()
    private val profiles = mutableMapOf<String, RatingProfile>()

    /** Reads (or lazily creates, at [seedRating]) a participant's current profile. */
    suspend fun profileOf(id: String, seedRating: Double = defaultRating): RatingProfile =
        mutex.withLock {
            profiles.getOrPut(id) { RatingProfile(id, seedRating, gamesPlayed = 0) }
        }

    /**
     * Records a completed head-to-head result and returns both participants'
     * before/after profiles. [actualScoreA] is `1.0`/`0.5`/`0.0` as in
     * [EloCalculator.applyResult].
     */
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

/** Whether a seat at the board is driven by a human submitting moves, or the AI engine. */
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

/** Structured, typed failures — never thrown, always emitted as [GameEvent.ErrorOccurred]. */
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

/** All events broadcast by [GameController] over its [GameController.events] stream. */
sealed class GameEvent {
    data class StateChanged(val newState: GameSnapshot) : GameEvent()
    data class MoveExecuted(val player: Player, val position: Coordinate, val board: Board) :
        GameEvent()

    data class TurnStarted(val activePlayer: Player, val isAi: Boolean) : GameEvent()
    data class GameTerminated(val status: GameStatus) : GameEvent()
    data class ErrorOccurred(val error: EngineError) : GameEvent()

    /** Fired after every move — a live "eval bar" readout of the resulting position. */
    data class EvaluationUpdated(val evaluation: PositionEvaluation) : GameEvent()

    /** Fired after every move once it has been graded against full-strength engine analysis. */
    data class MoveAnnotated(val record: MoveRecord) : GameEvent()

    /** Fired when a move is rolled back. Carries the annotation of the *new* last move, if any. */
    data class UndoExecuted(val lastMoveRecord: MoveRecord?) : GameEvent()

    /** Fired once, alongside [GameTerminated], with the full move-by-move game review. */
    data class AnalysisCompleted(val report: GameReport) : GameEvent()

    /** Fired once, alongside [GameTerminated], with both participants' updated Elo ratings. */
    data class RatingsUpdated(val playerX: RatingUpdateResult, val playerO: RatingUpdateResult) :
        GameEvent()
}

// =============================================================================
// SECTION 5 — SERIALIZATION / PROTOCOL LAYER (DTOs)
// =============================================================================

/**
 * Wire-friendly representation of a [GameSnapshot]. Deliberately just a
 * `Map<String, String>` wrapper so it can be dropped onto any transport
 * (HTTP query params, JSON object, IPC message, etc.) without pulling in a
 * JSON library.
 */
data class GameStateDto(val fields: Map<String, String>) {

    /** `key=value` pairs joined with `;` — a trivial raw-string wire format. */
    fun toRawString(): String = fields.entries.joinToString(";") { (k, v) -> "$k=$v" }

    companion object {
        const val KEY_BOARD = "board"
        const val KEY_STATUS = "status"
        const val KEY_WINNER = "winner"
        const val KEY_WIN_LINE = "winLine"
        const val KEY_CURRENT_PLAYER = "currentPlayer"
        const val KEY_PLAYER_X_TYPE = "playerXType"
        const val KEY_PLAYER_O_TYPE = "playerOType"
        const val KEY_PLAYER_X_ID = "playerXId"
        const val KEY_PLAYER_O_ID = "playerOId"
        const val KEY_MOVE_COUNT = "moveCount"

        fun fromRawString(raw: String): GameStateDto {
            val fields = raw.split(";")
                .filter { it.isNotBlank() }
                .associate { entry ->
                    val (k, v) = entry.split("=", limit = 2)
                    k to v
                }
            return GameStateDto(fields)
        }
    }
}

/** Snapshot -> DTO. */
fun GameSnapshot.toDto(): GameStateDto {
    val fields = mutableMapOf(
        GameStateDto.KEY_BOARD to board.serialize(),
        GameStateDto.KEY_CURRENT_PLAYER to currentPlayer.name,
        GameStateDto.KEY_PLAYER_X_TYPE to playerXType.name,
        GameStateDto.KEY_PLAYER_O_TYPE to playerOType.name,
        GameStateDto.KEY_PLAYER_X_ID to playerXId,
        GameStateDto.KEY_PLAYER_O_ID to playerOId,
        GameStateDto.KEY_MOVE_COUNT to moveCount.toString()
    )
    when (val s = status) {
        GameStatus.NotStarted -> fields[GameStateDto.KEY_STATUS] = "NOT_STARTED"
        GameStatus.InProgress -> fields[GameStateDto.KEY_STATUS] = "IN_PROGRESS"
        GameStatus.Draw -> fields[GameStateDto.KEY_STATUS] = "DRAW"
        is GameStatus.Won -> {
            fields[GameStateDto.KEY_STATUS] = "WON"
            fields[GameStateDto.KEY_WINNER] = s.winner.name
            fields[GameStateDto.KEY_WIN_LINE] =
                s.line.joinToString("|") { "${it.first},${it.second}" }
        }
    }
    return GameStateDto(fields)
}

/** DTO -> Snapshot. Inverse of [toDto]. */
fun GameStateDto.toSnapshot(): GameSnapshot {
    val board = Board.deserialize(fields.getValue(GameStateDto.KEY_BOARD))
    val status: GameStatus = when (fields.getValue(GameStateDto.KEY_STATUS)) {
        "NOT_STARTED" -> GameStatus.NotStarted
        "IN_PROGRESS" -> GameStatus.InProgress
        "DRAW" -> GameStatus.Draw
        "WON" -> {
            val winner = Player.valueOf(fields.getValue(GameStateDto.KEY_WINNER))
            val line = fields.getValue(GameStateDto.KEY_WIN_LINE)
                .split("|")
                .map { pair ->
                    val (r, c) = pair.split(",")
                    r.toInt() to c.toInt()
                }
            GameStatus.Won(winner, line)
        }

        else -> error("Unrecognized status token.")
    }
    return GameSnapshot(
        board = board,
        status = status,
        currentPlayer = Player.valueOf(fields.getValue(GameStateDto.KEY_CURRENT_PLAYER)),
        playerXType = PlayerType.valueOf(fields.getValue(GameStateDto.KEY_PLAYER_X_TYPE)),
        playerOType = PlayerType.valueOf(fields.getValue(GameStateDto.KEY_PLAYER_O_TYPE)),
        playerXId = fields[GameStateDto.KEY_PLAYER_X_ID] ?: "Player_X",
        playerOId = fields[GameStateDto.KEY_PLAYER_O_ID] ?: "Player_O",
        moveCount = fields.getValue(GameStateDto.KEY_MOVE_COUNT).toInt()
    )
}

// =============================================================================
// SECTION 6 — GAME CONTROLLER (Command Bus / Public API)
// =============================================================================

/**
 * The single entry point for driving a match. Owns all mutable state behind
 * a [Mutex], publishes a [StateFlow] of [GameSnapshot] for "give me the
 * latest state" consumers, and a [SharedFlow] of [GameEvent] for "tell me
 * what just happened" consumers.
 *
 * The controller automatically dispatches AI turns: after any successful
 * human move (or at game start / import), if the next player is configured
 * as [PlayerType.AI], a coroutine is launched on [scope] to compute and
 * apply that move without further caller intervention.
 */
class GameController(
    boardSize: Int = 3,
    private val aiEngine: AiEngine = MinimaxAiEngine(),
    private val analysisEngine: AiEngine = MinimaxAiEngine(),
    private val ratingLedger: RatingLedger = RatingLedger(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {
    private val mutex = Mutex()

    private var board: Board = Board.empty(boardSize)
    private var status: GameStatus = GameStatus.NotStarted
    private var currentPlayer: Player = Player.X
    private var playerTypes: MutableMap<Player, PlayerType> =
        mutableMapOf(Player.X to PlayerType.HUMAN, Player.O to PlayerType.AI)
    private var playerIds: MutableMap<Player, String> =
        mutableMapOf(Player.X to "Player_X", Player.O to "Player_O")
    private var engineConfigs: MutableMap<Player, EngineConfig> =
        mutableMapOf(
            Player.X to EngineConfig.forDifficulty(DifficultyLevel.UNBEATABLE),
            Player.O to EngineConfig.forDifficulty(DifficultyLevel.UNBEATABLE)
        )
    private var history: MutableList<Board> = mutableListOf()
    private var redoBoardHistory: MutableList<Board> = mutableListOf()
    private var moveCount: Int = 0
    private var moveRecords: MutableList<MoveRecord> = mutableListOf()
    private var redoMoveRecords: MutableList<MoveRecord> = mutableListOf()
    private var isAiThinking: Boolean = false
    private var aiThinkingJob: Job? = null

    private val _state = MutableStateFlow(snapshot())

    /** Latest known state. New subscribers immediately receive the current value. */
    val state: StateFlow<GameSnapshot> = _state.asStateFlow()

    private val _events = MutableSharedFlow<GameEvent>(extraBufferCapacity = 64)

    /** Fire-and-forget stream of everything that has happened. */
    val events: SharedFlow<GameEvent> = _events.asSharedFlow()

    /** Read-only access to the shared rating ledger, e.g. to look up a profile before a match starts. */
    fun ratings(): RatingLedger = ratingLedger

    // ---- Public API -----------------------------------------------------

    /** Begins a fresh match with the given seat configuration and participant identities. */
    fun start(
        playerXType: PlayerType,
        playerOType: PlayerType,
        playerXId: String = "Player_X",
        playerOId: String = "Player_O"
    ) {
        scope.launch {
            mutex.withLock {
                board = Board.empty(board.size)
                status = GameStatus.InProgress
                currentPlayer = Player.X
                playerTypes = mutableMapOf(Player.X to playerXType, Player.O to playerOType)
                playerIds = mutableMapOf(Player.X to playerXId, Player.O to playerOId)
                history = mutableListOf()
                moveRecords = mutableListOf()
                redoBoardHistory = mutableListOf()
                redoMoveRecords = mutableListOf()
                publishStateLocked()
                refreshEvaluationLocked()
                emit(
                    GameEvent.TurnStarted(
                        currentPlayer,
                        playerTypes[currentPlayer] == PlayerType.AI
                    )
                )
            }
            maybeTriggerAiTurn()
        }
    }

    /** Updates the player type (Human/AI) for a specific seat, even during a game. */
    fun updatePlayerType(player: Player, type: PlayerType) {
        scope.launch {
            mutex.withLock {
                playerTypes[player] = type
                publishStateLocked()
            }
            maybeTriggerAiTurn()
        }
    }

    /**
     * Attempts to apply a human (or programmatic) move for [player] at
     * ([row], [col]). Validates turn order, cell legality, and game
     * termination before mutating state. On success, automatically triggers
     * the next AI turn if applicable.
     */
    suspend fun submitMove(player: Player, row: Int, col: Int): Result<Unit> {
        val outcome: Result<Unit> = mutex.withLock {
            when {
                status.isTerminal -> {
                    emit(GameEvent.ErrorOccurred(EngineError.GameAlreadyEnded))
                    Result.failure(IllegalStateException(EngineError.GameAlreadyEnded.message))
                }

                player != currentPlayer -> {
                    val error =
                        EngineError.OutOfTurnMove(expected = currentPlayer, attempted = player)
                    emit(GameEvent.ErrorOccurred(error))
                    Result.failure(IllegalStateException(error.message))
                }

                row !in 0 until board.size || col !in 0 until board.size || !board.isCellEmpty(
                    row,
                    col
                ) -> {
                    val error = EngineError.InvalidMove(row, col)
                    emit(GameEvent.ErrorOccurred(error))
                    Result.failure(IllegalArgumentException(error.message))
                }

                else -> {
                    applyMoveLocked(player, row, col)
                    Result.success(Unit)
                }
            }
        }
        if (outcome.isSuccess) {
            maybeTriggerAiTurn()
        }
        return outcome
    }

    /**
     * Rolls back exactly one move. AI will NOT automatically resume playing.
     */
    suspend fun undoMove(): Boolean {
        aiThinkingJob?.cancel()

        return mutex.withLock {
            if (history.isEmpty()) return@withLock false

            // Save for redo
            redoBoardHistory.add(board)
            if (moveRecords.isNotEmpty()) redoMoveRecords.add(moveRecords.last())

            performUndoLocked()

            publishStateLocked()
            refreshEvaluationLocked()
            emit(GameEvent.UndoExecuted(moveRecords.lastOrNull()))
            emit(
                GameEvent.TurnStarted(
                    currentPlayer,
                    playerTypes[currentPlayer] == PlayerType.AI
                )
            )
            true
        }
    }

    /**
     * Restores the most recently undone move.
     */
    suspend fun redoMove(): Boolean {
        aiThinkingJob?.cancel()

        return mutex.withLock {
            if (redoBoardHistory.isEmpty()) return@withLock false

            val restoredBoard = redoBoardHistory.removeAt(redoBoardHistory.lastIndex)
            val restoredRecord = if (redoMoveRecords.isNotEmpty()) redoMoveRecords.removeAt(redoMoveRecords.lastIndex) else null

            history.add(board)
            board = restoredBoard
            moveCount += 1
            if (restoredRecord != null) moveRecords.add(restoredRecord)

            status = BoardEvaluator.checkStatus(board)
            currentPlayer = currentPlayer.opponent()

            publishStateLocked()
            refreshEvaluationLocked()

            if (restoredRecord != null) {
                emit(GameEvent.MoveExecuted(restoredRecord.player, restoredRecord.position, board))
                emit(GameEvent.MoveAnnotated(restoredRecord))
            }

            if (status.isTerminal) {
                emit(GameEvent.GameTerminated(status))
                finalizeGameLocked()
            } else {
                emit(GameEvent.TurnStarted(currentPlayer, playerTypes[currentPlayer] == PlayerType.AI))
            }
            true
        }
    }

    private fun performUndoLocked() {
        board = history.removeAt(history.lastIndex)
        currentPlayer = currentPlayer.opponent()
        moveCount = max(0, moveCount - 1)
        status = if (moveCount == 0) GameStatus.NotStarted else GameStatus.InProgress
        if (moveRecords.isNotEmpty()) moveRecords.removeAt(moveRecords.lastIndex)
    }

    /** Updates the AI configuration for a seat. Takes effect on that player's next turn. */
    fun updateEngineConfig(player: Player, config: EngineConfig) {
        scope.launch {
            mutex.withLock {
                engineConfigs[player] = config
            }
        }
    }

    /** Wipes the board and returns to [GameStatus.NotStarted], preserving seat configuration and identities. */
    fun reset() {
        scope.launch {
            mutex.withLock {
                board = Board.empty(board.size)
                status = GameStatus.NotStarted
                currentPlayer = Player.X
                history = mutableListOf()
                moveRecords = mutableListOf()
                redoBoardHistory = mutableListOf()
                redoMoveRecords = mutableListOf()
                publishStateLocked()
                refreshEvaluationLocked()
            }
        }
    }

    /** Exports the current state as a transport-ready DTO. */
    suspend fun exportSnapshot(): GameStateDto = mutex.withLock { snapshot().toDto() }

    /** Restores engine state instantly from a previously exported DTO. */
    suspend fun importSnapshot(dto: GameStateDto) {
        mutex.withLock {
            val restored = dto.toSnapshot()
            board = restored.board
            status = restored.status
            currentPlayer = restored.currentPlayer
            playerTypes = mutableMapOf(
                Player.X to restored.playerXType,
                Player.O to restored.playerOType
            )
            playerIds = mutableMapOf(
                Player.X to restored.playerXId,
                Player.O to restored.playerOId
            )
            moveCount = restored.moveCount
            history = mutableListOf() // undo history intentionally does not survive export/import
            redoBoardHistory = mutableListOf()
            moveRecords =
                mutableListOf() // per-move analysis likewise does not survive export/import
            redoMoveRecords = mutableListOf()
            publishStateLocked()
            refreshEvaluationLocked()
            emit(GameEvent.TurnStarted(currentPlayer, playerTypes[currentPlayer] == PlayerType.AI))
        }
        maybeTriggerAiTurn()
    }

    /**
     * Editor mode: Direct board manipulation.
     */
    suspend fun editCell(row: Int, col: Int, state: CellState) {
        mutex.withLock {
            board = board.setCell(row, col, state)
            status = BoardEvaluator.checkStatus(board)
            publishStateLocked()
            refreshEvaluationLocked()
        }
    }

    /**
     * Editor mode: Change whose turn it is next.
     */
    suspend fun setTurn(player: Player) {
        mutex.withLock {
            currentPlayer = player
            publishStateLocked()
            refreshEvaluationLocked()
        }
    }

    private suspend fun refreshEvaluationLocked() {
        val liveEvaluation = analysisEngine.evaluatePosition(
            board = board,
            activePlayer = if (status.isTerminal) currentPlayer.opponent() else currentPlayer,
            perspective = Player.X
        )
        emit(GameEvent.EvaluationUpdated(liveEvaluation))
    }

    // ---- Internal helpers -------------------------------------------------

    /**
     * Must be called while holding [mutex]. Applies a validated move, advances
     * turn/status, then runs full-strength move-quality analysis and (on
     * termination) the post-game report and Elo rating update.
     */
    private suspend fun applyMoveLocked(player: Player, row: Int, col: Int) {
        val boardBeforeMove = board
        val ply = moveCount + 1

        history.add(board)
        redoBoardHistory.clear()
        redoMoveRecords.clear()
        board = board.placeMark(row, col, player)
        moveCount += 1
        emit(GameEvent.MoveExecuted(player, row to col, board))

        status = BoardEvaluator.checkStatus(board)
        publishStateLocked()

        annotateMoveLocked(boardBeforeMove, player, row to col, ply)

        val liveEvaluation = analysisEngine.evaluatePosition(
            board = board,
            activePlayer = if (status.isTerminal) player else player.opponent(),
            perspective = Player.X
        )
        emit(GameEvent.EvaluationUpdated(liveEvaluation))

        if (status.isTerminal) {
            emit(GameEvent.GameTerminated(status))
            finalizeGameLocked()
        } else {
            currentPlayer = player.opponent()
            publishStateLocked()
            emit(GameEvent.TurnStarted(currentPlayer, playerTypes[currentPlayer] == PlayerType.AI))
        }
    }

    /** Grades the just-played move against full-strength analysis of the position it was played from. */
    private suspend fun annotateMoveLocked(
        boardBeforeMove: Board,
        player: Player,
        position: Coordinate,
        ply: Int
    ) {
        val candidates = analysisEngine.analyzeCandidateMoves(boardBeforeMove, player)
        if (candidates.isEmpty()) return

        val bestScore = candidates.maxOf { it.score }
        val playedScore = candidates.first { it.move == position }.score
        val evalLoss = (bestScore - playedScore).coerceAtLeast(0)
        val bestCandidates = candidates.filter { it.score == bestScore }
        val runnerUpScore = candidates.filter { it.score != bestScore }.maxOfOrNull { it.score }

        // "Brilliant" = the unique move that preserves a winning result, with every
        // alternative giving up a decisively worse outcome — the tic-tac-toe analogue
        // of finding the only move that keeps a forced win alive.
        val wasUniqueSaveMove = evalLoss == 0 && bestCandidates.size == 1 && bestScore > 0 &&
                runnerUpScore != null && (bestScore - runnerUpScore) >= 50

        val annotation = MoveQualityAnalyzer.classify(bestScore, playedScore, wasUniqueSaveMove)
        val accuracy = MoveQualityAnalyzer.accuracyFor(evalLoss)
        val record = MoveRecord(
            ply,
            player,
            position,
            annotation,
            bestScore,
            playedScore,
            evalLoss,
            accuracy
        )
        moveRecords.add(record)
        emit(GameEvent.MoveAnnotated(record))
    }

    /** Publishes the post-game accuracy report and applies the Elo rating update. Called only once, at termination. */
    private suspend fun finalizeGameLocked() {
        val xRecords = moveRecords.filter { it.player == Player.X }
        val oRecords = moveRecords.filter { it.player == Player.O }
        val xAccuracy = if (xRecords.isEmpty()) 100.0 else xRecords.map { it.accuracy }.average()
        val oAccuracy = if (oRecords.isEmpty()) 100.0 else oRecords.map { it.accuracy }.average()
        emit(
            GameEvent.AnalysisCompleted(
                GameReport(
                    moveRecords.toList(),
                    xAccuracy,
                    oAccuracy,
                    status
                )
            )
        )

        val actualScoreX = when (val terminal = status) {
            is GameStatus.Won -> if (terminal.winner == Player.X) 1.0 else 0.0
            GameStatus.Draw -> 0.5
            else -> return // unreachable: finalizeGameLocked is only invoked once status.isTerminal
        }
        val (xResult, oResult) = ratingLedger.recordResult(
            idA = playerIds.getValue(Player.X),
            idB = playerIds.getValue(Player.O),
            actualScoreA = actualScoreX,
            seedRatingA = seedRatingForLocked(Player.X),
            seedRatingB = seedRatingForLocked(Player.O)
        )
        emit(GameEvent.RatingsUpdated(xResult, oResult))
    }

    /** A never-before-seen participant's starting rating: an AI seat's difficulty-implied strength, or a neutral default for humans. */
    private fun seedRatingForLocked(player: Player): Double =
        if (playerTypes[player] == PlayerType.AI) {
            engineConfigs.getValue(player).difficultyLevel.approximateRating
        } else {
            1200.0
        }

    /** Launches an async AI computation for the current player if configured, and applies the result. */
    private fun maybeTriggerAiTurn() {
        aiThinkingJob?.cancel()
        aiThinkingJob = scope.launch {
            val (activePlayer, isAiTurn, snapshotBoard, config) = mutex.withLock {
                Quad(
                    currentPlayer,
                    playerTypes[currentPlayer] == PlayerType.AI && !status.isTerminal,
                    board,
                    engineConfigs.getValue(currentPlayer)
                )
            }
            if (!isAiTurn) return@launch

            mutex.withLock {
                isAiThinking = true
                publishStateLocked()
            }

            try {
                // Add a natural delay so the AI move isn't instantaneous
                delay(600.milliseconds)

                val move = aiEngine.computeBestMove(snapshotBoard, activePlayer, config)
                if (move != null) {
                    mutex.withLock {
                        // Re-validate: state may have changed (undo/reset/import) while AI was thinking.
                        if (currentPlayer == activePlayer && !status.isTerminal && board.isCellEmpty(
                                move.first,
                                move.second
                            )
                        ) {
                            applyMoveLocked(activePlayer, move.first, move.second)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t !is CancellationException) {
                    emit(
                        GameEvent.ErrorOccurred(
                            EngineError.AiComputationFailed(
                                t.message ?: t::class.simpleName ?: "unknown"
                            )
                        )
                    )
                }
            } finally {
                mutex.withLock {
                    isAiThinking = false
                    publishStateLocked()
                }
            }
        }
    }

    private fun snapshot(): GameSnapshot = GameSnapshot(
        board = board,
        status = status,
        currentPlayer = currentPlayer,
        playerXType = playerTypes.getValue(Player.X),
        playerOType = playerTypes.getValue(Player.O),
        playerXId = playerIds.getValue(Player.X),
        playerOId = playerIds.getValue(Player.O),
        moveCount = moveCount,
        isAiThinking = isAiThinking,
        canRedo = redoBoardHistory.isNotEmpty()
    )

    private fun publishStateLocked() {
        val snap = snapshot()
        _state.value = snap
        emit(GameEvent.StateChanged(snap))
    }

    private fun emit(event: GameEvent) {
        _events.tryEmit(event)
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
}