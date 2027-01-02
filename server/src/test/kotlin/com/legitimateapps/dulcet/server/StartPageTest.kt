package com.legitimateapps.dulcet.server

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartPageTest {
    /** Reads the drawn square as a camera would. */
    private fun read(svg: String): String {
        val size = Regex("viewBox=\"0 0 (\\d+)").find(svg)!!.groupValues[1].toInt()
        val scale = 6
        val pixels = IntArray(size * size * scale * scale) { 0xFFFFFF }
        for (m in Regex("M(\\d+) (\\d+)h1").findAll(svg)) {
            val (x, y) = m.destructured.let { (a, b) -> a.toInt() to b.toInt() }
            for (dy in 0 until scale) for (dx in 0 until scale) pixels[(y * scale + dy) * size * scale + x * scale + dx] = 0
        }
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(size * scale, size * scale, pixels)))).text
    }

    @Test fun theSquareAndTheButtonHoldTheAddressTheBrowserUsed() {
        for (address in listOf("http://10.1.2.3:4533", "http://nas:4533", "https://music.example.com", "http://[fd00::1]:4533")) {
            val page = StartPage.html(address)
            assertEquals("$address/", read(page), address)
            assertTrue("dulcet://server/#u=" + java.net.URLEncoder.encode(address, "UTF-8") in page, address)
        }
    }

    @Test fun anAddressThatWorksOnlyHereIsNotOffered() {
        for (address in listOf("http://localhost:4533", "http://localhost", "http://127.0.0.1:4533", "http://[::1]:4533", "http://[::1]", null)) {
            val page = StartPage.html(address)
            assertFalse("<svg" in page || "dulcet://" in page, "$address")
            assertTrue("hostname -I" in page && (address?.endsWith(":4533") != true || "</i>:4533" in page), "$address")
        }
    }

    @Test fun nothingOnItComesFromElsewhereOrTellsMoreThanItMust() {
        val page = StartPage.html("http://nas:4533")
        assertFalse("<script" in page || "@import" in page || "url(" in page)
        assertFalse(SERVER_VERSION in page)
    }
}
