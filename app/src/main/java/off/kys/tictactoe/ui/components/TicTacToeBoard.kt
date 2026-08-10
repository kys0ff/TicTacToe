package off.kys.tictactoe.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import off.kys.tictactoe.Board
import off.kys.tictactoe.CellState
import off.kys.tictactoe.Coordinate
import off.kys.tictactoe.MoveAnnotation
import off.kys.tictactoe.MoveRecord

@Composable
fun TicTacToeBoard(
    board: Board,
    onCellClick: (row: Int, col: Int) -> Unit,
    modifier: Modifier = Modifier,
    winLine: List<Coordinate>? = null,
    hint: Coordinate? = null,
    activeAnnotation: MoveRecord? = null
) {
    val size = board.size
    val lineColor = MaterialTheme.colorScheme.outlineVariant
    val xColor = MaterialTheme.colorScheme.primary
    val oColor = MaterialTheme.colorScheme.secondary
    val winColor = MaterialTheme.colorScheme.tertiary
    val hintColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)

    val infiniteTransition = rememberInfiniteTransition(label = "hintPulse")
    val hintAlpha by infiniteTransition.animateFloat(
        initialValue = 0.2f,
        targetValue = 0.6f,
        animationSpec = infiniteRepeatable(
            animation = tween(1000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "hintAlpha"
    )

    BoxWithConstraints(modifier = modifier.aspectRatio(1f)) {
        val cellSize = maxWidth / size

        val cellScales = remember(size) {
            List(size) { List(size) { Animatable(0f) } }
        }

        for (r in 0 until size) {
            for (c in 0 until size) {
                val isFilled = board.get(r, c) != CellState.EMPTY
                LaunchedEffect(isFilled) {
                    if (isFilled) {
                        cellScales[r][c].animateTo(
                            targetValue = 1f,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                stiffness = Spring.StiffnessLow
                            )
                        )
                    } else {
                        cellScales[r][c].snapTo(0f)
                    }
                }
            }
        }

        // Canvas Rendering Layer
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cellPx = cellSize.toPx()

            // Grid Lines
            for (i in 1 until size) {
                val pos = i * cellPx
                drawLine(
                    color = lineColor,
                    start = Offset(pos, 0f),
                    end = Offset(pos, size * cellPx),
                    strokeWidth = 3.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = lineColor,
                    start = Offset(0f, pos),
                    end = Offset(size * cellPx, pos),
                    strokeWidth = 3.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }

            // AI Hint Target
            hint?.let { (r, c) ->
                drawRect(
                    color = hintColor.copy(alpha = hintAlpha),
                    topLeft = Offset(c * cellPx, r * cellPx),
                    size = Size(cellPx, cellPx)
                )
            }

            // X and O Symbols
            for (r in 0 until size) {
                for (c in 0 until size) {
                    val cell = board.get(r, c)
                    val scale = cellScales[r][c].value
                    if (scale <= 0f) continue

                    val center = Offset(c * cellPx + cellPx / 2f, r * cellPx + cellPx / 2f)
                    val padding = cellPx * 0.22f
                    val innerSize = (cellPx - padding * 2f) * scale

                    when (cell) {
                        CellState.X -> {
                            val stroke = 8.dp.toPx() * scale
                            drawLine(
                                color = xColor,
                                start = Offset(center.x - innerSize / 2f, center.y - innerSize / 2f),
                                end = Offset(center.x + innerSize / 2f, center.y + innerSize / 2f),
                                strokeWidth = stroke,
                                cap = StrokeCap.Round
                            )
                            drawLine(
                                color = xColor,
                                start = Offset(center.x + innerSize / 2f, center.y - innerSize / 2f),
                                end = Offset(center.x - innerSize / 2f, center.y + innerSize / 2f),
                                strokeWidth = stroke,
                                cap = StrokeCap.Round
                            )
                        }
                        CellState.O -> {
                            drawCircle(
                                color = oColor,
                                center = center,
                                radius = innerSize / 2f,
                                style = Stroke(width = 8.dp.toPx() * scale)
                            )
                        }
                        CellState.EMPTY -> {}
                    }
                }
            }

            // Win Line Overlay
            winLine?.let { line ->
                if (line.size >= 2) {
                    val startCell = line.first()
                    val endCell = line.last()
                    val start = Offset(startCell.second * cellPx + cellPx / 2f, startCell.first * cellPx + cellPx / 2f)
                    val end = Offset(endCell.second * cellPx + cellPx / 2f, endCell.first * cellPx + cellPx / 2f)

                    drawLine(
                        color = winColor,
                        start = start,
                        end = end,
                        strokeWidth = 10.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }
        }

        // Material 3 Styled Move Quality Annotation Badge Overlay
        AnimatedVisibility(
            visible = activeAnnotation != null,
            enter = scaleIn(animationSpec = spring(stiffness = Spring.StiffnessMediumLow)) + fadeIn(),
            exit = scaleOut() + fadeOut()
        ) {
            activeAnnotation?.let { record ->
                if (record.annotation.symbol.isNotEmpty()) {
                    val (r, c) = record.position
                    val style = getAnnotationStyle(record.annotation)
                    val badgeSize = cellSize * 0.36f

                    Surface(
                        modifier = Modifier
                            .size(badgeSize)
                            .offset(
                                x = cellSize * (c + 1) - badgeSize * 0.85f,
                                y = cellSize * r - badgeSize * 0.15f
                            ),
                        shape = CircleShape,
                        color = style.containerColor,
                        contentColor = style.contentColor,
                        shadowElevation = 4.dp,
                        tonalElevation = 2.dp
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .border(
                                    width = 1.5.dp,
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    shape = CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = record.annotation.symbol,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Black,
                                fontSize = (badgeSize.value * 0.48f).sp,
                                letterSpacing = (-0.5).sp
                            )
                        }
                    }
                }
            }
        }

        // Invisible Touch Target Grid
        Column(modifier = Modifier.fillMaxSize()) {
            for (r in 0 until size) {
                Row(modifier = Modifier.weight(1f)) {
                    for (c in 0 until size) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) { onCellClick(r, c) }
                        )
                    }
                }
            }
        }
    }
}

// Material 3 Color Style Mapping
private data class AnnotationStyle(
    val containerColor: Color,
    val contentColor: Color
)

@Composable
private fun getAnnotationStyle(annotation: MoveAnnotation): AnnotationStyle {
    val isDark = MaterialTheme.colorScheme.background.red < 0.5f // Simple dark theme detection check

    return when (annotation) {
        MoveAnnotation.BRILLIANT -> AnnotationStyle(
            containerColor = if (isDark) Color(0xFF1B5E20) else Color(0xFFC8E6C9),
            contentColor = if (isDark) Color(0xFFA5D6A7) else Color(0xFF1B5E20)
        )
        MoveAnnotation.BEST -> AnnotationStyle(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        )
        MoveAnnotation.EXCELLENT -> AnnotationStyle(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        )
        MoveAnnotation.GOOD -> AnnotationStyle(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurface
        )
        MoveAnnotation.INACCURACY -> AnnotationStyle(
            containerColor = if (isDark) Color(0xFFF57F17) else Color(0xFFFFECB3),
            contentColor = if (isDark) Color(0xFFFFF8E1) else Color(0xFFE65100)
        )
        MoveAnnotation.MISTAKE -> AnnotationStyle(
            containerColor = if (isDark) Color(0xFFE65100) else Color(0xFFFFE0B2),
            contentColor = if (isDark) Color(0xFFFFF3E0) else Color(0xFFBF360C)
        )
        MoveAnnotation.BLUNDER -> AnnotationStyle(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer
        )
    }
}