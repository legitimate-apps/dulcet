package com.legitimateapps.dulcet.server

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import java.util.Base64

/**
 * What somebody sees who opens the server's address in a browser: on a computer a square with that same address, which a phone's
 * camera opens, and on the phone a button that puts the address into Dulcet. Nobody has to look up or type one. The page holds no
 * secret, no version, no script and nothing from elsewhere, and asks search engines not to list it.
 */
internal object StartPage {
    private val icon by lazy {
        "data:image/png;base64," + Base64.getEncoder().encodeToString(checkNotNull(javaClass.getResourceAsStream("/start/icon.png")).use { it.readBytes() })
    }
    private val AUTHORITY = Regex("(\\[[0-9A-Fa-f:.]{2,45}]|[A-Za-z0-9._-]{1,253})(:[0-9]{1,5})?")

    suspend fun respond(call: ApplicationCall) {
        val headers = call.request.headers
        val authority = headers[HttpHeaders.Host]?.takeIf(AUTHORITY::matches)
        // Only for the one who asks: behind their proxy the browser's address is the encrypted one.
        val scheme = if (headers["X-Forwarded-Proto"] == "https") "https" else call.request.local.scheme
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header(HttpHeaders.Vary, HttpHeaders.Accept)
        call.response.header("X-Robots-Tag", "noindex, nofollow")
        call.response.header("Referrer-Policy", "no-referrer")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("Content-Security-Policy",
            "default-src 'none'; img-src data:; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
        call.respondText(html(authority?.let { "$scheme://$it" }), ContentType.Text.Html)
    }

    /** [address] as the browser used it; null when it can't be shown. */
    fun html(address: String?): String {
        val host = address?.substringAfter("://")?.substringBeforeLast(":")?.lowercase() ?: ""
        val onlyHere = address == null || host == "localhost" || host.startsWith("127.") || host == "[::1]" || host.startsWith("[:") || address.endsWith("://localhost")
        val port = address?.substringAfterLast(":", "")?.takeIf { p -> p.isNotEmpty() && p.all(Char::isDigit) }?.let { ":$it" }.orEmpty()
        val body = if (onlyHere) """
<section class="one">
<h1>Your music server is running</h1>
<p class="lede">Now open this page with the address this computer has in your home network. “localhost” works only on the computer itself, not on your phone or TV.</p>
<p class="address">http://<i>192.168.…</i>$port</p>
<dl><div><dt>Mac</dt><dd>System Settings › Wi-Fi › Details › IP address</dd></div>
<div><dt>Windows</dt><dd>Settings › Network &amp; internet › Properties › IPv4 address</dd></div>
<div><dt>Linux</dt><dd><code>hostname -I</code></dd></div></dl>
</section>""" else """
<section class="big">
<div><h1>Your music server is running</h1>
<p class="lede">Point your phone’s camera at the square. Then tap <b>Open in Dulcet</b> and type your name and password.</p>
<p class="or">On a TV or another computer, type this address in Dulcet:</p>
<p class="address">$address</p>
<p><a class="quiet" href="${link(address)}">Open in Dulcet on this computer</a></p></div>
<div class="qr">${square("$address/")}</div>
</section>
<section class="small">
<h1>Your music server is running</h1>
<p class="lede">Dulcet fills in the address. You type your name and password.</p>
<a class="go" href="${link(address)}">Open in Dulcet</a>
<a class="get" href="https://getdulcet.com/">I don’t have it yet</a>
<p class="address">$address</p>
</section>"""
        return layout(body)
    }

    fun layout(body: String, title: String = "Dulcet", nonce: String? = null, style: String = ""): String {
        val attribute = nonce?.let { " nonce=\"$it\"" }.orEmpty()
        return """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="robots" content="noindex,nofollow"><meta name="theme-color" content="#0c1f1d"><title>$title</title><link rel="icon" href="$icon"><style$attribute>$STYLE$style</style></head>
<body><header><img src="$icon" alt="" width="36" height="36"><span>Dulcet</span></header><main>$body
</main></body></html>
"""
    }

    /** Opens the app with the address filled in. It asks there whether this is the person's server. */
    private fun link(address: String?) = "dulcet://server/#u=" + address.orEmpty().encodeURLParameter()

    fun square(text: String): String {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2))
        val path = buildString {
            for (y in 0 until matrix.height) for (x in 0 until matrix.width) if (matrix[x, y]) append("M").append(x).append(' ').append(y).append("h1v1h-1z")
        }
        return """<svg viewBox="0 0 ${matrix.width} ${matrix.height}" role="img" aria-label="Square with this server’s address" shape-rendering="crispEdges"><path d="$path"/></svg>"""
    }

    private const val STYLE = """
:root{--bg:#0c1f1d;--ink:#eef3f1;--muted:#a9bdb8;--gold:#e8b45f;--serif:ui-serif,"New York","Iowan Old Style",Georgia,serif}
*{box-sizing:border-box}
html{-webkit-text-size-adjust:100%}
body{margin:0;min-height:100vh;min-height:100dvh;display:flex;flex-direction:column;color:var(--ink);font:18px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,Arial,sans-serif;
background:radial-gradient(900px 600px at 80% -120px,#1a423e 0%,rgba(12,31,29,0) 70%) no-repeat,var(--bg)}
header{display:flex;align-items:center;gap:12px;padding:22px 28px;font:600 21px/1 var(--serif)}
main{flex:1;display:flex;align-items:center;justify-content:center;padding:12px 28px 72px}
h1{font:600 clamp(34px,5vw,54px)/1.06 var(--serif);letter-spacing:-.02em;margin:0 0 16px;text-wrap:balance}
p{margin:0 0 14px}
.lede{color:var(--muted);font-size:20px;max-width:27em}
.lede b{color:var(--ink)}
.or{margin-top:34px;color:var(--muted);font-size:16px;margin-bottom:4px}
.address{font:600 22px/1.4 ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;overflow-wrap:anywhere}
.address i{color:var(--muted);font-style:normal}
.big{display:grid;grid-template-columns:minmax(0,1fr) minmax(240px,340px);gap:64px;align-items:center;max-width:1000px}
.qr{background:#fff;border-radius:24px;padding:14px;box-shadow:0 30px 70px -20px #000}
.qr svg{display:block;width:100%;fill:#0c1f1d}
.quiet{color:var(--gold);text-underline-offset:4px;font-size:16px}
.small{display:none;width:100%;max-width:420px}
.go{display:block;text-align:center;background:var(--gold);color:#1a1407;font-weight:650;font-size:19px;padding:17px;border-radius:14px;text-decoration:none;margin-top:28px}
.get{display:block;text-align:center;color:var(--ink);font-weight:600;padding:18px;text-decoration:none}
.small .address{text-align:center;color:var(--muted);font-size:15px;font-weight:400;margin-top:6px}
.one{max-width:640px}
.one .address{margin:26px 0;font-size:26px}
dl{margin:0}
dl div{display:flex;gap:16px;padding:12px 0;border-top:1px solid rgba(238,243,241,.14)}
dt{flex:0 0 84px;font-weight:600}
dd{margin:0;color:var(--muted)}
code{color:var(--ink)}
a:focus-visible{outline:3px solid var(--gold);outline-offset:4px;border-radius:14px}
@media (max-width:760px),(pointer:coarse) and (max-width:950px){.big{display:none}.small{display:block}main{align-items:flex-end;padding:12px 22px 34px}dl div{display:block}}
"""
}
