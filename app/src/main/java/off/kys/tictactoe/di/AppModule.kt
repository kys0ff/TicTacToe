package off.kys.tictactoe.di

import off.kys.tictactoe.GameController
import off.kys.tictactoe.viewmodel.EditorViewModel
import off.kys.tictactoe.viewmodel.GameViewModel
import org.koin.androidx.viewmodel.dsl.viewModel
import org.koin.dsl.module

val appModule = module {
    single { GameController() }
    viewModel { GameViewModel(get()) }
    viewModel { EditorViewModel(get()) }
}
