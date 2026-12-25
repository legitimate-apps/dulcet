package com.legitimateapps.dulcet.join

import com.legitimateapps.dulcet.core.AccountConnectionRequest
import com.legitimateapps.dulcet.core.AndroidDeviceProblem
import com.legitimateapps.dulcet.core.AndroidDeviceProblemException
import com.legitimateapps.dulcet.join.JoinHelping.Step
import com.legitimateapps.dulcet.join.JoinHelping.Why
import com.legitimateapps.dulcet.join.JoinSession.Outcome
import java.net.InetAddress
import java.net.Socket
import kotlin.test.assertNotEquals
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** A signed-in phone or television and a new device, over real connections and with a made-up server: who gets in, and who doesn't. */
class JoinHelpingTest {
    private val here = object : JoinHome {
        override fun bind(socket: Socket, to: InetAddress) = Unit

        override fun holds(own: InetAddress) = true

        override fun isBeside(other: InetAddress) = true
    }

    /** Gives keys to requests that were approved, as the real one does. */
    private class Server {
        var id: String? = "home"

        /** What the server says a request is called, where it isn't what the device said. */
        var renames: String? = null
        val asked = mutableListOf<String>()
        val answered = mutableListOf<Boolean>()
        val yes = CompletableDeferred<Boolean>()

        /** Runs while the server is asked, after the yes. */
        var meanwhile: suspend () -> Unit = {}
        var closed = 0

        /** Off, or out of reach. */
        var silent = false

        /** The signed-in device itself was taken out. */
        var removed = false

        fun asking(url: String, instanceId: String) = object : JoinAsking {
            override suspend fun ask(name: String, kind: String): String {
                if (instanceId != id) throw AndroidDeviceProblemException(AndroidDeviceProblem.DifferentServer)
                asked += name
                return "ABCD-EFGH"
            }

            override suspend fun finish(username: String): AccountConnectionRequest {
                if (!yes.await()) throw AndroidDeviceProblemException(AndroidDeviceProblem.Refused)
                return AccountConnectionRequest(url, username, "its own key")
            }

            override fun close() = Unit
        }

        fun account() = object : JoinAccount {
            override val username = "sam"
            override val addresses = listOf("http://172.16.0.5:4533", "https://music.example.com")

            override suspend fun offeredBy() = if (silent) throw AndroidDeviceProblemException(AndroidDeviceProblem.Unreachable) else id

            override suspend fun check() {
                if (removed) throw AndroidDeviceProblemException(AndroidDeviceProblem.SignInAgain)
            }

            override suspend fun asking(code: String) = renames ?: asked.last()

            override suspend fun answer(code: String, letIn: Boolean) {
                meanwhile()
                answered += letIn
                yes.complete(letIn)
            }

            override suspend fun close() {
                closed++
            }
        }
    }

    private val server = Server()
    private val told = mutableListOf<Step>()

    private fun CoroutineScope.helping(kind: JoinKind) = JoinHelping(
        me = JoinDevice(kind, "Signed in"), home = here, scope = this, now = { 0 }, open = { server.account() }, tell = { told += it },
        allowLoopback = true, second = 50,
    )

    private fun trying(work: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(60_000) {
            work()
            coroutineContext.job.cancelChildren()
        }
    }

    /** A new television, seen by [helping] at once. */
    private fun CoroutineScope.television(helping: JoinHelping): JoinNewDevice {
        val me = JoinDevice(JoinKind.TV, "Smart TV")
        val tv = JoinNewDevice(me, JOIN_APP, here, { 0 }, { listOf("127.0.0.1") }, { it.signIn(me, server::asking) }, allowLoopback = true)
        launch { tv.run { port -> helping.start(MutableStateFlow(setOf(found(JoinKind.TV, port)))) } }
        return tv
    }

    private val port = CompletableDeferred<Int>()

    private fun CoroutineScope.phone(helping: JoinHelping): JoinNewPhone {
        val me = JoinDevice(JoinKind.PHONE, "Pixel 9")
        val phone = JoinNewPhone(me, JOIN_APP, here, { 0 }, { it.signIn(me, server::asking) }, allowLoopback = true, second = 50)
        launch { phone.run { port -> this@JoinHelpingTest.port.complete(port); helping.start(MutableStateFlow(setOf(found(JoinKind.PHONE, port)))) } }
        return phone
    }

    private fun found(kind: JoinKind, port: Int) = JoinFound(kind, InetAddress.getLoopbackAddress(), port)

    private suspend fun JoinNewDevice.code() = JoinSecret.typed(shown.filterNotNull().first { it.code != null }.code!!)!!

    private suspend fun JoinNewDevice.end() = assertIs<JoinNewDevice.Step.Ended>(step.first { it is JoinNewDevice.Step.Ended }).arrival

    private suspend inline fun <reified T : Step> JoinHelping.next() = step.first { it is T } as T

    private fun not(right: JoinSecret) = JoinSecret.typed("111111")!!.takeIf { it != right } ?: JoinSecret.typed("222222")!!

    @Test fun aPhoneTypesTheTelevisionsCodeAndIsAsked() = trying {
        val helping = helping(JoinKind.PHONE)
        val tv = television(helping)
        helping.pick(helping.found.first { it.isNotEmpty() }.single())
        assertFalse(helping.next<Step.Typing>().again)
        helping.enter(not(tv.code()))
        helping.step.first { it is Step.Typing && it.again }
        helping.enter(tv.code())
        assertEquals("Smart TV", helping.next<Step.Asking>().name)
        delay(300)
        assertTrue(server.asked.isEmpty(), "The right code alone hands nothing over")
        helping.say(true)
        val request = assertIs<JoinArrival.SignedIn>(tv.end()).request
        assertEquals("https://music.example.com", request.serverUrl, "No plain address beside an https one")
        assertEquals("sam" to "its own key", request.username to request.password)
        val end = helping.next<Step.Ended>()
        assertEquals(listOf("Smart TV", "sam", Outcome.SIGNED_IN), listOf(end.name, end.username, end.outcome))
        helping.back()
        assertEquals(Step.Looking, helping.step.value)
    }

    @Test fun aNoHandsNothingOver() = trying {
        val helping = helping(JoinKind.PHONE)
        val tv = television(helping)
        val picture = tv.shown.filterNotNull().first().ticket
        helping.scan(picture)
        helping.next<Step.Asking>()
        helping.say(false)
        assertEquals(JoinArrival.Refused, tv.end())
        helping.step.first { it == Step.Looking }
        assertTrue(server.asked.isEmpty())
        // The picture of the used QR is worth nothing.
        helping.scan(picture)
        assertEquals(Why.NOT_VALID, helping.next<Step.Failed>().why)
        helping.back()
        helping.scan("https://example.com/join/#q1.AAAA")
        assertEquals(Why.UNREADABLE, helping.next<Step.Failed>().why)
    }

    @Test fun aRequestUnderAnotherNameIsRefused() = trying {
        server.renames = "Sam's old laptop"
        val helping = helping(JoinKind.PHONE)
        val tv = television(helping)
        helping.scan(tv.shown.filterNotNull().first().ticket)
        helping.next<Step.Asking>()
        helping.say(true)
        assertEquals(Why.SERVER_SAID_NO, helping.next<Step.Failed>().why)
        assertEquals(JoinArrival.Refused, tv.end())
        assertEquals(listOf(false), server.answered)
    }

    @Test fun leavingThePageAfterTheYesKeepsNobodyOut() = trying {
        val helping = helping(JoinKind.PHONE)
        val tv = television(helping)
        server.meanwhile = {
            helping.stop()
            assertEquals(0, server.closed, "The yes counts only as long as who gave it is signed in")
        }
        helping.pick(helping.found.first { it.isNotEmpty() }.single())
        helping.next<Step.Typing>()
        helping.enter(tv.code())
        helping.next<Step.Asking>()
        helping.say(true)
        assertIs<JoinArrival.SignedIn>(tv.end())
        while (told.isEmpty() || server.closed == 0) delay(20)
        assertEquals(Outcome.SIGNED_IN, assertIs<Step.Ended>(told.single()).outcome)
        assertEquals(Step.Looking, helping.step.value)
    }

    @Test fun onATelevisionTheCodeIsTheYes() = trying {
        val helping = helping(JoinKind.TV)
        val phone = phone(helping)
        val typed = Channel<JoinSecret>(1)
        val joining = launch { phone.join(phone.helpers.first { it.isNotEmpty() }.single(), typed) }
        phone.step.first { it is JoinNewPhone.Step.Typing }
        val shown = helping.next<Step.Showing>()
        assertEquals("Pixel 9", shown.device.name)
        typed.send(JoinSecret.typed(shown.code)!!)
        assertIs<JoinArrival.SignedIn>(assertIs<JoinNewPhone.Step.Ended>(phone.step.first { it is JoinNewPhone.Step.Ended }).arrival)
        assertEquals(Outcome.SIGNED_IN, helping.next<Step.Ended>().outcome)
        joining.join()
    }

    /** The first name is all that anybody in front of the television saw. */
    @Test fun aTelevisionLetsNobodyInUnderAnotherName() = trying {
        val helping = helping(JoinKind.TV)
        val phone = JoinNewPhone(JoinDevice(JoinKind.PHONE, "Pixel 9"), JOIN_APP, here, { 0 },
            { it.signIn(JoinDevice(JoinKind.PHONE, "Somebody's laptop"), server::asking) }, allowLoopback = true, second = 50)
        launch { phone.run { port -> helping.start(MutableStateFlow(setOf(found(JoinKind.PHONE, port)))) } }
        val typed = Channel<JoinSecret>(1)
        launch { phone.join(phone.helpers.first { it.isNotEmpty() }.single(), typed) }
        phone.step.first { it is JoinNewPhone.Step.Typing }
        typed.send(JoinSecret.typed(helping.next<Step.Showing>().code)!!)
        assertEquals(JoinArrival.Refused, assertIs<JoinNewPhone.Step.Ended>(phone.step.first { it is JoinNewPhone.Step.Ended }).arrival)
        assertTrue(server.asked.isEmpty())
    }

    @Test fun aSilentServerIsSaidAndTheNextOneGetsACode() = trying {
        server.silent = true
        val helping = helping(JoinKind.PHONE)
        val tv = television(helping)
        helping.pick(helping.found.first { it.isNotEmpty() }.single())
        helping.next<Step.Typing>()
        helping.enter(tv.code())
        assertEquals(Why.SERVER_SILENT, helping.next<Step.Failed>().why)
        assertEquals(null, tv.end())
        assertTrue(server.asked.isEmpty())
        tv.code()
        helping.opened()
        assertEquals(Step.Looking, helping.step.value)
    }

    @Test fun aRemovedDeviceSaysThatItCannotLetAnybodyIn() = trying {
        server.removed = true
        val helping = helping(JoinKind.PHONE)
        val tv = television(helping)
        assertEquals(Why.SIGN_IN_AGAIN, helping.next<Step.Failed>().why)
        helping.pick(helping.found.first { it.isNotEmpty() }.single())
        assertIs<Step.Failed>(helping.step.value, "Nobody types a code for nothing")
        server.removed = false
        helping.back()
        assertEquals(true, helping.givesKeys.filterNotNull().first())
        // Or while somebody is let in.
        server.meanwhile = { throw AndroidDeviceProblemException(AndroidDeviceProblem.SignInAgain) }
        helping.pick(helping.found.first { it.isNotEmpty() }.single())
        helping.next<Step.Typing>()
        helping.enter(tv.code())
        helping.next<Step.Asking>()
        helping.say(true)
        assertEquals(Why.SIGN_IN_AGAIN, helping.next<Step.Failed>().why)
        assertEquals(JoinArrival.Refused, tv.end())
    }

    /** A sign-in can still fail after the other device was told that it worked. */
    @Test fun aTelevisionThatIsNotInAfterAllShowsACodeAgain() = trying {
        val helping = helping(JoinKind.PHONE)
        val tv = television(helping)
        helping.scan(tv.shown.filterNotNull().first().ticket)
        helping.next<Step.Asking>()
        helping.say(true)
        assertIs<JoinArrival.SignedIn>(tv.end())
        assertEquals(null, tv.shown.first { it == null })
        tv.again()
        tv.code()
    }

    @Test fun whoWasSentAwayGetsNoSecondCode() = trying {
        val helping = helping(JoinKind.TV)
        val phone = phone(helping)
        val joining = launch { phone.join(phone.helpers.first { it.isNotEmpty() }.single(), Channel(1)) }
        helping.next<Step.Showing>()
        helping.sendAway()
        phone.step.first { it == JoinNewPhone.Step.NoCode }
        delay(500)
        assertEquals(Step.Looking, helping.step.value)
        joining.cancel()
    }

    /** Or its three tries would start again whenever the page is opened. */
    @Test fun aCodeEndsWithItsPage() = trying {
        val helping = helping(JoinKind.TV)
        val phone = phone(helping)
        val first = phone.helpers.first { it.isNotEmpty() }.single()
        val joining = launch { phone.join(first, Channel(1)) }
        val code = helping.next<Step.Showing>().code
        helping.stop()
        joining.cancel()
        assertEquals(Step.Looking, helping.step.value)
        helping.start(MutableStateFlow(setOf(found(JoinKind.PHONE, port.await()))))
        val second = phone.helpers.first { all -> all.any { it !== first } }.single { it !== first }
        launch { phone.join(second, Channel(1)) }
        assertNotEquals(code, helping.next<Step.Showing>().code)
    }

    @Test fun withoutKeysThePasswordIsAskedFor() = trying {
        server.id = null
        val helping = helping(JoinKind.PHONE)
        val tv = television(helping)
        assertEquals(false, helping.givesKeys.filterNotNull().first())
        helping.scan(tv.shown.filterNotNull().first().ticket)
        helping.next<Step.Asking>()
        helping.say(true)
        val request = assertIs<JoinArrival.Password>(tv.end()).request
        assertEquals(listOf("https://music.example.com", "sam", ""), listOf(request.serverUrl, request.username, request.password))
        assertEquals(Outcome.ASKED_FOR_PASSWORD, helping.next<Step.Ended>().outcome)
        assertTrue(server.asked.isEmpty())
    }
}
