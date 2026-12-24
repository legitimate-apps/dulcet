package com.legitimateapps.dulcet

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.legitimateapps.dulcet.ui.DulcetIcons

/** Asks for music the server doesn't have. One blue in light and dark. */
@Composable
internal fun PhoneRequestButton(title: String, modifier: Modifier = Modifier, onRequest: () -> Unit) {
    val spoken = stringResource(R.string.search_request_named, title)
    RequestTarget(modifier.semantics { contentDescription = spoken }, onRequest) { RequestCapsule(isAsked = false) }
}

/** What became of it; a tap says so in words and takes it back. */
@Composable
internal fun PhoneRequestedButton(title: String, stateName: String, state: String?, remove: (() -> Unit)?, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    Box {
        RequestTarget(modifier.semantics { contentDescription = "$stateName, $title" }, { open = true }) {
            when (state) {
                "unavailable" -> Icon(DulcetIcons.Close, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                "fulfilled" -> Icon(DulcetIcons.Check, null, tint = MaterialTheme.colorScheme.primary)
                else -> RequestCapsule(isAsked = true)
            }
        }
        DropdownMenu(open, { open = false }) {
            PhoneMenuItem(text = { Text(stateName) }, onClick = { open = false }, enabled = false)
            if (remove != null) PhoneMenuItem(text = { Text(stringResource(R.string.discover_remove_wish)) },
                leadingIcon = { Icon(DulcetIcons.Close, null) }, onClick = { open = false; remove() })
        }
    }
}

@Composable
private fun RequestTarget(modifier: Modifier, onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(modifier.minimumInteractiveComponentSize().clip(CircleShape).clickable(role = Role.Button, onClick = onClick), Alignment.Center) { content() }
}

/** An arrow down to a line; once asked, the line is three dots on a soft fill. */
@Composable
private fun RequestCapsule(isAsked: Boolean) {
    val dark = isSystemInDarkTheme()
    val fill = when { !isAsked -> RequestBlue; dark -> Color.White.copy(alpha = 0.20f); else -> RequestBlue.copy(alpha = 0.15f) }
    val mark = if (isAsked && !dark) RequestBlue else Color.White
    Box(Modifier.size(48.dp, 32.dp).background(fill, CircleShape), Alignment.Center) { // design-token: allow the mark's own drawing
        Canvas(Modifier.size(17.dp, 18.6.dp)) { // design-token: allow the mark's own drawing
            val unit = size.height / 24f
            fun at(x: Float, y: Float) = Offset(x * unit, y * unit)
            fun line(from: Offset, to: Offset) = drawLine(mark, from, to, 2.6f * unit, StrokeCap.Round)
            line(at(11f, 2.6f), at(11f, 15f)); line(at(5.5f, 9.7f), at(11f, 15.2f)); line(at(11f, 15.2f), at(16.5f, 9.7f))
            if (isAsked) for (x in listOf(4.4f, 11f, 17.6f)) drawCircle(mark, 1.7f * unit, at(x, 21f)) else line(at(4f, 21f), at(18f, 21f))
        }
    }
}

private val RequestBlue = Color(0xFF3357C7)
