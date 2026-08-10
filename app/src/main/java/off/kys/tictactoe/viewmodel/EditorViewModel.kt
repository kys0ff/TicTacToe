package off.kys.tictactoe.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import off.kys.tictactoe.*

class EditorViewModel(
    val controller: GameController
) : ViewModel() {

    val state = controller.state
    val evaluation = controller.events
        .map { event ->
            if (event is GameEvent.EvaluationUpdated) event.evaluation else null
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun onCellClick(row: Int, col: Int) {
        val currentState = state.value.board.get(row, col)
        val nextState = when (currentState) {
            CellState.EMPTY -> CellState.X
            CellState.X -> CellState.O
            CellState.O -> CellState.EMPTY
        }
        viewModelScope.launch {
            controller.editCell(row, col, nextState)
        }
    }

    fun setTurn(player: Player) {
        viewModelScope.launch {
            controller.setTurn(player)
        }
    }

    fun clear() {
        viewModelScope.launch {
            controller.reset()
        }
    }

    suspend fun exportPosition(): String {
        return controller.exportSnapshot().toRawString()
    }
}
