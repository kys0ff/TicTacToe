package off.kys.tictactoe.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import off.kys.tictactoe.Coordinate
import off.kys.tictactoe.DifficultyLevel
import off.kys.tictactoe.EngineConfig
import off.kys.tictactoe.GameController
import off.kys.tictactoe.GameEvent
import off.kys.tictactoe.GameStateDto
import off.kys.tictactoe.GameStatus
import off.kys.tictactoe.MoveAnnotation
import off.kys.tictactoe.MoveRecord
import off.kys.tictactoe.Player
import off.kys.tictactoe.PlayerType
import off.kys.tictactoe.RatingUpdateResult
import kotlin.time.Duration.Companion.milliseconds

class GameViewModel(
    val controller: GameController
) : ViewModel() {

    val state = controller.state

    private val _isSettingsOpen = MutableStateFlow(false)
    val isSettingsOpen = _isSettingsOpen.asStateFlow()

    private val _difficulty = MutableStateFlow(DifficultyLevel.UNBEATABLE)
    val difficulty = _difficulty.asStateFlow()

    val evaluation = controller.events
        .transform { event ->
            if (event is GameEvent.EvaluationUpdated) emit(event.evaluation)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val lastMoveAnnotation = controller.events
        .transform { event ->
            when (event) {
                is GameEvent.MoveAnnotated -> emit(event.record)
                is GameEvent.UndoExecuted -> emit(event.lastMoveRecord)
                is GameEvent.StateChanged -> if (event.newState.moveCount == 0) emit(null)
                else -> {}
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val gameReport = controller.events
        .transform { event ->
            if (event is GameEvent.AnalysisCompleted) emit(event.report)
            else if (event is GameEvent.StateChanged && event.newState.moveCount == 0) emit(null)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _playerXRating = MutableStateFlow<RatingUpdateResult?>(null)
    val playerXRating = _playerXRating.asStateFlow()

    private val _playerORating = MutableStateFlow<RatingUpdateResult?>(null)
    val playerORating = _playerORating.asStateFlow()

    private val _playerXType = MutableStateFlow(PlayerType.HUMAN)
    val playerXType = _playerXType.asStateFlow()

    private val _playerOType = MutableStateFlow(PlayerType.AI)
    val playerOType = _playerOType.asStateFlow()

    private val _customDepth = MutableStateFlow(6)
    val customDepth = _customDepth.asStateFlow()

    private val _customRandomness = MutableStateFlow(0.0)
    val customRandomness = _customRandomness.asStateFlow()

    private val _hint = MutableStateFlow<Coordinate?>(null)
    val hint = _hint.asStateFlow()

    private val _activeAnnotation = MutableStateFlow<MoveRecord?>(null)
    val activeAnnotation = _activeAnnotation.asStateFlow()

    init {
        viewModelScope.launch {
            controller.events.collect { event ->
                when (event) {
                    is GameEvent.RatingsUpdated -> {
                        _playerXRating.value = event.playerX
                        _playerORating.value = event.playerO
                    }
                    is GameEvent.ErrorOccurred -> {
                        // Log or handle error
                        println("Game Error: ${event.error.message}")
                    }
                    is GameEvent.MoveAnnotated -> {
                        if (event.record.annotation.symbol.isNotEmpty()) {
                            _activeAnnotation.value = event.record
                            delay(2000.milliseconds)
                            if (_activeAnnotation.value == event.record) {
                                _activeAnnotation.value = null
                            }
                        }
                    }
                    is GameEvent.UndoExecuted -> {
                        _activeAnnotation.value = null
                    }
                    else -> {}
                }
            }
        }
        if (state.value.status == GameStatus.NotStarted) {
            startNewGame()
        }
    }

    fun startNewGame() {
        controller.start(
            playerXType = playerXType.value,
            playerOType = playerOType.value,
            playerXId = if (playerXType.value == PlayerType.HUMAN) "You" else "StockTic X",
            playerOId = if (playerOType.value == PlayerType.HUMAN) "You" else "StockTic O"
        )
        if (playerXType.value == PlayerType.AI) updateAiDifficulty(Player.X, difficulty.value)
        if (playerOType.value == PlayerType.AI) updateAiDifficulty(Player.O, difficulty.value)
    }

    fun updateAiDifficulty(player: Player, level: DifficultyLevel) {
        _difficulty.value = level
        val config = if (level == DifficultyLevel.CUSTOM) {
            EngineConfig(difficultyLevel = level, maxDepth = _customDepth.value, randomnessFactor = _customRandomness.value)
        } else {
            EngineConfig.forDifficulty(level)
        }
        controller.updateEngineConfig(player, config)
    }


    fun updateCustomConfig(depth: Int, randomness: Double) {
        _customDepth.value = depth
        _customRandomness.value = randomness
        if (difficulty.value == DifficultyLevel.CUSTOM) {
            updateAiDifficulty(Player.O, DifficultyLevel.CUSTOM)
        }
    }

    fun setPlayerType(player: Player, type: PlayerType) {
        if (player == Player.X) _playerXType.value = type
        else _playerOType.value = type
        controller.updatePlayerType(player, type)
    }

    fun onCellClick(row: Int, col: Int) {
        val snapshot = state.value
        val currentPlayer = snapshot.currentPlayer
        val isHuman = if (currentPlayer == Player.X) snapshot.playerXType == PlayerType.HUMAN
        else snapshot.playerOType == PlayerType.HUMAN

        if (!isHuman || snapshot.status.isTerminal || snapshot.isAiThinking) return

        viewModelScope.launch {
            controller.submitMove(currentPlayer, row, col)
        }
    }

    fun undo() {
        viewModelScope.launch {
            controller.undoMove()
        }
    }

    fun redo() {
        viewModelScope.launch {
            controller.redoMove()
        }
    }

    fun toggleSettings(open: Boolean) {
        _isSettingsOpen.value = open
    }

    suspend fun exportGame(): String {
        return controller.exportSnapshot().toRawString()
    }

    fun importGame(raw: String) {
        viewModelScope.launch {
            runCatching {
                controller.importSnapshot(GameStateDto.fromRawString(raw))
            }
        }
    }


    fun requestHint() {
        viewModelScope.launch {
            val eval = evaluation.value
            if (eval != null && eval.principalVariation.isNotEmpty()) {
                _hint.value = eval.principalVariation.first()
                delay(3000.milliseconds)
                _hint.value = null
            }
        }
    }
}
