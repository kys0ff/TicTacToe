package off.kys.tictactoe

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Stack

/**
 * Enterprise Game Orchestrator.
 * Manages the game lifecycle, turn transitions, AI integration, and Elo updates.
 */
class GameController(
    private val aiEngine: AiEngine = MinimaxAiEngine(),
    private val ratingLedger: RatingLedger = RatingLedger(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
) {
    private val mutex = Mutex()

    private val _state = MutableStateFlow(GameSnapshot(Board.empty(), GameStatus.NotStarted, Player.X, PlayerType.HUMAN, PlayerType.AI, "Player 1", "AI", 0))
    val state: StateFlow<GameSnapshot> = _state.asStateFlow()

    private val _events = MutableSharedFlow<GameEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<GameEvent> = _events.asSharedFlow()

    private var engineConfigs = mutableMapOf(
        Player.X to EngineConfig.forDifficulty(DifficultyLevel.UNBEATABLE),
        Player.O to EngineConfig.forDifficulty(DifficultyLevel.UNBEATABLE)
    )

    // History for Undo/Redo
    private val history = Stack<Board>()
    private val redoStack = Stack<Board>()
    private val moveRecords = mutableListOf<MoveRecord>()

    fun start(
        playerXType: PlayerType = PlayerType.HUMAN,
        playerOType: PlayerType = PlayerType.AI,
        playerXId: String = "Player X",
        playerOId: String = "Player O",
        boardSize: Int = 3
    ) {
        scope.launch {
            mutex.withLock {
                history.clear()
                redoStack.clear()
                moveRecords.clear()
                val board = Board.empty(boardSize)
                updateState {
                    copy(
                        board = board,
                        status = GameStatus.InProgress,
                        currentPlayer = Player.X,
                        playerXType = playerXType,
                        playerOType = playerOType,
                        playerXId = playerXId,
                        playerOId = playerOId,
                        moveCount = 0,
                        canRedo = false
                    )
                }
                _events.emit(GameEvent.StateChanged(state.value))
                checkTurn()
            }
        }
    }

    suspend fun submitMove(player: Player, row: Int, col: Int) = mutex.withLock {
        val current = _state.value
        if (current.status.isTerminal) return@withLock
        if (current.currentPlayer != player) {
            _events.emit(GameEvent.ErrorOccurred(EngineError.OutOfTurnMove(current.currentPlayer, player)))
            return@withLock
        }
        if (!current.board.isCellEmpty(row, col)) {
            _events.emit(GameEvent.ErrorOccurred(EngineError.InvalidMove(row, col)))
            return@withLock
        }

        executeMove(player, row, col)
    }

    private suspend fun executeMove(player: Player, row: Int, col: Int) {
        val currentBoard = _state.value.board
        val nextBoard = currentBoard.placeMark(row, col, player)
        val nextStatus = BoardEvaluator.checkStatus(nextBoard)

        history.push(currentBoard)
        redoStack.clear()

        // Off-thread analysis for move annotation (if human)
        val isHuman = if (player == Player.X) _state.value.playerXType == PlayerType.HUMAN else _state.value.playerOType == PlayerType.HUMAN
        if (isHuman) {
            annotateMoveAsync(currentBoard, player, row to col)
        }

        updateState {
            copy(
                board = nextBoard,
                status = nextStatus,
                currentPlayer = player.opponent(),
                moveCount = moveCount + 1,
                canRedo = false
            )
        }

        _events.emit(GameEvent.MoveExecuted(player, row to col, nextBoard))
        _events.emit(GameEvent.StateChanged(state.value))

        if (nextStatus.isTerminal) {
            handleGameOver(nextStatus)
        } else {
            checkTurn()
        }

        // Always update evaluation bar after a move
        updateEvaluationAsync(nextBoard, state.value.currentPlayer)
    }

    private suspend fun checkTurn() {
        val current = _state.value
        if (current.status.isTerminal) return

        val isAi = if (current.currentPlayer == Player.X) current.playerXType == PlayerType.AI else current.playerOType == PlayerType.AI
        _events.emit(GameEvent.TurnStarted(current.currentPlayer, isAi))

        if (isAi) {
            triggerAiMove(current.currentPlayer, current.board)
        }
    }

    private fun triggerAiMove(player: Player, board: Board) {
        scope.launch {
            updateState { copy(isAiThinking = true) }
            val config = engineConfigs[player] ?: EngineConfig()
            val move = aiEngine.computeBestMove(board, player, config)
            updateState { copy(isAiThinking = false) }

            if (move != null) {
                mutex.withLock {
                    if (_state.value.currentPlayer == player && !_state.value.status.isTerminal) {
                        executeMove(player, move.first, move.second)
                    }
                }
            } else {
                _events.emit(GameEvent.ErrorOccurred(EngineError.AiComputationFailed("No moves available")))
            }
        }
    }

    private fun annotateMoveAsync(boardBefore: Board, player: Player, move: Coordinate) {
        scope.launch {
            val evalBefore = aiEngine.evaluatePosition(boardBefore, player, player)
            val boardAfter = boardBefore.placeMark(move.first, move.second, player)
            val evalAfter = aiEngine.evaluatePosition(boardAfter, player.opponent(), player)

            val candidates = aiEngine.analyzeCandidateMoves(boardBefore, player)
            val bestScore = candidates.maxOfOrNull { it.score } ?: evalBefore.score
            val isUniqueBest = candidates.count { it.score == bestScore } == 1 && evalAfter.score == bestScore

            val loss = (evalBefore.score - evalAfter.score).coerceAtLeast(0)
            val annotation = MoveQualityAnalyzer.classify(evalBefore.score, evalAfter.score, isUniqueBest)
            val accuracy = MoveQualityAnalyzer.accuracyFor(loss)

            val record = MoveRecord(
                ply = _state.value.moveCount,
                player = player,
                position = move,
                annotation = annotation,
                evalBeforeMove = evalBefore.score,
                evalAfterMove = evalAfter.score,
                evalLoss = loss,
                accuracy = accuracy
            )
            moveRecords.add(record)
            _events.emit(GameEvent.MoveAnnotated(record))
        }
    }

    private fun updateEvaluationAsync(board: Board, activePlayer: Player) {
        scope.launch {
            val eval = aiEngine.evaluatePosition(board, activePlayer, Player.X)
            _events.emit(GameEvent.EvaluationUpdated(eval))
        }
    }

    private suspend fun handleGameOver(status: GameStatus) {
        _events.emit(GameEvent.GameTerminated(status))

        val scoreX = when (status) {
            is GameStatus.Won -> if (status.winner == Player.X) 1.0 else 0.0
            GameStatus.Draw -> 0.5
            else -> 0.0
        }

        val result = ratingLedger.recordResult(
            _state.value.playerXId,
            _state.value.playerOId,
            scoreX,
            seedRatingA = if (_state.value.playerXType == PlayerType.AI) DifficultyLevel.UNBEATABLE.approximateRating else 1200.0,
            seedRatingB = if (_state.value.playerOType == PlayerType.AI) DifficultyLevel.UNBEATABLE.approximateRating else 1200.0
        )

        _events.emit(GameEvent.RatingsUpdated(result.first, result.second))

        // Full game report
        val avgX = moveRecords.filter { it.player == Player.X }.map { it.accuracy }.average().takeIf { !it.isNaN() } ?: 100.0
        val avgO = moveRecords.filter { it.player == Player.O }.map { it.accuracy }.average().takeIf { !it.isNaN() } ?: 100.0
        _events.emit(GameEvent.AnalysisCompleted(GameReport(moveRecords.toList(), avgX, avgO, status)))
    }

    fun undoMove() {
        scope.launch {
            mutex.withLock {
                if (history.isNotEmpty()) {
                    val currentBoard = _state.value.board
                    redoStack.push(currentBoard)
                    val previousBoard = history.pop()

                    // Also undo move record if exists
                    val lastRecord = if (moveRecords.isNotEmpty()) moveRecords.removeAt(moveRecords.size - 1) else null

                    updateState {
                        copy(
                            board = previousBoard,
                            status = GameStatus.InProgress,
                            currentPlayer = currentPlayer.opponent(),
                            moveCount = moveCount - 1,
                            canRedo = true
                        )
                    }
                    _events.emit(GameEvent.UndoExecuted(lastRecord))
                    _events.emit(GameEvent.StateChanged(state.value))
                }
            }
        }
    }

    fun redoMove() {
        scope.launch {
            mutex.withLock {
                if (redoStack.isNotEmpty()) {
                    val currentBoard = _state.value.board
                    history.push(currentBoard)
                    val nextBoard = redoStack.pop()
                    val nextStatus = BoardEvaluator.checkStatus(nextBoard)

                    updateState {
                        copy(
                            board = nextBoard,
                            status = nextStatus,
                            currentPlayer = currentPlayer.opponent(),
                            moveCount = moveCount + 1,
                            canRedo = redoStack.isNotEmpty()
                        )
                    }
                    _events.emit(GameEvent.StateChanged(state.value))

                    if (nextStatus.isTerminal) {
                        handleGameOver(nextStatus)
                    } else {
                        checkTurn()
                    }
                }
            }
        }
    }

    fun updateEngineConfig(player: Player, config: EngineConfig) {
        engineConfigs[player] = config
    }

    fun updatePlayerType(player: Player, type: PlayerType) {
        scope.launch {
            mutex.withLock {
                updateState {
                    if (player == Player.X) copy(playerXType = type) else copy(playerOType = type)
                }
                checkTurn()
            }
        }
    }

    fun exportSnapshot(): GameStateDto {
        val s = _state.value
        return GameStateDto(
            boardData = s.board.serialize(),
            currentPlayer = s.currentPlayer,
            playerXType = s.playerXType,
            playerOType = s.playerOType,
            playerXId = s.playerXId,
            playerOId = s.playerOId,
            status = s.status
        )
    }

    suspend fun importSnapshot(dto: GameStateDto) = mutex.withLock {
        val board = Board.deserialize(dto.boardData)
        history.clear()
        redoStack.clear()
        moveRecords.clear()
        updateState {
            copy(
                board = board,
                currentPlayer = dto.currentPlayer,
                playerXType = dto.playerXType,
                playerOType = dto.playerOType,
                playerXId = dto.playerXId,
                playerOId = dto.playerOId,
                status = dto.status,
                moveCount = board.serialize().count { it == 'X' || it == 'O' },
                canRedo = false
            )
        }
        _events.emit(GameEvent.StateChanged(state.value))
        checkTurn()
    }

    // Editor specific
    suspend fun editCell(row: Int, col: Int, state: CellState) = mutex.withLock {
        val newBoard = _state.value.board.setCell(row, col, state)
        updateState { copy(board = newBoard, status = BoardEvaluator.checkStatus(newBoard)) }
        _events.emit(GameEvent.StateChanged(_state.value))
    }

    suspend fun setTurn(player: Player) = mutex.withLock {
        updateState { copy(currentPlayer = player) }
        _events.emit(GameEvent.StateChanged(_state.value))
    }

    suspend fun reset() = mutex.withLock {
        val board = Board.empty(_state.value.board.size)
        history.clear()
        redoStack.clear()
        moveRecords.clear()
        updateState {
            copy(
                board = board,
                status = GameStatus.InProgress,
                currentPlayer = Player.X,
                moveCount = 0,
                canRedo = false
            )
        }
        _events.emit(GameEvent.StateChanged(_state.value))
        checkTurn()
    }

    private inline fun updateState(crossinline block: GameSnapshot.() -> GameSnapshot) {
        _state.update { it.block() }
    }
}
