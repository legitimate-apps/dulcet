package com.legitimateapps.dulcet.join

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.legitimateapps.dulcet.shared.R
import kotlin.math.floor

/** [text] as a square code. Dark on white whatever the theme: a camera needs the contrast and the white edge. */
@Composable
fun JoinSquare(text: String, side: Dp, modifier: Modifier = Modifier, spoken: String = stringResource(R.string.join_panel_qr)) {
    val points = remember(text) {
        QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.MARGIN to 3, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
    }
    Canvas(modifier.size(side).background(Color.White, RoundedCornerShape(12.dp)).semantics { contentDescription = spoken }) { // design-token: allow shared by phone and TV, whose size names are their own
        // Whole pixels, or thin light lines run through it.
        val cell = floor(size.width / points.width)
        val edge = floor((size.width - cell * points.width) / 2)
        for (y in 0 until points.height) for (x in 0 until points.width) {
            if (points[x, y]) drawRect(Color.Black, Offset(edge + x * cell, edge + y * cell), Size(cell, cell))
        }
    }
}
