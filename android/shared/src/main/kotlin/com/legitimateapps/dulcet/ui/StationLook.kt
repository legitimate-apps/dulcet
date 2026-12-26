package com.legitimateapps.dulcet.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.legitimateapps.dulcet.core.AndroidRadioSection
import com.legitimateapps.dulcet.core.AndroidRadioStation
import com.legitimateapps.dulcet.library.StreamingServicesSession
import com.legitimateapps.dulcet.shared.R
import kotlin.math.PI
import kotlin.math.roundToInt

/** How a Radio station looks (spec §29.4), on the phone and on the TV. */
public object StationLook {
    /** Behind the name on an artist's photo. */
    public val photoShade: Brush = Brush.verticalGradient(.5f to Color.Transparent, 1f to Color.Black.copy(alpha = .55f))

    public fun glyph(kind: String): ImageVector = when (kind) {
        "you" -> DulcetIcons.Favourite
        "discovery", "unheard" -> DulcetIcons.Sparkles
        "rest" -> DulcetIcons.ArrowCircle
        else -> DulcetIcons.Radio
    }

    public fun brush(station: AndroidRadioStation): Brush {
        val hue = hue(station.kind, station.title)
        return Brush.linearGradient(listOf(Color.hsv(hue * 360, .62f, .86f), Color.hsv((hue + .06f) % 1f * 360, .78f, .52f)))
    }

    /** From 0 to 1. A name keeps its color on every device, so this draws the same number as the Apple apps. */
    public fun hue(kind: String, title: String): Float = when (kind) {
        "you" -> .97f
        "discovery" -> .61f
        "unheard" -> .72f
        "rest" -> .08f
        else -> {
            var hash = 2166136261u
            for (byte in title.lowercase().encodeToByteArray()) hash = (hash xor byte.toUByte().toUInt()) * 16777619u
            (hash % 360u).toInt() / 360f
        }
    }
}

/** Not a server's station: Discovery's place on the page while there is none. */
public const val DISCOVERY_PLACE = "place:discovery"

/** [sections] with Discovery's place, where a streaming service could be connected or its first songs are still looked for. */
@Composable
public fun withDiscovery(sections: List<AndroidRadioSection>, services: StreamingServicesSession.State): List<AndroidRadioSection> {
    val title = stringResource(R.string.radio_discovery)
    val yours = stringResource(R.string.radio_made_for_you)
    if (sections.isEmpty() || services.available.isEmpty() || services.connections.isNotEmpty() && !services.arriving ||
        sections.any { section -> section.stations.any { it.kind == "discovery" } }) return sections
    val place = AndroidRadioStation(id = DISCOVERY_PLACE, title = title, kind = "discovery", source = "")
    val first = sections.first()
    if (first.id != "yours") return listOf(AndroidRadioSection("yours", yours, listOf(place))) + sections
    return listOf(AndroidRadioSection(first.id, first.title, first.stations.take(1) + place + first.stations.drop(1))) + sections.drop(1)
}

public fun Modifier.discoveryOutline(outline: Color, shape: CornerBasedShape, diameter: Dp, gap: Dp): Modifier = drawBehind {
    val dot = diameter.toPx()
    val corner = shape.topStart.toPx(size, this) - dot / 2
    // So that the last dot is as far from the first as from the one before it.
    val around = 4 * (size.width - dot - 2 * corner) + 2 * PI.toFloat() * corner
    val spacing = around / (around / gap.toPx()).roundToInt() - .01f
    drawRoundRect(outline, Offset(dot / 2, dot / 2), Size(size.width - dot, size.height - dot), CornerRadius(corner, corner),
        Stroke(dot, cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(.01f, spacing))))
}

/** [style] for a station's [name] over its color: on two lines at most, as large as its longest word allows in [width] pixels. */
@Composable
public fun stationNameStyle(name: String, style: TextStyle, width: Int): TextStyle {
    val measurer = rememberTextMeasurer()
    val drawn = style.merge(TextStyle(color = Color.White, fontWeight = FontWeight.Bold, shadow = Shadow(Color.Black.copy(alpha = .25f), Offset(0f, 1f), 4f)))
    val density = LocalDensity.current
    return remember(name, drawn, width, density) {
        fun at(size: Float) = drawn.copy(fontSize = size.sp, lineHeight = (size * NAME_LINE_HEIGHT).sp)
        fun fits(sized: TextStyle) = name.split(' ').all { measurer.measure(it, sized, maxLines = 1, softWrap = false).size.width <= width } &&
            !measurer.measure(name, sized, maxLines = 2, constraints = Constraints(maxWidth = width)).hasVisualOverflow
        var size = drawn.fontSize.value
        while (size > drawn.fontSize.value / 2 && !fits(at(size))) size -= 1f
        at(size)
    }
}

/** The three bars of what plays now: moving while it plays, at rest while it is paused. */
@Composable
public fun PlayingBars(playing: Boolean, color: Color, modifier: Modifier = Modifier) {
    val levels = if (playing) {
        val transition = rememberInfiniteTransition(label = "eq")
        List(3) { i ->
            transition.animateFloat(0.25f, 1f, infiniteRepeatable(tween(420 + i * 130, easing = LinearEasing), RepeatMode.Reverse), label = "eq$i")
        }
    } else null
    val height = textScaledIconSize(14.dp) // design-token: allow the bars' own drawing
    val gap = textScaledIconSize(2.dp) // design-token: allow the bars' own drawing
    Row(modifier.height(height), horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.Bottom) {
        for (i in 0..2) {
            val level = levels?.get(i)?.value ?: (0.3f + i * 0.15f)
            Box(Modifier.width(textScaledIconSize(3.dp)).fillMaxHeight(level).background(color, RoundedCornerShape(1.dp))) // design-token: allow the bars' own drawing
        }
    }
}

private const val NAME_LINE_HEIGHT = 1.2f
