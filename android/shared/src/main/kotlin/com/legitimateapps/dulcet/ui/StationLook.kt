package com.legitimateapps.dulcet.ui

import android.graphics.Bitmap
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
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
import com.legitimateapps.dulcet.search.SearchAccount
import com.legitimateapps.dulcet.shared.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

    /** Whether [station] shows one of its artists, or a cover, in its own color. Older servers name none. */
    public fun hasPicture(station: AndroidRadioStation): Boolean = station.kind != "artist" && !station.artworkKey.isNullOrBlank()

    /** A mark beside the name: whose station or what kind it is, or where there is no picture. */
    public fun showsGlyph(station: AndroidRadioStation): Boolean = station.kind in marked || station.artworkKey.isNullOrBlank()

    /** Behind the name on such a picture. */
    public fun pictureShade(station: AndroidRadioStation): Brush =
        Brush.verticalGradient(.5f to Color.Transparent, 1f to Color.hsv((hue(station.kind, station.title) + .04f) % 1f * 360, .88f, .24f).copy(alpha = .8f))

    /**
     * [photo] in the station's color: deep in its shadows, pale in its light. Drawn point by point, since blending by
     * luminosity needs Android 10.
     */
    internal fun tint(photo: ImageBitmap, station: AndroidRadioStation): ImageBitmap {
        val source = photo.asAndroidBitmap().let { if (it.config == Bitmap.Config.HARDWARE) it.copy(Bitmap.Config.ARGB_8888, false) else it }
        val pixels = IntArray(source.width * source.height)
        source.getPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
        val hue = hue(station.kind, station.title)
        val deep = Color.hsv((hue + .04f) % 1f * 360, .90f, .20f)
        val middle = Color.hsv(hue * 360, .66f, .80f)
        val light = Color.hsv(hue * 360, .16f, 1f)
        val tones = IntArray(256) { tone ->
            (if (tone < MIDDLE) lerp(deep, middle, tone / MIDDLE) else lerp(middle, light, (tone - MIDDLE) / (255 - MIDDLE))).toArgb()
        }
        for (index in pixels.indices) {
            val pixel = pixels[index]
            pixels[index] = tones[((pixel shr 16 and 255) * 299 + (pixel shr 8 and 255) * 587 + (pixel and 255) * 114) / 1000]
        }
        return Bitmap.createBitmap(pixels, source.width, source.height, Bitmap.Config.ARGB_8888).asImageBitmap()
    }

    private val marked = setOf("you", "discovery", "unheard", "rest")
    private const val MIDDLE = 135f

    /** From 0 to 1, from teal over blue, violet and red to orange: yellow and green make a face look ill. A name keeps its color on every device, so this draws the same number as the Apple apps. */
    public fun hue(kind: String, title: String): Float = when (kind) {
        "you" -> .97f
        "discovery" -> .61f
        "unheard" -> .72f
        "rest" -> .08f
        // Decades stand in a row, and from their names two neighbors can come out alike: each is a long step from the next.
        "decade" -> ((.47 + .6 * ((title.take(4).toIntOrNull() ?: 0) / 10 * .382 % 1)) % 1).toFloat()
        else -> {
            var hash = 2166136261u
            for (byte in title.lowercase().encodeToByteArray()) hash = (hash xor byte.toUByte().toUInt()) * 16777619u
            (.47f + .6f * (hash % 360u).toInt() / 360f) % 1f
        }
    }
}

/** The genres at the foot of the page: the [first] ones, which the library has most of, and with [all] the others below them, A to Z. */
public fun listedGenres(stations: List<AndroidRadioStation>, first: Int, all: Boolean): List<AndroidRadioStation> = when {
    // A last row or two is not worth a button.
    stations.size <= first + 4 -> stations
    all -> stations.take(first) + stations.drop(first).sortedBy { it.title.lowercase() }
    else -> stations.take(first)
}

/** What a station's square shows: an artist's photo, or for a genre or decade its picture in its own color; else null. */
@Composable
public fun rememberStationPicture(account: SearchAccount, station: AndroidRadioStation, pixels: Int): ImageBitmap? {
    val tinted = StationLook.hasPicture(station)
    val photo = rememberArtwork(account, station.artworkKey.takeIf { tinted || station.kind == "artist" }, pixels)
    if (!tinted) return photo
    return produceState<ImageBitmap?>(null, photo, station.key) {
        value = photo?.let { withContext(Dispatchers.Default) { StationLook.tint(it, station) } }
    }.value
}

/** Not a server's station: Discovery's place on the page while there is none. */
public const val DISCOVERY_PLACE = "place:discovery"

/** [sections] with Discovery's place, where a streaming service could be connected or its first songs are still looked for. */
@Composable
public fun withDiscovery(sections: List<AndroidRadioSection>, services: StreamingServicesSession.State): List<AndroidRadioSection> {
    val title = stringResource(R.string.radio_discovery)
    val yours = stringResource(R.string.radio_made_for_you)
    if (sections.isEmpty() || !services.isOffered || services.canPlay && !services.arriving ||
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
