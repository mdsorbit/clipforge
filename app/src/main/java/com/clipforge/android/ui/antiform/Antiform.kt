package com.clipforge.android.ui.antiform

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clipforge.android.ui.theme.Anton
import com.clipforge.android.ui.theme.ArchivoBlack
import com.clipforge.android.ui.theme.Caveat
import com.clipforge.android.ui.theme.DmSerifDisplay
import com.clipforge.android.ui.theme.SpaceMono
import com.clipforge.android.ui.theme.SpecialElite
import com.clipforge.android.ui.theme.ZineColors
import kotlin.math.abs
import kotlin.random.Random
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------
// Ransom-note logotype: every letter a different face, rotated 1-3 degrees,
// some in knockout chips (ink / red / chart).
// ---------------------------------------------------------------------------

private data class RansomLetter(
    val char: Char,
    val style: TextStyle,
    val rotation: Float,
    /** null = bare letter; else chip background color */
    val chip: Color?,
    val chipText: Color,
)

private val RANSOM_SPECS: List<RansomLetter> = listOf(
    RansomLetter('C', TextStyle(fontFamily = ArchivoBlack, fontSize = 40.sp), -2.5f, ZineColors.ink, ZineColors.paper),
    RansomLetter('L', TextStyle(fontFamily = DmSerifDisplay, fontSize = 42.sp, fontStyle = FontStyle.Italic), 1.8f, null, ZineColors.ink),
    RansomLetter('I', TextStyle(fontFamily = SpecialElite, fontSize = 38.sp), -1.2f, ZineColors.red, ZineColors.paper),
    RansomLetter('P', TextStyle(fontFamily = Anton, fontSize = 44.sp), 2.8f, null, ZineColors.ink),
    RansomLetter('F', TextStyle(fontFamily = SpaceMono, fontWeight = FontWeight.Bold, fontSize = 38.sp), -2.0f, ZineColors.chart, ZineColors.ink),
    RansomLetter('O', TextStyle(fontFamily = DmSerifDisplay, fontSize = 42.sp), 1.5f, null, ZineColors.ink),
    RansomLetter('R', TextStyle(fontFamily = Anton, fontSize = 44.sp), -1.6f, ZineColors.ink, ZineColors.paper),
    RansomLetter('G', TextStyle(fontFamily = SpecialElite, fontSize = 38.sp), 2.2f, null, ZineColors.ink),
    RansomLetter('E', TextStyle(fontFamily = ArchivoBlack, fontSize = 40.sp), -2.8f, ZineColors.red, ZineColors.paper),
)

@Composable
fun RansomLogo(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        RANSOM_SPECS.forEach { spec ->
            val letter = @Composable {
                Text(
                    text = spec.char.toString(),
                    style = spec.style,
                    color = spec.chipText,
                    modifier = Modifier.rotate(spec.rotation),
                )
            }
            if (spec.chip != null) {
                Box(
                    modifier = Modifier
                        .rotate(spec.rotation * 0.6f)
                        .background(spec.chip)
                        .padding(horizontal = 3.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) { letter() }
            } else {
                Box(contentAlignment = Alignment.Center) { letter() }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Section: 4px ink bottom border. No soft dividers, ever.
// ---------------------------------------------------------------------------

@Composable
fun ZineSection(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .border(width = 0.dp, color = Color.Transparent)
    ) {
        content()
        Spacer(modifier = Modifier.height(16.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .background(ZineColors.ink)
        )
        Spacer(modifier = Modifier.height(16.dp))
    }
}

// ---------------------------------------------------------------------------
// Stamp: red 3px border, red mono uppercase, rotated.
// ---------------------------------------------------------------------------

@Composable
fun Stamp(
    text: String,
    modifier: Modifier = Modifier,
    rotation: Float = -3f,
) {
    Text(
        text = text.uppercase(),
        style = TextStyle(
            fontFamily = SpaceMono,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp,
            letterSpacing = 0.2.sp,
        ),
        color = ZineColors.red,
        modifier = modifier
            .rotate(rotation)
            .border(3.dp, ZineColors.red)
            .padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

// ---------------------------------------------------------------------------
// Knockout chips: flat, no radius. ink/paper, red/paper, chart/ink.
// ---------------------------------------------------------------------------

enum class KnockoutKind(val bg: Color, val fg: Color) {
    INK(ZineColors.ink, ZineColors.paper),
    RED(ZineColors.red, ZineColors.paper),
    CHART(ZineColors.chart, ZineColors.ink),
}

@Composable
fun Knockout(
    text: String,
    kind: KnockoutKind = KnockoutKind.INK,
    modifier: Modifier = Modifier,
    rotation: Float = 0f,
) {
    Text(
        text = text,
        style = TextStyle(
            fontFamily = SpaceMono,
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp,
            letterSpacing = 0.15.sp,
        ),
        color = kind.fg,
        modifier = modifier
            .rotate(rotation)
            .background(kind.bg)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

// ---------------------------------------------------------------------------
// Circular seal: red 3px border, micro-caps text, rotated.
// ---------------------------------------------------------------------------

@Composable
fun Seal(
    text: String,
    modifier: Modifier = Modifier,
    size: Dp = 120.dp,
    rotation: Float = 8f,
) {
    Box(
        modifier = modifier
            .size(size)
            .rotate(rotation)
            .border(3.dp, ZineColors.red, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text.uppercase(),
            style = TextStyle(
                fontFamily = SpaceMono,
                fontWeight = FontWeight.Bold,
                fontSize = 9.sp,
                letterSpacing = 0.15.sp,
                lineHeight = 12.sp,
            ),
            color = ZineColors.red,
            modifier = Modifier.padding(14.dp),
        )
    }
}

// ---------------------------------------------------------------------------
// Torn edge shapes: three jagged hand-torn polygon variants (torn-a/b/c).
// ---------------------------------------------------------------------------

/** Shared jagged-edge path builder; variant changes tooth depth/count. */
private fun tornPath(
    w: Float, h: Float, seed: Long,
    topTeeth: Int, sideTeeth: Int, depth: Float,
): Path {
    val rnd = Random(seed)
    val path = Path()
    path.moveTo(0f, h * depth * rnd.nextFloat())
    for (i in 1..topTeeth) {
        path.lineTo(w * i / topTeeth, h * depth * rnd.nextFloat())
    }
    for (i in 1..sideTeeth) {
        path.lineTo(w - w * depth * rnd.nextFloat(), h * i / sideTeeth)
    }
    for (i in topTeeth downTo 0) {
        path.lineTo(w * i / topTeeth, h - h * depth * rnd.nextFloat())
    }
    for (i in sideTeeth downTo 0) {
        path.lineTo(w * depth * rnd.nextFloat(), h * i / sideTeeth)
    }
    path.close()
    return path
}

abstract class BaseTornShape(
    private val seed: Long,
    private val topTeeth: Int,
    private val sideTeeth: Int,
    private val depth: Float,
) : Shape {
    override fun createOutline(
        size: androidx.compose.ui.geometry.Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): androidx.compose.ui.graphics.Outline =
        androidx.compose.ui.graphics.Outline.Generic(
            tornPath(size.width, size.height, seed, topTeeth, sideTeeth, depth)
        )
}

/** torn-a: fine teeth, shallow bite. */
class TornShapeA(seed: Long = 0L) : BaseTornShape(seed, 14, 10, 0.05f)
/** torn-b: coarse teeth, deep bite. */
class TornShapeB(seed: Long = 0L) : BaseTornShape(seed, 9, 7, 0.09f)
/** torn-c: mixed teeth, medium bite. */
class TornShapeC(seed: Long = 0L) : BaseTornShape(seed, 18, 12, 0.03f)

/** Default torn shape (variant A). */
class TornShape(seed: Long = 0L) : BaseTornShape(seed, 14, 10, 0.05f)

// ---------------------------------------------------------------------------
// Tape strip: 80x26px translucent, faint ribbing, tiny shadow. Photo corners.
// ---------------------------------------------------------------------------

@Composable
fun TapeStrip(
    modifier: Modifier = Modifier,
    rotation: Float = -18f,
    width: Dp = 80.dp,
) {
    Box(
        modifier = modifier
            .width(width)
            .height(26.dp)
            .rotate(rotation)
            .shadow(1.dp, clip = false)
            .background(ZineColors.tape)
    ) {
        // faint ribbing: repeating diagonal lines
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            var x = -h
            while (x < w + h) {
                drawLine(
                    color = Color.Black.copy(alpha = 0.06f),
                    start = Offset(x, 0f),
                    end = Offset(x + h, h),
                    strokeWidth = 1.5f * density,
                )
                x += 7f * density
            }
        }
    }
}

// ---------------------------------------------------------------------------
// TornPhoto: white mount + torn clip + xerox grayscale + tape + tilt + shadow.
// ---------------------------------------------------------------------------

private val xeroxMatrix = ColorMatrix().apply { setToSaturation(0f) }

@Composable
fun TornPhoto(
    drawableRes: Int,
    modifier: Modifier = Modifier,
    seed: Long = 0L,
    rotation: Float = -3f,
    tapeRotation: Float = -18f,
    contentDescription: String? = null,
) {
    // Cycle through the three torn variants by seed.
    val tornShape = remember(seed) {
        when ((seed % 3).toInt()) {
            0 -> TornShapeA(seed)
            1 -> TornShapeB(seed)
            else -> TornShapeC(seed)
        }
    }
    Box(
        modifier = modifier
            .rotate(rotation)
            .shadow(
                elevation = 20.dp,
                clip = false,
                ambientColor = Color.Black.copy(alpha = 0.35f),
                spotColor = Color.Black.copy(alpha = 0.35f),
            )
            .background(ZineColors.white)
            .padding(8.dp),
    ) {
        Image(
            painter = painterResource(id = drawableRes),
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            colorFilter = ColorFilter.colorMatrix(xeroxMatrix),
            modifier = Modifier
                .fillMaxSize()
                .clip(tornShape),
        )
        TapeStrip(
            rotation = tapeRotation,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .offset(y = (-14).dp),
        )
    }
}

// ---------------------------------------------------------------------------
// Grain overlay: fixed fractal-noise-ish layer, multiply, ~0.18 alpha.
// Drawn as random dark speckles on a Canvas.
// ---------------------------------------------------------------------------

@Composable
fun GrainOverlay(modifier: Modifier = Modifier) {
    val speckles = remember {
        val rnd = Random(1337L)
        List(900) {
            Triple(rnd.nextFloat(), rnd.nextFloat(), rnd.nextFloat() * 0.5f + 0.1f)
        }
    }
    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        for ((fx, fy, a) in speckles) {
            drawCircle(
                color = Color.Black.copy(alpha = 0.18f * a),
                radius = (1f + 2f * a) * density,
                center = Offset(fx * w, fy * h),
                blendMode = BlendMode.Multiply,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Zine button: flat, NO radius, knockout styling.
// ---------------------------------------------------------------------------

@Composable
fun ZineButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: KnockoutKind = KnockoutKind.RED,
    enabled: Boolean = true,
) {
    Box(
        modifier = modifier
            .background(if (enabled) kind.bg else ZineColors.ink.copy(alpha = 0.35f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text.uppercase(),
            style = TextStyle(
                fontFamily = ArchivoBlack,
                fontSize = 15.sp,
                letterSpacing = 0.08.sp,
            ),
            color = kind.fg,
        )
    }
}

@Composable
fun ZineOutlineButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Box(
        modifier = modifier
            .border(3.dp, ZineColors.ink)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text.uppercase(),
            style = TextStyle(
                fontFamily = SpaceMono,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                letterSpacing = 0.12.sp,
            ),
            color = ZineColors.ink,
        )
    }
}

// ---------------------------------------------------------------------------
// Zine entrance: elements shuffle in from random x/y/rotation with a
// springy overshoot (back.out feel) — tossed, never smooth-eased.
// ---------------------------------------------------------------------------

@Composable
fun ZineEntrance(
    index: Int = 0,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val rnd = remember(index) { Random(index * 7919L + 13L) }
    val targetX = remember { (rnd.nextFloat() - 0.5f) * 120f }
    val targetY = remember { (rnd.nextFloat() - 0.5f) * 90f }
    val targetRot = remember { (rnd.nextFloat() - 0.5f) * 14f }
    val offsetX = remember { androidx.compose.animation.core.Animatable(targetX) }
    val offsetY = remember { androidx.compose.animation.core.Animatable(targetY) }
    val rotation = remember { androidx.compose.animation.core.Animatable(targetRot) }
    val alpha = remember { androidx.compose.animation.core.Animatable(0f) }
    val scale = remember { androidx.compose.animation.core.Animatable(0.85f) }

    androidx.compose.runtime.LaunchedEffect(Unit) {
        kotlinx.coroutines.delay((index * 80).toLong())
        val spring = androidx.compose.animation.core.spring<Float>(
            dampingRatio = 0.55f,
            stiffness = 320f,
        )
        launch { offsetX.animateTo(0f, spring) }
        launch { offsetY.animateTo(0f, spring) }
        launch { rotation.animateTo(0f, spring) }
        launch { scale.animateTo(1f, spring) }
        launch {
            alpha.animateTo(
                1f,
                androidx.compose.animation.core.tween(180),
            )
        }
    }

    Box(
        modifier = modifier
            .offset(
                x = offsetX.value.dp * 0.5f,
                y = offsetY.value.dp * 0.5f,
            )
            .rotate(rotation.value)
            .scale(scale.value)
            .alpha(alpha.value),
    ) {
        content()
    }
}

// ---------------------------------------------------------------------------
// Clickable knockout chip (selectable).
// ---------------------------------------------------------------------------

@Composable
fun ClickableKnockout(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .rotate(if (selected) -1.5f else 0.8f)
            .background(if (selected) ZineColors.red else ZineColors.ink)
            .clickableNoRipple(onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = TextStyle(
                fontFamily = SpaceMono,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                letterSpacing = 0.15.sp,
            ),
            color = ZineColors.paper,
        )
    }
}

/** Clickable without ripple — zine doesn't do Material ripples. */
@Composable
fun Modifier.clickableNoRipple(onClick: () -> Unit): Modifier =
    this.then(
        clickable(
            indication = null,
            interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
            onClick = onClick,
        )
    )

// ---------------------------------------------------------------------------
// Scrawl arrows: ⤷ → ← in Caveat, red or ink.
// ---------------------------------------------------------------------------

@Composable
fun ScrawlArrow(
    arrow: String = "⤷",
    modifier: Modifier = Modifier,
    color: Color = ZineColors.red,
) {
    Text(
        text = arrow,
        style = TextStyle(
            fontFamily = Caveat,
            fontWeight = FontWeight.Bold,
            fontSize = 30.sp,
        ),
        color = color,
        modifier = modifier,
    )
}

@Composable
fun Scrawl(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = ZineColors.red,
    rotation: Float = -2f,
) {
    Text(
        text = text,
        style = TextStyle(
            fontFamily = Caveat,
            fontWeight = FontWeight.Bold,
            fontSize = 24.sp,
            lineHeight = 28.sp,
        ),
        color = color,
        modifier = modifier.rotate(rotation),
    )
}

// ---------------------------------------------------------------------------
// Typewriter label: Special Elite accent.
// ---------------------------------------------------------------------------

@Composable
fun TypewriterLabel(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = ZineColors.ink,
) {
    Text(
        text = text,
        style = TextStyle(
            fontFamily = SpecialElite,
            fontSize = 16.sp,
            lineHeight = 22.sp,
        ),
        color = color,
        modifier = modifier,
    )
}
