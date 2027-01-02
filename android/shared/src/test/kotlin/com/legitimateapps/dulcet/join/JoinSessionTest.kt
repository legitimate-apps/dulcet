package com.legitimateapps.dulcet.join

import com.legitimateapps.dulcet.join.JoinExchange.Role
import com.legitimateapps.dulcet.join.JoinExchange.Secret
import com.legitimateapps.dulcet.join.JoinSession.Answer
import com.legitimateapps.dulcet.join.JoinSession.Failure
import com.legitimateapps.dulcet.join.JoinSession.Outcome
import com.legitimateapps.dulcet.join.JoinSession.SessionException
import com.legitimateapps.dulcet.join.JoinSession.Way
import java.net.InetAddress
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout

/** Between two sessions over real connections: a code, a QR, wrong tries, a quiet screen, a crowd, a liar. */
class JoinSessionTest {
    private val server =
        JoinServer(listOf("http://172.16.0.5:4533", "https://music.example.com"), id = "s", user = "sam", password = false)
    private val nothing = JoinSecret.typed("000000")!!
    private val here = object : JoinHome {
        override fun bind(socket: Socket, to: InetAddress) = Unit

        override fun holds(own: InetAddress) = true

        override fun isBeside(other: InetAddress) = true
    }
    private val codes = Way(Role.HELPER, Secret.CODE)

    private fun screen(now: () -> Long = { 0 }): JoinScreen {
        var n = 0
        return JoinScreen(Secret.CODE, now) { JoinSecret.typed((++n).toString().padStart(6, '0'))!! }
    }

    private suspend fun JoinDoor.pair(): Pair<JoinSession, JoinSession> {
        val out = JoinConnection.open(InetAddress.getLoopbackAddress(), port, here, allowLoopback = true)
        return JoinSession(Role.JOINER, JoinDevice(JoinKind.PHONE, "iPhone"), JOIN_APP, next()) to
            JoinSession(Role.HELPER, JoinDevice(JoinKind.TV, "Living room TV"), JOIN_APP, out)
    }

    private fun door(work: suspend CoroutineScope.(JoinDoor) -> Unit) = runBlocking {
        val door = JoinDoor(here, allowLoopback = true)
        try {
            withTimeout(30_000) { work(door) }
        } finally {
            door.close()
        }
    }

    /** Whoever says no hangs up in the same breath. */
    @Test fun whatWasSaidLastIsHeardAfterTheOtherSideHungUp() = door { door ->
        val out = JoinConnection.open(InetAddress.getLoopbackAddress(), door.port, here, allowLoopback = true)
        val into = door.next()
        out.send("no".encodeToByteArray())
        out.close()
        suspendCancellableCoroutine<Unit> { gone -> into.whenClosed { gone.resumeWith(Result.success(Unit)) } }
        assertEquals("no", into.receive().decodeToString())
    }

    @Test fun codeFromTheTvWithWrongTriesFirst() = door { door ->
        val (joiner, helper) = door.pair()
        val screen = screen()
        var quiet = true
        val helped = async {
            assertEquals(JoinDevice(JoinKind.PHONE, "iPhone"), helper.meet())
            helper.answer(codes)
            helper.show(screen) { if (quiet) null else screen.show() }
            assertEquals("Kitchen iPhone", helper.joinerName())
            helper.handOver(server) { it == "123456" }
        }
        assertEquals(JoinDevice(JoinKind.TV, "Living room TV") to codes, joiner.greet())
        assertFalse(joiner.askForCode())
        quiet = false
        repeat(2) {
            assertTrue(joiner.askForCode())
            assertEquals(Answer.WRONG, joiner.enter(nothing))
        }
        joiner.askForCode()
        assertEquals(Answer.PROVEN, joiner.enter(JoinSecret.typed("000 001")!!))
        assertEquals(
            listOf("https://music.example.com"),
            joiner.receiveServer("Kitchen\n iPhone\u202E").urls,
            "No plain address beside an https one"
        )
        assertEquals(true, joiner.approve("123456"))
        joiner.finish(signedIn = true)
        assertEquals(Outcome.SIGNED_IN, helped.await())
    }

    @Test fun threeWrongTriesEndTheTypingSideAndChangeTheCode() = door { door ->
        val (joiner, helper) = door.pair()
        val screen = screen()
        val showing = async {
            helper.meet()
            helper.answer(codes)
            assertFailsWith<SessionException> { helper.show(screen) { screen.show() } }.failure
        }
        joiner.greet()
        repeat(2) {
            joiner.askForCode()
            joiner.enter(nothing)
        }
        joiner.askForCode()
        assertEquals(Failure.TOO_MANY_TRIES, assertFailsWith<SessionException> { joiner.enter(nothing) }.failure)
        assertEquals("000002", screen.show()?.digits)
        // The connection ended with it, and the screen's side is free again without anybody closing it.
        assertEquals(Failure.GONE, showing.await())
    }

    @Test fun oneCodeLetsOneDeviceIn() = door { door ->
        val screen = screen()
        val pairs = List(2) { door.pair() }
        val showing = pairs.map { (_, helper) ->
            launch {
                helper.meet()
                helper.answer(codes)
                try {
                    helper.show(screen) { screen.show() }
                } catch (_: SessionException) {
                    // The second one.
                }
            }
        }
        pairs.forEach { (joiner) ->
            joiner.greet()
            assertTrue(joiner.askForCode())
        }
        val code = screen.show()!!
        val (first, helper) = pairs[0]
        assertEquals(Answer.PROVEN, first.enter(code))
        // A proven one ends everybody else's connection; were it still open, the code would be used.
        try {
            assertEquals(Answer.WRONG_NEW_CODE, pairs[1].first.enter(code))
        } catch (gone: SessionException) {
            assertEquals(Failure.GONE, gone.failure)
        }
        showing[0].join()
        // Nor can a crowd push the proven one out.
        repeat(4) { JoinConnection.open(InetAddress.getLoopbackAddress(), door.port, here, allowLoopback = true) }
        val waiting = launch { assertFailsWith<SessionException> { first.receiveServer("Still here") } }
        assertEquals("Still here", helper.joinerName())
        helper.close()
        waiting.join()
        pairs[1].first.close()
    }

    @Test fun qrFromTheTvAndARequestThatWasTakenOver() = door { door ->
        val (joiner, helper) = door.pair()
        val screen = JoinScreen(Secret.QR) { 0 }
        val secret = screen.show()!!
        val ticket = JoinTicket(JoinKind.TV, 40_123, listOf("172.16.0.40"), secret)
        assertEquals(ticket, JoinTicket.parse(ticket.copy(addresses = listOf("fe80::1", "172.16.0.40")).text))
        assertNull(JoinTicket.parse(ticket.text + "A"))
        assertNull(JoinTicket.parse("https://example.com/join#q1.AAAA"))
        val helped = async {
            helper.meet()
            helper.answer(Way(Role.JOINER, Secret.QR))
            helper.askForCode()
            val asTheFirstVersionShowsIt = ticket.text.replace("https://getdulcet.com/join/#", "dulcet-join:")
            assertEquals(ticket, JoinTicket.parse(asTheFirstVersionShowsIt))
            assertEquals(Answer.PROVEN, helper.enter(JoinTicket.parse(ticket.text)!!.secret))
            helper.joinerName()
            helper.handOver(server) { true }
        }
        assertEquals(Secret.QR, joiner.greet().second.by)
        joiner.show(screen) { screen.show() }
        assertNotEquals(secret, screen.show(), "Works once")
        joiner.receiveServer("Bedroom TV")
        joiner.approve("000000")
        joiner.finish(signedIn = false)
        assertEquals(Outcome.SOMETHING_ELSE_MAY_BE_IN, helped.await())
    }

    @Test fun aWaitCanBeCancelledAndTheDoorClosed() = door { door ->
        val (joiner, helper) = door.pair()
        val waiting = launch { helper.meet() }
        val next = launch { door.next() }
        delay(100)
        waiting.cancelAndJoin()
        next.cancelAndJoin()
        helper.close()
        assertEquals(Failure.GONE, assertFailsWith<SessionException> { joiner.greet() }.failure)
    }

    @Test fun onlyHomeAddresses() {
        val cases = mapOf(
            "10.1.2.3" to true, "172.16.0.1" to true, "172.32.0.1" to false, "192.168." + "1.1" to true, "169.254.1.1" to true,
            "100.64.0.1" to false,
            "8.8.8.8" to false, "127.0.0.1" to false, "fe80::1" to true, "fd00::1" to true, "2001:db8::1" to false,
            "::ffff:8.8.8.8" to false, "::1" to false
        )
        cases.forEach { (address, home) -> assertEquals(home, JoinConnection.atHome(InetAddress.getByName(address)), address) }
    }

    @Test fun theCodeOnTheScreen() {
        var now = 0L
        val screen = screen { now }
        fun wrong(secret: JoinSecret): Boolean {
            var checked = false
            assertNull(
                screen.attempt<Int>(secret) {
                    checked = true
                    null
                }
            )
            return checked
        }
        val first = screen.show()!!
        assertFalse(wrong(nothing), "Not the one on the screen: nothing is checked")
        repeat(3) { assertTrue(wrong(first)) }
        assertFalse(wrong(first), "A fourth try, or one more connection at the same time")
        val second = screen.show()!!
        assertNotEquals(first, second)
        now = JoinScreen.LIFETIME
        assertFalse(wrong(second), "Run out")
        repeat(2) { screen.show()!!.let { next -> repeat(3) { assertTrue(wrong(next)) } } }
        assertTrue(wrong(screen.show()!!), "The tenth")
        assertNull(screen.show(), "Quiet until somebody opens the page")
        screen.openedByPerson()
        val last = screen.show()!!
        assertEquals(1, screen.attempt(last) { 1 })
        assertNull(screen.attempt(last) { 1 }, "Works once")
        val typed = screen.show()!!
        screen.typing(true)
        now += JoinScreen.LIFETIME
        assertEquals(typed, screen.show(), "Doesn't change under the fingers")
        assertTrue(wrong(typed))
        now += JoinScreen.LIFETIME
        assertNotEquals(typed, screen.show(), "Ten minutes are the end")
        screen.typing(false)
        assertEquals("482913", JoinSecret.typed("٤٨٢ ٩١٣")?.digits)
        listOf("48291", "4829131", "48291a", "½82913", "").forEach { assertNull(JoinSecret.typed(it), it) }
        assertFalse("0000" in "$last ${JoinTicket(JoinKind.TV, 1, emptyList(), last)} $server", "Nothing of it in a log")
    }
}
