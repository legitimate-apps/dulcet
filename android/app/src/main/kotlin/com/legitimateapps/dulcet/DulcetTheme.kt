package com.legitimateapps.dulcet

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val DulcetLight = lightColorScheme(
    primary = Color(0xFF8B3A62), onPrimary = Color.White,
    primaryContainer = Color(0xFFFFD8E7), onPrimaryContainer = Color(0xFF3A0020),
    secondary = Color(0xFF725763), tertiary = Color(0xFF7F5539),
)
private val DulcetDark = darkColorScheme(
    primary = Color(0xFFFFB0CF), onPrimary = Color(0xFF560234),
    primaryContainer = Color(0xFF702249), onPrimaryContainer = Color(0xFFFFD8E7),
    secondary = Color(0xFFE0BDCA), tertiary = Color(0xFFF4BA93),
)

/** Asking for music the server doesn't have: the same blue in both themes and beside any wallpaper color, as on the other platforms. */
internal object DulcetRequestColors {
    val fill = Color(0xFF3357C7)
    val askedFill = Color(0x263357C7)
    val askedFillDark = Color(0x33FFFFFF)
}

/** The streaming services' own colors, behind their marks. */
internal object DulcetServiceColors {
    /** [said]: the server's own word for it, `#RRGGBB`. */
    fun of(service: String, said: String? = null): Color = said?.takeIf { it.length == 7 && it[0] == '#' }?.drop(1)?.toIntOrNull(16)?.let { Color(0xFF000000.toInt() or it) } ?: when (service) {
        "apple_music" -> Color(0xFFFA2E4A)
        "spotify" -> Color(0xFF1FD661)
        "ytmusic" -> Color(0xFFFF0000)
        "deezer" -> Color(0xFFA338FF)
        "soundcloud" -> Color(0xFFFF5400)
        else -> Color.Black
    }
}

/** Material You on Android 12 and later; the Dulcet palette before that. Follows the system theme. */
@Composable
internal fun DulcetTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> DulcetDark
        else -> DulcetLight
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
