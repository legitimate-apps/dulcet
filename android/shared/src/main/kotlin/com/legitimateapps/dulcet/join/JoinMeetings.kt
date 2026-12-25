package com.legitimateapps.dulcet.join

import java.io.IOException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * The side that is signed in goes to every new device announced at home: so many at once, again after each broken line, and
 * nobody who was announced waits forever. [wanted]: with whom this device can do something. [meet] gets a line of its own each time.
 */
internal class JoinMeetings(
    private val home: JoinHome,
    private val allowLoopback: Boolean,
    private val second: Long,
    private val wanted: (JoinFound) -> Boolean,
    private val meet: suspend (JoinFound, JoinConnection) -> Unit
) {
    private val meetings = mutableSetOf<JoinFound>()

    // Whose first page is open and who has no place: longest waiting first. Whoever had a turn goes to the end, so that names
    // nobody answers for don't keep a real device out.
    private val waiting = linkedSetOf<JoinFound>()
    private var here = emptySet<JoinFound>()

    suspend fun run(found: Flow<Set<JoinFound>>) = coroutineScope {
        fun fill() {
            waiting.toList().forEach { one ->
                if (!wanted(one)) return@forEach
                if (meetings.size >= MOST || meetings.count { it.address == one.address } >= MOST_PER_ADDRESS) return@forEach
                waiting -= one
                meetings += one
                launch {
                    visit(one)
                    delay(RETRY * second)
                    synchronized(meetings) {
                        meetings -= one
                        if (one in here) waiting += one
                        fill()
                    }
                }
            }
        }
        found.collect { all ->
            synchronized(meetings) {
                // Whoever is being met stays: a goodbye can be forged, and one who got in stops announcing itself.
                here = all
                waiting.retainAll(all)
                waiting += all - meetings
                fill()
            }
        }
    }

    private suspend fun visit(one: JoinFound) {
        // Anybody can announce any address.
        if (!home.isBeside(one.address)) return
        try {
            meet(one, JoinConnection.open(one.address, one.port, home, allowLoopback))
        } catch (_: IOException) {
            // Not there any more, or not at home.
        } catch (_: JoinSession.SessionException) {
            // It left, or somebody typed nonsense.
        }
    }

    private companion object {
        const val MOST = 8
        const val MOST_PER_ADDRESS = 2

        /** In seconds. */
        const val RETRY = 2
    }
}
