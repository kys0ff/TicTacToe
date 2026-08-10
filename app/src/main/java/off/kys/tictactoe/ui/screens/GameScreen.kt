package off.kys.tictactoe.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import kotlinx.coroutines.launch
import off.kys.tictactoe.DifficultyLevel
import off.kys.tictactoe.GameStatus
import off.kys.tictactoe.Player
import off.kys.tictactoe.PlayerType
import off.kys.tictactoe.PositionEvaluation
import off.kys.tictactoe.RatingUpdateResult
import off.kys.tictactoe.ui.components.TicTacToeBoard
import off.kys.tictactoe.viewmodel.GameViewModel
import org.koin.androidx.compose.koinViewModel

class GameScreen : Screen {
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val viewModel = koinViewModel<GameViewModel>()
        val state by viewModel.state.collectAsState()
        val eval by viewModel.evaluation.collectAsState()
        val report by viewModel.gameReport.collectAsState()
        val xRating by viewModel.playerXRating.collectAsState()
        val oRating by viewModel.playerORating.collectAsState()
        val hint by viewModel.hint.collectAsState()
        val activeAnnotation by viewModel.activeAnnotation.collectAsState()
        val isSettingsOpen by viewModel.isSettingsOpen.collectAsState()
        val difficulty by viewModel.difficulty.collectAsState()
        val playerXType by viewModel.playerXType.collectAsState()
        val playerOType by viewModel.playerOType.collectAsState()
        val customDepth by viewModel.customDepth.collectAsState()
        val customRandomness by viewModel.customRandomness.collectAsState()

        val sheetState = rememberModalBottomSheetState()
        val scope = rememberCoroutineScope()
        val clipboard = LocalClipboardManager.current

        Scaffold(
            topBar = {
                CenterAlignedTopAppBar(
                    title = {
                        Text(
                            text = "TIC TAC TOE",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 1.5.sp
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = { navigator.pop() }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Back"
                            )
                        }
                    },
                    actions = {
                        IconButton(onClick = { viewModel.toggleSettings(true) }) {
                            Icon(
                                imageVector = Icons.Rounded.Settings,
                                contentDescription = "Settings"
                            )
                        }
                        IconButton(onClick = { viewModel.startNewGame() }) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Reset"
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                )
            }
        ) { padding ->
            if (isSettingsOpen) {
                ModalBottomSheet(
                    onDismissRequest = { viewModel.toggleSettings(false) },
                    sheetState = sheetState
                ) {
                    SettingsSheet(
                        currentDifficulty = difficulty,
                        playerXType = playerXType,
                        playerOType = playerOType,
                        customDepth = customDepth,
                        customRandomness = customRandomness,
                        onDifficultyChange = { viewModel.updateAiDifficulty(Player.O, it) },
                        onPlayerTypeChange = { p, t -> viewModel.setPlayerType(p, t) },
                        onCustomConfigChange = { d, r -> viewModel.updateCustomConfig(d, r) },
                        onShare = {
                            scope.launch {
                                val snapshot = viewModel.exportGame()
                                clipboard.setText(AnnotatedString(snapshot))
                                viewModel.toggleSettings(false)
                            }
                        },
                        onImport = {
                            clipboard.getText()?.text?.let {
                                viewModel.importGame(it)
                                viewModel.toggleSettings(false)
                            }
                        }
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Live Engine Evaluation Bar
                EvalBar(eval?.winProbability ?: 0.5, eval)

                Spacer(modifier = Modifier.height(12.dp))

                // Status Info Header
                StatusCard(state.status, state.currentPlayer, state.isAiThinking)

                // Post-Game Analytics
                AnimatedVisibility(
                    visible = state.status.isTerminal && report != null,
                    enter = fadeIn(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    report?.let {
                        GameReviewCard(it, xRating, oRating)
                    }
                }

                Spacer(modifier = Modifier.weight(1f))

                // Game Board Canvas Container
                Card(
                    modifier = Modifier.sizeIn(maxWidth = 400.dp),
                    shape = MaterialTheme.shapes.extraLarge,
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                ) {
                    Box(
                        modifier = Modifier.padding(16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        TicTacToeBoard(
                            board = state.board,
                            onCellClick = { r, c -> viewModel.onCellClick(r, c) },
                            winLine = (state.status as? GameStatus.Won)?.line,
                            hint = hint,
                            activeAnnotation = activeAnnotation
                        )
                    }
                }

                Spacer(modifier = Modifier.weight(1f))

                // Bottom Game Control Buttons
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainer
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp, horizontal = 12.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ControlButton(
                            icon = Icons.AutoMirrored.Rounded.Undo,
                            label = "Undo",
                            enabled = state.moveCount > 0
                        ) { viewModel.undo() }

                        ControlButton(
                            icon = Icons.AutoMirrored.Rounded.Redo,
                            label = "Redo",
                            enabled = state.canRedo
                        ) { viewModel.redo() }

                        ControlButton(
                            icon = Icons.Rounded.Lightbulb,
                            label = "Hint",
                            enabled = !state.status.isTerminal && !state.isAiThinking
                        ) { viewModel.requestHint() }
                    }
                }
            }
        }
    }

    @Composable
    private fun EvalBar(winProb: Double, eval: PositionEvaluation?) {
        val animatedProb by animateFloatAsState(
            targetValue = winProb.toFloat(),
            animationSpec = tween(durationMillis = 400),
            label = "evalBarAnimation"
        )

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            tonalElevation = 1.dp
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "EVAL: ${eval?.toDisplayString() ?: "0.0"}",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Black,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        letterSpacing = 1.sp
                    )
                    Text(
                        text = "${(winProb * 100).toInt()}% X ADVANTAGE",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Black,
                        color = MaterialTheme.colorScheme.primary,
                        letterSpacing = 1.sp
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .clip(MaterialTheme.shapes.extraSmall)
                        .background(MaterialTheme.colorScheme.secondaryContainer)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(animatedProb)
                            .background(MaterialTheme.colorScheme.primary)
                    )
                }
            }
        }
    }

    @Composable
    private fun SettingsSheet(
        currentDifficulty: DifficultyLevel,
        playerXType: PlayerType,
        playerOType: PlayerType,
        customDepth: Int,
        customRandomness: Double,
        onDifficultyChange: (DifficultyLevel) -> Unit,
        onPlayerTypeChange: (Player, PlayerType) -> Unit,
        onCustomConfigChange: (Int, Double) -> Unit,
        onShare: () -> Unit,
        onImport: () -> Unit
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Text(
                text = "MATCH CONFIGURATION",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Black,
                letterSpacing = 1.2.sp
            )

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                FilledTonalButton(
                    onClick = onShare,
                    modifier = Modifier.weight(1f),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Share Game", fontWeight = FontWeight.Bold)
                }

                OutlinedButton(
                    onClick = onImport,
                    modifier = Modifier.weight(1f),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentPaste,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Import", fontWeight = FontWeight.Bold)
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = "PLAYER X TYPE",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.outline
            )
            Spacer(modifier = Modifier.height(8.dp))
            PlayerTypeSegmentedRow(
                selectedType = playerXType,
                onTypeSelected = { onPlayerTypeChange(Player.X, it) }
            )

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = "PLAYER O TYPE",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.outline
            )
            Spacer(modifier = Modifier.height(8.dp))
            PlayerTypeSegmentedRow(
                selectedType = playerOType,
                onTypeSelected = { onPlayerTypeChange(Player.O, it) }
            )

            Spacer(modifier = Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = "AI ENGINE DIFFICULTY",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.outline
            )
            Spacer(modifier = Modifier.height(8.dp))

            DifficultyLevel.entries.forEach { level ->
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(MaterialTheme.shapes.medium)
                        .clickable { onDifficultyChange(level) },
                    color = if (level == currentDifficulty) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = level == currentDifficulty,
                            onClick = null
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = level.name,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            if (currentDifficulty == DifficultyLevel.CUSTOM) {
                Spacer(modifier = Modifier.height(16.dp))
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "CUSTOM ENGINE PARAMS",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Black,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Search Depth: $customDepth",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold
                        )
                        Slider(
                            value = customDepth.toFloat(),
                            onValueChange = { onCustomConfigChange(it.toInt(), customRandomness) },
                            valueRange = 1f..9f,
                            steps = 7
                        )
                        Text(
                            text = "Randomness Error: ${(customRandomness * 100).toInt()}%",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold
                        )
                        Slider(
                            value = customRandomness.toFloat(),
                            onValueChange = { onCustomConfigChange(customDepth, it.toDouble()) },
                            valueRange = 0f..1f
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    @Composable
    private fun PlayerTypeSegmentedRow(
        selectedType: PlayerType,
        onTypeSelected: (PlayerType) -> Unit
    ) {
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            PlayerType.entries.forEachIndexed { index, type ->
                SegmentedButton(
                    selected = selectedType == type,
                    onClick = { onTypeSelected(type) },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = PlayerType.entries.size
                    )
                ) {
                    Text(text = type.name, fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    @Composable
    private fun GameReviewCard(
        report: off.kys.tictactoe.GameReport,
        xRating: RatingUpdateResult?,
        oRating: RatingUpdateResult?
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.tertiaryContainer
            ),
            shape = MaterialTheme.shapes.large
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "POST-MATCH ANALYSIS",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Black,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    letterSpacing = 1.2.sp
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceAround
                ) {
                    AccuracyInfo("X (You)", report.playerXAccuracy, xRating)
                    AccuracyInfo("O (AI)", report.playerOAccuracy, oRating)
                }
            }
        }
    }

    @Composable
    private fun AccuracyInfo(label: String, accuracy: Double, rating: RatingUpdateResult?) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.8f)
            )
            Text(
                text = "${accuracy.toInt()}%",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Black,
                color = MaterialTheme.colorScheme.onTertiaryContainer
            )
            rating?.let {
                Text(
                    text = "${it.after.rating.toInt()} (${if (it.delta >= 0) "+" else ""}${it.delta.toInt()})",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = if (it.delta >= 0) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    }
                )
            }
        }
    }

    @Composable
    private fun StatusCard(status: GameStatus, currentPlayer: Player, isThinking: Boolean) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = MaterialTheme.shapes.large,
            tonalElevation = 1.dp
        ) {
            Row(
                modifier = Modifier
                    .padding(16.dp)
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                if (isThinking && !status.isTerminal) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.5.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = "AI THINKING...",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 1.2.sp
                    )
                } else {
                    val statusText = when (status) {
                        is GameStatus.InProgress -> "TURN: PLAYER $currentPlayer"
                        is GameStatus.Won -> "WINNER: PLAYER ${status.winner}!"
                        is GameStatus.Draw -> "GAME DRAW!"
                        else -> "READY"
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 1.2.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }

    @Composable
    private fun ControlButton(
        icon: ImageVector,
        label: String,
        enabled: Boolean = true,
        onClick: () -> Unit
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 4.dp)
        ) {
            FilledTonalIconButton(
                onClick = onClick,
                enabled = enabled,
                modifier = Modifier.size(48.dp),
                shape = MaterialTheme.shapes.medium
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = label.uppercase(),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                }
            )
        }
    }
}