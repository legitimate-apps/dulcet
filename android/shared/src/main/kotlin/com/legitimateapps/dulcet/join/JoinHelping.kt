package com.legitimateapps.dulcet.join

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.coroutineScope
import com.legitimateapps.dulcet.core.AndroidDeviceProblem
import com.legitimateapps.dulcet.core.AndroidDeviceProblemException
import com.legitimateapps.dulcet.join.JoinExchange.Role
import com.legitimateapps.dulcet.join.JoinExchange.Secret
import com.legitimateapps.dulcet.join.JoinSession.Outcome
import com.legitimateapps.dulcet.join.JoinSession.Way
import java.io.IOException
import java.net.InetAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

/**
 * This device is signed in and lets others in while its "Add a Device" page is open: it takes the code a new television or computer
 * shows, or scans its QR, and shows a code itself to a new phone or tablet. A television only shows. One at a time.
 *
 * Every call comes on the one thread [scope] works on, in the app the main one. [now] as in [JoinScreen]. [open] gives whoever is signed
 * in here. [tell] hears how it ended when the page is gone by then.
 */
class JoinHelping internal constructor(
    private val me: JoinDevice,
    private val home: JoinHome,
    private val scope: CoroutineScope,
    now: () -> Long,
    private val open: suspend () -> JoinAccount?,
    private val tell: (Step) -> Unit,
    private val allowLoopback: Boolean,
    private val second: Long = 1_000,
) {
    constructor(me: JoinDevice, home: JoinHome, scope: CoroutineScope, now: () -> Long, open: suspend () -> JoinAccount?, tell: (Step) -> Unit) :
        this(me, home, scope, now, open, tell, false)

    /** A [device] that shows a code and waits, on one connection. */
    class NewDevice internal constructor(val device: JoinDevice, internal val session: JoinSession, internal val gone: CompletableDeferred<Unit>)

    sealed interface Step {
        data object Looking : Step

        /** A new phone wants the code on this screen. */
        class Showing(val device: JoinDevice, val code: String) : Step

        /** The code on the new screen is typed here. */
        class Typing(val new: NewDevice, val again: Boolean) : Step

        /** The code was right: may the one called [name] come in? */
        class Asking(val name: String, val kind: JoinKind) : Step

        data object Working : Step

        /** [by]: the id this device lets others in as, where the server gives each its own key. */
        class Ended(val name: String, val kind: JoinKind, val username: String, val outcome: Outcome, val by: String?) : Step

        class Failed(val why: Why, val device: JoinDevice? = null) : Step
    }

    enum class Why { NO_CODE, TOO_MANY_TRIES, NOT_VALID, NOT_REACHED, UNREADABLE, SERVER_SAID_NO, SERVER_SILENT, SIGN_IN_AGAIN, BROKE_OFF }

    private val here = MutableStateFlow<List<NewDevice>>(emptyList())
    private val steps = MutableStateFlow<Step>(Step.Looking)
    private val keys = MutableStateFlow<Boolean?>(null)
    val found: StateFlow<List<NewDevice>> = here.asStateFlow()
    val step: StateFlow<Step> = steps.asStateFlow()

    /** Whether the server gives each device its own key. Without that the new one asks for the password. Null: it hasn't answered yet. */
    val givesKeys: StateFlow<Boolean?> = keys.asStateFlow()

    /** After the yes: nothing on this device stops it any more, and how it ended is always said. */
    var handingOver = false
        private set

    private val screen = JoinScreen(Secret.CODE, now)

    /** From opening the page until it's gone, or until who was agreed to is in. */
    private var account: JoinAccount? = null
    private var instanceId: String? = null
    private var own: String? = null

    /** The server doesn't take this device itself any more, so it can't let anybody in. */
    private var notIn = false
    private var search: Job? = null
    private var work: Job? = null
    private var answer: CompletableDeferred<Boolean>? = null

    /** The one being let in; nobody else gets a turn until that is over. */
    private var current: JoinSession? = null

    /** Whose code is on this screen. */
    private var shown: JoinSession? = null
    private var shownAt: InetAddress? = null

    /** Phones that were sent away, until the page is opened again. */
    private val sentAway = mutableSetOf<InetAddress>()

    // Looking

    fun start(found: Flow<Set<JoinFound>>) {
        if (search != null) return
        screen.openedByPerson()
        sentAway.clear()
        search = scope.launch {
            if (account == null) {
                val opened = withContext(NonCancellable) { open() } ?: return@launch
                // The page was left meanwhile.
                if (!isActive) return@launch withContext(NonCancellable) { opened.close() }
                account = opened
                notIn = false
                instanceId = null
                keys.value = null
            }
            launch { askServer() }
            JoinMeetings(home, allowLoopback, second, { Way.code(me.kind, it.kind) != null }, ::visit).run(found)
        }
    }

    /** The page is opened anew, not turned or come back to: how the last one ended is old news. */
    fun opened() {
        if (steps.value is Step.Ended || steps.value is Step.Failed) back()
    }

    fun stop() {
        search?.cancel()
        search = null
        // Its digits go with the page, or their count of wrong tries would start again with them.
        screen.discard()
        // How it ended stays on the page.
        if (steps.value !is Step.Ended && steps.value !is Step.Failed) back()
        if (!handingOver) letGo()
    }

    private fun letGo() {
        val account = account ?: return
        this.account = null
        scope.launch(NonCancellable) { account.close() }
    }

    private suspend fun askServer() {
        while (keys.value == null && !notIn) {
            val account = account ?: return
            try {
                val id = account.offeredBy()
                own = if (id != null) account.check() else null
                instanceId = id
                keys.value = id != null
            } catch (e: AndroidDeviceProblemException) {
                if (e.problem != AndroidDeviceProblem.SignInAgain) {
                    delay(3 * second)
                    continue
                }
                // Not asked again before somebody wants it: with a password that has changed that would lock this address out.
                notIn = true
                if (current == null && search != null) {
                    screen.discard()
                    shown?.close()
                    shown = null
                    steps.value = Step.Failed(Why.SIGN_IN_AGAIN)
                }
            }
        }
    }

    private suspend fun visit(one: JoinFound, line: JoinConnection) {
        val way = Way.code(me.kind, one.kind) ?: return line.close()
        val gone = CompletableDeferred<Unit>()
        line.whenClosed { gone.complete(Unit) }
        val session = JoinSession(Role.HELPER, me, JOIN_APP, line)
        var new: NewDevice? = null
        try {
            if (one.address in sentAway) return
            val device = session.meet()
            if (way.shows == Role.HELPER) return show(device, session, way, one.address, gone)
            // It shows a code or a QR; the person picks it when it's theirs.
            NewDevice(device, session, gone).let {
                new = it
                here.update { all -> all + it }
            }
            gone.await()
        } finally {
            here.update { all -> all.filterNot { it === new } }
            // The page may be left right after the yes, and the new device still needs this line.
            if (current !== session) session.close()
        }
    }

    // This screen shows the code

    private suspend fun show(device: JoinDevice, session: JoinSession, way: Way, at: InetAddress, gone: CompletableDeferred<Unit>) {
        try {
            session.answer(way)
            session.show(screen) { bringUp(device, session, at) }
            // Its code was still on this screen.
            if (shown === session && current == null && steps.value is Step.Showing) go(session) { proven(session, device, gone) }.join()
        } finally {
            if (shown === session) {
                shown = null
                if (steps.value is Step.Showing) steps.value = Step.Looking
            }
        }
    }

    /** The phone whose code or question is on this screen isn't wanted. */
    fun sendAway() {
        if (handingOver) return
        shownAt?.let(sentAway::add)
        screen.discard()
        shown?.close()
        shown = null
        shownAt = null
        back()
    }

    private fun bringUp(device: JoinDevice, session: JoinSession, at: InetAddress): JoinSecret? {
        if (current != null || search == null || at in sentAway || (shown != null && shown !== session)) return null
        if (steps.value != Step.Looking && steps.value !is Step.Showing) return null
        val secret = screen.show() ?: return null
        shown = session
        shownAt = at
        steps.value = Step.Showing(device, secret.digits ?: return null)
        return secret
    }

    // The new screen shows it

    fun pick(new: NewDevice) {
        if (current != null || steps.value != Step.Looking) return
        go(new.session) {
            new.session.answer(Way(Role.JOINER, Secret.CODE))
            type(new, again = false)
        }
    }

    private suspend fun type(new: NewDevice, again: Boolean) {
        if (!new.session.askForCode()) return end(new.session, Step.Failed(Why.NO_CODE, new.device))
        steps.value = Step.Typing(new, again)
        new.gone.await()
        end(new.session, Step.Failed(Why.BROKE_OFF))
    }

    fun enter(secret: JoinSecret) {
        val new = (steps.value as? Step.Typing)?.new ?: return
        go(new.session) {
            if (new.session.enter(secret) == JoinSession.Answer.PROVEN) proven(new.session, new.device, new.gone) else type(new, again = true)
        }
    }

    /** From this page's camera. */
    /** From a link: whoever is being let in right now comes first. */
    fun read(text: String) {
        if (handingOver || current != null || steps.value is Step.Showing) return
        back()
        scan(text)
    }

    fun scan(text: String) {
        if (current != null || steps.value != Step.Looking) return
        val ticket = JoinTicket.parse(text)
        if (ticket == null) {
            steps.value = Step.Failed(Why.UNREADABLE)
            return
        }
        go(null) {
            val line = reach(ticket) ?: return@go end(null, Step.Failed(Why.NOT_REACHED))
            val gone = CompletableDeferred<Unit>()
            line.whenClosed { gone.complete(Unit) }
            val session = JoinSession(Role.HELPER, me, JOIN_APP, line)
            current = session
            val device = session.meet()
            session.answer(Way(Role.JOINER, Secret.QR))
            val answer = try {
                if (session.askForCode()) session.enter(ticket.secret) else null
            } catch (e: JoinSession.SessionException) {
                // A QR has one try. A wrong one is an old one: nobody typed it.
                if (e.failure == JoinSession.Failure.GONE) throw e else null
            }
            if (answer != JoinSession.Answer.PROVEN) return@go end(session, Step.Failed(Why.NOT_VALID))
            proven(session, device, gone)
        }
    }

    /**
     * Twice each: a new device's Wi-Fi may be asleep. A QR can be anybody's, so only to ports a waiting device can have. Another
     * network at home is fine: there the QR is the one way that works.
     */
    private suspend fun reach(ticket: JoinTicket): JoinConnection? {
        if (ticket.port < JoinFound.LOWEST_PORT) return null
        (ticket.addresses + ticket.addresses).mapNotNull(JoinTicket::literal).forEach { address ->
            try {
                return JoinConnection.open(address, ticket.port, home, allowLoopback)
            } catch (_: IOException) {
                delay(second / 4)
            }
        }
        return null
    }

    // The code was right

    /**
     * On a television the code is the yes: it takes being in front of it. Everywhere else the person here is asked, whichever way the
     * code came, and only their yes hands anything over: a phone lies open on a table.
     */
    private suspend fun proven(session: JoinSession, device: JoinDevice, gone: CompletableDeferred<Unit>) {
        // On a television nobody is asked any more: from here on, leaving the page keeps nobody out.
        if (me.kind == JoinKind.TV) handingOver = true
        if (!serverAnswers(gone)) return end(session, Step.Failed(if (notIn) Why.SIGN_IN_AGAIN else if (gone.isCompleted) Why.BROKE_OFF else Why.SERVER_SILENT))
        val account = account ?: return end(session, Step.Failed(Why.BROKE_OFF))
        var name = device.name
        var declined = false
        // Going back can't stop it once there was a yes: the server may have approved already, and then that has to be told.
        withContext(NonCancellable) {
            val outcome = session.letIn(account, instanceId, { notIn = true }) { asked ->
                name = asked
                // On a television the name on the screen is all that anybody saw, so whoever comes in has to be that one.
                val yes = if (me.kind == JoinKind.TV) asked == device.name else agreed(asked, device.kind, gone)
                declined = yes == false
                (yes == true).also { handingOver = it }
            }
            when {
                outcome != null -> end(session, Step.Ended(name, device.kind, account.username, outcome, own))
                // Whoever was sent away hangs up; that is no broken line.
                gone.isCompleted && !declined && current === session -> end(session, Step.Failed(Why.BROKE_OFF))
                current === session -> if (shown === session) sendAway() else back()
            }
        }
    }

    /** Whether the server gives out keys has to be known by now. A server that is off or out of reach is waited for only a moment. */
    private suspend fun serverAnswers(gone: CompletableDeferred<Unit>): Boolean {
        if (keys.value != null) return true
        return coroutineScope {
            val asking = launch { askServer() }
            withTimeoutOrNull(15 * second) {
                select {
                    asking.onJoin {}
                    gone.onAwait {}
                }
            }
            asking.cancel()
            keys.value != null && !gone.isCompleted
        }
    }

    /** Null when the other device leaves meanwhile. */
    private suspend fun agreed(name: String, kind: JoinKind, gone: CompletableDeferred<Unit>): Boolean? {
        val said = CompletableDeferred<Boolean>().also { answer = it }
        steps.value = Step.Asking(name, kind)
        return select {
            said.onAwait { it }
            gone.onAwait { null }
        }.also { if (it == true) steps.value = Step.Working }
    }

    fun say(yes: Boolean) {
        answer?.complete(yes)
        answer = null
    }

    // How it ended

    /** Ends whatever is going on and looks again. What has been agreed to goes on. */
    fun back() {
        if (handingOver) return
        say(false)
        work?.cancel()
        work = null
        current?.close()
        current = null
        steps.value = Step.Looking
        if (!notIn) return
        notIn = false
        keys.value = null
        scope.launch { askServer() }
    }

    private fun go(session: JoinSession?, what: suspend () -> Unit): Job {
        work?.cancel()
        current = session
        steps.value = Step.Working
        return scope.launch {
            try {
                what()
            } catch (_: IOException) {
                end(session ?: current, Step.Failed(Why.BROKE_OFF))
            } catch (e: JoinSession.SessionException) {
                val why = when (e.failure) {
                    JoinSession.Failure.TOO_MANY_TRIES -> Why.TOO_MANY_TRIES
                    // The code was right; it was the server that said no.
                    JoinSession.Failure.REFUSED -> if (notIn) Why.SIGN_IN_AGAIN else if (handingOver) Why.SERVER_SAID_NO else Why.NOT_VALID
                    else -> Why.BROKE_OFF
                }
                end(session ?: current, Step.Failed(why))
            }
        }.also { work = it }
    }

    private fun end(session: JoinSession?, how: Step) {
        session?.close()
        if (current !== session) return
        current = null
        handingOver = false
        steps.value = if (search == null) Step.Looking else how
        if (search != null) return
        // Nobody sees the page now.
        letGo()
        tell(how)
    }
}
