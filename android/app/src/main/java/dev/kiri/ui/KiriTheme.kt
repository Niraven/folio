package dev.kiri.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * ============================================================================
 *  Kiri theme — the single source of truth for the instrument aesthetic
 * ============================================================================
 *
 *  Kiri is a remote-Mac surface, not a Material app. The look is a dark
 *  optical instrument: near-black void, one hairline-thin cobalt accent, and
 *  monospace numerics that never jitter while telemetry ticks at 120 Hz.
 *
 *  These tokens are the canonical values. `dev.kiri.app.MainActivity` and the
 *  sibling `ui/` surfaces (deck, window switcher, floating pill) previously
 *  carried private copies of the same hex values; anything new should read
 *  from [KiriTheme] instead so the palette can move in one place.
 *
 *  Everything is available two ways:
 *    - `KiriTheme.colors` / `.type` / `.shapes` / `.dimens` / `.motion` inside
 *      composition (override per-subtree with the [KiriTheme] composable).
 *    - `KiriColors.Dark`, `KiriType`, `KiriShapes`, `KiriDimens`, `KiriMotion`
 *      directly, for previews, tests and non-composable helpers.
 *
 *  The CompositionLocals are *static* with a dark default, so a surface that
 *  renders without a wrapping [KiriTheme] still looks correct instead of
 *  throwing or falling back to Material purple.
 * ============================================================================
 */

// ---------------------------------------------------------------------------
// Tone — the only semantic colour axis in the app
// ---------------------------------------------------------------------------

/**
 * Semantic state of a link, gauge or control.
 *
 * NEUTRAL: nothing to report (idle, collapsed chrome).
 * LIVE:    the stream is healthy and flowing.
 * ARM:     degraded but usable (high RTT, low fps, pending resync, armed key).
 * ALERT:   broken or destructive (disconnected, stop-the-agent affordances).
 */
enum class KiriTone { NEUTRAL, LIVE, ARM, ALERT }

// ---------------------------------------------------------------------------
// Palette
// ---------------------------------------------------------------------------

/**
 * Kiri's colour ramp. Immutable so it can live in a CompositionLocal without
 * invalidating readers on every recomposition.
 *
 * @param void    page/backdrop black, the emptiest surface (letterbox, trackpad).
 * @param surface sunken chrome: status strips, deck background.
 * @param elevated raised controls sitting on [surface] (keys, chips, the pill).
 * @param track   deepest inset wells (trackpad pad, gauge troughs).
 * @param hairline 12% white — dividers and 1 dp outlines.
 * @param hairlineStrong 24% white for emphasis outlines and focus.
 * @param ink      primary text.
 * @param inkDim   secondary text, labels, units.
 * @param inkFaint tertiary text and disabled glyphs.
 * @param cobalt   the single accent; brand, live affordances, primary actions.
 * @param cobaltDeep darker cobalt for pressed states.
 * @param live     green: connected, streaming, transmitting.
 * @param arm      amber: degraded, armed modifier, warning.
 * @param alert    red: disconnected, destructive.
 */
@Immutable
data class KiriColors(
    val void: Color = Color(0xFF07090D),
    val surface: Color = Color(0xFF0D1017),
    val elevated: Color = Color(0xFF141925),
    val track: Color = Color(0xFF0A0D14),
    val hairline: Color = Color(0x1FF3F5F8),
    val hairlineStrong: Color = Color(0x3DF3F5F8),
    val ink: Color = Color(0xFFF3F5F8),
    val inkDim: Color = Color(0xFF98A2B3),
    val inkFaint: Color = Color(0xFF5C6577),
    val cobalt: Color = Color(0xFF4169E1),
    val cobaltDeep: Color = Color(0xFF2A48A8),
    val live: Color = Color(0xFF22C55E),
    val arm: Color = Color(0xFFF59E0B),
    val alert: Color = Color(0xFFEF4444)
) {
    /** The colour a gauge, dot or value should take for [tone]. */
    fun of(tone: KiriTone): Color = when (tone) {
        KiriTone.NEUTRAL -> inkDim
        KiriTone.LIVE -> live
        KiriTone.ARM -> arm
        KiriTone.ALERT -> alert
    }

    /** Same ramp, dimmed — for text that carries tone without shouting. */
    fun textOf(tone: KiriTone): Color = when (tone) {
        KiriTone.NEUTRAL -> inkDim
        else -> of(tone)
    }

    companion object {
        /** The one and only runtime palette. */
        val Dark = KiriColors()
    }
}

// ---------------------------------------------------------------------------
// Typography
// ---------------------------------------------------------------------------

/**
 * Two voices only:
 *  - monospace for every number, host, revision and keycap (tabular by nature,
 *    so a ticking RTT never reflows its neighbours);
 *  - the platform sans for prose and names.
 */
@Immutable
data class KiriTypography(
    /** Telemetry hero number: "18.4 ms", "120 fps". */
    val numeric: TextStyle = mono(13.sp, FontWeight.Medium),
    /** Secondary numeric, units and compact readouts. */
    val numericSmall: TextStyle = mono(11.sp),
    /** Tiny numeric for dense rows. */
    val numericTiny: TextStyle = mono(10.sp),
    /** Uppercase tracked label above a value. */
    val label: TextStyle = mono(9.sp, FontWeight.Medium, letterSpacing = 0.9.sp),
    /** Section/row label sitting beside a value. */
    val caption: TextStyle = sans(11.sp, color = KiriColors.Dark.inkDim),
    /** Card or sheet title. */
    val title: TextStyle = sans(13.sp, FontWeight.SemiBold),
    /** Body copy. */
    val body: TextStyle = sans(12.sp)
) {
    companion object {
        /** Mono style factory — the default numeric voice. */
        fun mono(
            size: TextUnit,
            weight: FontWeight = FontWeight.Normal,
            letterSpacing: TextUnit = 0.sp,
            color: Color = KiriColors.Dark.ink
        ): TextStyle = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = size,
            fontWeight = weight,
            letterSpacing = letterSpacing,
            color = color
        )

        /** Sans style factory — prose and names. */
        fun sans(
            size: TextUnit,
            weight: FontWeight = FontWeight.Normal,
            letterSpacing: TextUnit = 0.sp,
            color: Color = KiriColors.Dark.ink
        ): TextStyle = TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontSize = size,
            fontWeight = weight,
            letterSpacing = letterSpacing,
            color = color
        )
    }
}

// ---------------------------------------------------------------------------
// Shapes
// ---------------------------------------------------------------------------

@Immutable
data class KiriShapes(
    /** Fully rounded capsule: status dots and buttons. */
    val capsule: Shape = RoundedCornerShape(percent = 50),
    /** Sheet / expanded instrument panel. */
    val panel: Shape = RoundedCornerShape(16.dp),
    /** Keycap, chip, list row. */
    val chip: Shape = RoundedCornerShape(8.dp),
    /** Small inset (segmented indicator, badge). */
    val inset: Shape = RoundedCornerShape(5.dp)
) {
    companion object {
        val Default = KiriShapes()
    }
}

// ---------------------------------------------------------------------------
// Dimensions
// ---------------------------------------------------------------------------

@Immutable
data class KiriDimens(
    val hairline: Dp = 1.dp,
    val gap2: Dp = 2.dp,
    val gap4: Dp = 4.dp,
    val gap6: Dp = 6.dp,
    val gap8: Dp = 8.dp,
    val gap12: Dp = 12.dp,
    val gap16: Dp = 16.dp,
    /** Collapsed pill height. */
    val pillHeight: Dp = 30.dp,
    /** Minimum touch target — never go below this for a tappable chip. */
    val touchTarget: Dp = 44.dp,
    val dot: Dp = 6.dp
) {
    companion object {
        val Default = KiriDimens()
    }
}

// ---------------------------------------------------------------------------
// Motion
// ---------------------------------------------------------------------------

/**
 * Motion rules: chrome moves fast and settles without overshoot; physical
 * things (the pill snapping to an edge) may use a light spring. Nothing
 * animates longer than ~300 ms, because latency is the product.
 */
@Immutable
data class KiriMotion(
    /** Instant feedback (press tint, dot blink). */
    val instantMs: Int = 90,
    /** Standard chrome transition. */
    val quickMs: Int = 160,
    /** Expansion / collapse of a panel. */
    val standardMs: Int = 240,
    /** Idle-dimming fade. */
    val dimMs: Int = 420,
    /** Decelerate — enters, expands. */
    val enter: Easing = CubicBezierEasing(0.16f, 1f, 0.3f, 1f),
    /** Accelerate — exits, collapses. */
    val exit: Easing = CubicBezierEasing(0.4f, 0f, 1f, 1f)
) {
    /** Fade/size transition for [standardMs]. */
    fun <T> standard(): FiniteAnimationSpec<T> =
        tween(durationMillis = standardMs, easing = enter)

    /** Snappy transition for [quickMs]. */
    fun <T> quick(): FiniteAnimationSpec<T> =
        tween(durationMillis = quickMs, easing = enter)

    /** Edge snap for the floating pill: firm, no visible bounce. */
    fun <T> snap(): FiniteAnimationSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow
    )

    companion object {
        val Default = KiriMotion()
    }
}

// ---------------------------------------------------------------------------
// Composition locals
// ---------------------------------------------------------------------------

internal val LocalKiriColors = staticCompositionLocalOf { KiriColors.Dark }
internal val LocalKiriTypography = staticCompositionLocalOf { KiriTypography() }
internal val LocalKiriShapes = staticCompositionLocalOf { KiriShapes.Default }
internal val LocalKiriDimens = staticCompositionLocalOf { KiriDimens.Default }
internal val LocalKiriMotion = staticCompositionLocalOf { KiriMotion.Default }

// ---------------------------------------------------------------------------
// Theme entry point
// ---------------------------------------------------------------------------

/**
 * Reads Kiri tokens inside composition:
 *
 *     Box(Modifier.background(KiriTheme.colors.surface)) {
 *         Text("18.4 ms", style = KiriTheme.type.numeric, color = KiriTheme.colors.live)
 *     }
 */
object KiriTheme {
    val colors: KiriColors
        @Composable @ReadOnlyComposable get() = LocalKiriColors.current

    val type: KiriTypography
        @Composable @ReadOnlyComposable get() = LocalKiriTypography.current

    val shapes: KiriShapes
        @Composable @ReadOnlyComposable get() = LocalKiriShapes.current

    val dimens: KiriDimens
        @Composable @ReadOnlyComposable get() = LocalKiriDimens.current

    val motion: KiriMotion
        @Composable @ReadOnlyComposable get() = LocalKiriMotion.current
}

/**
 * Provides the Kiri look to [content] and bridges the same values into
 * Material 3, so any stock Material component that sneaks into a surface
 * (Text, TextField, Button) inherits the dark instrument palette instead of
 * Material purple.
 *
 * Defaults come from the canonical tokens, so the shell only needs the bare
 * `KiriTheme { ... }` form.
 */
@Composable
fun KiriTheme(
    colors: KiriColors = KiriColors.Dark,
    type: KiriTypography = KiriTypography(),
    shapes: KiriShapes = KiriShapes.Default,
    dimens: KiriDimens = KiriDimens.Default,
    motion: KiriMotion = KiriMotion.Default,
    content: @Composable () -> Unit
) {
    val material = darkColorScheme(
        primary = colors.cobalt,
        onPrimary = colors.ink,
        primaryContainer = colors.cobaltDeep,
        onPrimaryContainer = colors.ink,
        secondary = colors.inkDim,
        onSecondary = colors.void,
        background = colors.void,
        onBackground = colors.ink,
        surface = colors.surface,
        onSurface = colors.ink,
        surfaceVariant = colors.elevated,
        onSurfaceVariant = colors.inkDim,
        outline = colors.hairlineStrong,
        outlineVariant = colors.hairline,
        error = colors.alert,
        onError = colors.ink
    )

    CompositionLocalProvider(
        LocalKiriColors provides colors,
        LocalKiriTypography provides type,
        LocalKiriShapes provides shapes,
        LocalKiriDimens provides dimens,
        LocalKiriMotion provides motion
    ) {
        MaterialTheme(colorScheme = material, content = content)
    }
}

// ---------------------------------------------------------------------------
// Modifier vocabulary
// ---------------------------------------------------------------------------

/** A 1 dp hairline outline in [shape]; no fill. */
@Composable
fun Modifier.kiriHairline(
    shape: Shape = KiriTheme.shapes.capsule,
    color: Color = KiriTheme.colors.hairline,
    width: Dp = KiriTheme.dimens.hairline
): Modifier = this.border(width, color, shape)