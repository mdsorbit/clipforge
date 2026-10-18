package io.github.rustys90.clipforge.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.rustys90.clipforge.ui.theme.ForgeAccents
import kotlin.math.roundToInt

/**
 * Runway loader: an airplane taxis along a runway as REAL work progresses,
 * then takes off when the job genuinely completes.
 *
 * Visual design mirrors the runway-loader component exactly (track, dashed
 * center line, red fill, top-down airplane, % readout, uppercase stage
 * label) — but progress is driven by the genuine signal (yt-dlp download
 * %, FFmpeg audio-extract %, whisper.cpp inference %) instead of a fake
 * looping timer. The bar only moves when the underlying work moves.
 */

// ---- palette (light mode, matching the component) --------------------------

private val TrackTop = Color(0xFFBAB7B2)
private val TrackBottom = Color(0xFFA09D98)
private val DashWhite = Color(0xFFFFFFFF).copy(alpha = 0.42f)
private val FillStart = Color(0xFF6B0000)
private val FillMid = Color(0xFFBE1C1C)
private val FillEnd = Color(0xFFE03030)
private val BodyTop = Color(0xFFC8C8C8)
private val BodyMid = Color(0xFFDEDEDE)
private val BodyBot = Color(0xFFB4B4B4)
private val WingLight = Color(0xFFD8D8D8)
private val WingDark = Color(0xFF909090)
private val TailGray = Color(0xFFA8A8A8)
private val NoseGray = Color(0xFFD8D8D8)
private val CockpitBlue = Color(0xFF7EC8E8)
private val InkDark = Color(0xFF1C1916)
private val LabelGray = Color(0xFF9E9890)

/** Fraction of the runway the plane may travel before the takeoff flourish. */
private const val WALL = 0.91f

private val PlaneW = 52.dp
private val PlaneH = 33.dp // 46/72 * 52

@Composable
fun RunwayLoader(
    /** Real 0f..1f progress from the underlying work. */
    progress: Float,
    /** Current stage, e.g. "Downloading video…". Shown uppercased. */
    stage: String,
    /** Human ETA from the measured rate, null until trustworthy. */
    eta: String?,
    modifier: Modifier = Modifier,
) {
    val p = progress.coerceIn(0f, 1f)
    val planePct = minOf(p, WALL)

    // Takeoff flourish once the plane genuinely reaches the end of the runway.
    var takingOff by remember { mutableStateOf(false) }
    val takeoffT = remember { Animatable(0f) }
    LaunchedEffect(p) {
        if (p >= WALL && !takingOff) {
            takingOff = true
            takeoffT.animateTo(1f, animationSpec = tween(700, easing = LinearEasing))
        }
    }
    val t = takeoffT.value

    // Engine-glow flicker while taxiing with real momentum (progress > 30%).
    val flicker = rememberInfiniteTransition(label = "engineGlow")
    val glowAlpha by flicker.animateFloat(
        initialValue = 0.3f,
        targetValue = 0.75f,
        animationSpec = infiniteRepeatable(
            animation = tween(200, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "glowAlpha",
    )

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp),
        ) {
            // Runway: track, dashes, red fill, engine glow.
            Canvas(modifier = Modifier.fillMaxWidth().height(44.dp)) {
                val w = size.width
                val h = size.height
                val radius = h / 2f

                drawRoundRect(
                    brush = Brush.verticalGradient(listOf(TrackTop, TrackBottom)),
                    size = Size(w, h),
                    cornerRadius = CornerRadius(radius, radius),
                )
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        listOf(Color.Black.copy(alpha = 0.14f), Color.Transparent),
                        startY = 0f,
                        endY = h * 0.45f,
                    ),
                    size = Size(w, h),
                    cornerRadius = CornerRadius(radius, radius),
                )
                val dashOn = 10.dp.toPx()
                val dashOff = 14.dp.toPx()
                var x = 18.dp.toPx()
                val cy = h / 2f
                val dashEnd = w - 18.dp.toPx()
                while (x < dashEnd) {
                    drawLine(
                        color = DashWhite,
                        start = Offset(x, cy),
                        end = Offset(minOf(x + dashOn, dashEnd), cy),
                        strokeWidth = 2.dp.toPx(),
                    )
                    x += dashOn + dashOff
                }
                if (p > 0.005f) {
                    val fw = (w * p).coerceAtLeast(radius * 2f)
                    drawRoundRect(
                        brush = Brush.horizontalGradient(
                            listOf(FillStart, FillMid, FillEnd),
                            startX = 0f,
                            endX = fw,
                        ),
                        size = Size(fw, h),
                        cornerRadius = CornerRadius(radius, radius),
                    )
                }

                // Engine glow behind the plane while taxiing with momentum.
                if (!takingOff && p > 0.30f) {
                    val planeCx = w * planePct
                    val glowW = minOf(((p - 0.30f) / 0.70f) * 56.dp.toPx(), 56.dp.toPx())
                    if (glowW > 1f) {
                        drawOval(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color(0xFFFF8C14).copy(alpha = 0.30f * glowAlpha),
                                    Color.Transparent,
                                ),
                                center = Offset(planeCx - PlaneW.toPx() / 2f, cy),
                                radius = glowW,
                            ),
                            topLeft = Offset(
                                planeCx - PlaneW.toPx() / 2f - glowW,
                                cy - 11.dp.toPx(),
                            ),
                            size = Size(glowW * 2f, 22.dp.toPx()),
                        )
                    }
                }
            }

            // Airplane on its own layer: takeoff = fly right, grow, fade.
            RunwayPlane(
                planePct = planePct,
                takeoffT = t,
                modifier = Modifier.align(Alignment.CenterStart),
            )
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "${(p * 100).toInt()}",
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontWeight = FontWeight.Bold,
                    fontSize = 28.sp,
                    fontFeatureSettings = "tnum",
                ),
                color = InkDark,
            )
            Text(
                text = if (takingOff) "TAKING OFF!"
                else stage.uppercase().ifBlank { "WORKING" },
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp,
                    letterSpacing = 2.sp,
                ),
                color = LabelGray,
            )
            if (eta != null) {
                Text(
                    text = eta,
                    style = MaterialTheme.typography.bodySmall,
                    color = ForgeAccents.lightGreen,
                )
            }
        }
    }
}

/**
 * The airplane, positioned at [planePct] of the runway width.
 * Needs the parent width, so it measures it and offsets accordingly.
 */
@Composable
private fun RunwayPlane(
    planePct: Float,
    takeoffT: Float,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier = modifier.fillMaxWidth(),
    ) {
        val parentW = constraints.maxWidth.toFloat()
        val density = LocalDensity.current
        val planeWpx = with(density) { PlaneW.toPx() }
        val planeCx = (parentW * planePct).coerceIn(planeWpx * 0.28f, parentW)
        Canvas(
            modifier = Modifier
                .size(PlaneW, PlaneH)
                .offset {
                    IntOffset(
                        (planeCx - planeWpx / 2f).roundToInt(),
                        0,
                    )
                }
                .graphicsLayer {
                    translationX = takeoffT * 120.dp.toPx()
                    scaleX = 1f + takeoffT * 0.8f
                    scaleY = 1f + takeoffT * 0.8f
                    alpha = 1f - takeoffT
                }
                .align(Alignment.CenterStart),
        ) {
            drawAirplane(Offset.Zero, size)
        }
    }
}

/** Draws the top-down airplane (72x46 viewBox) at [topLeft] with [size]. */
private fun DrawScope.drawAirplane(topLeft: Offset, size: Size) {
    val sx = size.width / 72f
    val sy = size.height / 46f
    fun X(x: Float) = topLeft.x + x * sx
    fun Y(y: Float) = topLeft.y + y * sy

    // Soft drop shadow
    drawOval(
        color = Color.Black.copy(alpha = 0.25f),
        topLeft = Offset(X(4f), Y(30f)),
        size = Size(64f * sx, 14f * sy),
    )

    // Wings
    drawPath(
        Path().apply {
            moveTo(X(44f), Y(21f)); lineTo(X(28f), Y(21f))
            lineTo(X(8f), Y(2f)); lineTo(X(18f), Y(0f)); close()
        },
        Brush.linearGradient(
            colors = listOf(WingLight, WingDark),
            start = Offset(X(8f), Y(21f)),
            end = Offset(X(44f), Y(0f)),
        ),
    )
    drawPath(
        Path().apply {
            moveTo(X(44f), Y(25f)); lineTo(X(28f), Y(25f))
            lineTo(X(8f), Y(44f)); lineTo(X(18f), Y(46f)); close()
        },
        Brush.linearGradient(
            colors = listOf(WingLight, WingDark),
            start = Offset(X(8f), Y(25f)),
            end = Offset(X(44f), Y(46f)),
        ),
    )

    // Tail fins
    drawPath(Path().apply {
        moveTo(X(8f), Y(21f)); lineTo(X(2f), Y(14f))
        lineTo(X(6f), Y(14f)); lineTo(X(12f), Y(21f)); close()
    }, TailGray)
    drawPath(Path().apply {
        moveTo(X(8f), Y(25f)); lineTo(X(2f), Y(32f))
        lineTo(X(6f), Y(32f)); lineTo(X(12f), Y(25f)); close()
    }, TailGray)

    // Fuselage
    drawOval(
        brush = Brush.verticalGradient(
            colors = listOf(BodyTop, BodyMid, BodyBot),
            startY = Y(16f),
            endY = Y(30f),
        ),
        topLeft = Offset(X(5f), Y(16f)),
        size = Size(58f * sx, 14f * sy),
    )

    // Nose
    drawPath(Path().apply {
        moveTo(X(61f), Y(19.5f))
        cubicTo(X(66f), Y(21.5f), X(67.5f), Y(23f), X(67f), Y(23f))
        cubicTo(X(67.5f), Y(23f), X(66f), Y(24.5f), X(61f), Y(26.5f))
        lineTo(X(58f), Y(23f))
        close()
    }, NoseGray)

    // Cockpit
    drawOval(
        color = CockpitBlue.copy(alpha = 0.9f),
        topLeft = Offset(X(53f), Y(20f)),
        size = Size(8f * sx, 6f * sy),
    )
}
