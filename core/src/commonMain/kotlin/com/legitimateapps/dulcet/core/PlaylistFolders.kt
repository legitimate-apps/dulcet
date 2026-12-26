@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** A folder of a person's own, in another one or at the top. */
@Serializable
public data class PlaylistFolder(public val id: String, public val name: String, public val parent: String? = null)

/** A person's folders, by name, and the folder of each playlist that is in one, by the playlist's id. */
@Serializable
public data class PlaylistFolderTree(public val folders: List<PlaylistFolder> = emptyList(), public val places: Map<String, String> = emptyMap()) {
    internal fun folder(id: String?): PlaylistFolder? = folders.firstOrNull { it.id == id }

    /** Whether [id] is [around] itself or somewhere in it. */
    public fun isWithin(id: String?, around: String): Boolean = generateSequence(folder(id)) { folder(it.parent) }.take(folders.size).any { it.id == around }

    internal fun after(row: PendingFolderRow): PlaylistFolderTree = when (row) {
        is PendingFolderRow.Place -> copy(places = if (row.folder == null) places - row.target else places + (row.target to row.folder))
        is PendingFolderRow.Folder -> {
            val old = folder(row.target)
            val others = folders.filter { it.id != row.target }
            when {
                // The server moves up what this device didn't know was in it.
                row.change.deleted -> PlaylistFolderTree(others.map { if (it.parent == row.target) it.copy(parent = old?.parent) else it },
                    places.mapNotNull { (playlist, folder) -> (if (folder == row.target) old?.parent else folder)?.let { playlist to it } }.toMap())
                old == null && !row.change.made -> this
                else -> {
                    val wanted = if (row.change.parent == null) old?.parent else row.change.parent.ifEmpty { null }
                    // Another device may have turned the two around since. Until the server has said no, it stays where it was.
                    copy(folders = others + PlaylistFolder(row.target, row.change.name ?: old?.name.orEmpty(), if (isWithin(wanted, row.target)) old?.parent else wanted))
                }
            }
        }
    }

    /** Whether [row] can apply right now without putting a folder in itself or into one not yet made. */
    internal fun canApply(row: PendingFolderRow.Folder): Boolean {
        val parent = row.change.parent?.ifEmpty { null } ?: return true
        return folder(parent) != null && (row.change.made || !isWithin(parent, row.target))
    }

    /** With pending [rows] applied in an order that honours moves depending on earlier moves. */
    internal fun afterAll(rows: List<PendingFolderRow>): PlaylistFolderTree {
        val folders = rows.filterIsInstance<PendingFolderRow.Folder>()
        val waiting = folders.filter { !it.change.deleted }.toMutableList()
        var current = this
        while (waiting.isNotEmpty()) {
            val ready = waiting.indexOfFirst(current::canApply)
            if (ready < 0) break
            current = current.after(waiting.removeAt(ready))
        }
        current = waiting.fold(current, PlaylistFolderTree::after)
        current = rows.filterIsInstance<PendingFolderRow.Place>().fold(current, PlaylistFolderTree::after)
        return folders.filter { it.change.deleted }.fold(current, PlaylistFolderTree::after)
    }

    /** In the order they are shown, with whatever is in a folder that isn't there at the top. */
    internal fun arranged(): PlaylistFolderTree {
        val ids = folders.mapTo(mutableSetOf()) { it.id }
        return PlaylistFolderTree(
            folders.map { if (it.parent == null || it.parent in ids) it else it.copy(parent = null) }.sortedWith(compareBy({ it.name.lowercase() }, { it.id })),
            places.filterValues { it in ids },
        )
    }
}

/** What `getPlaylists` says of folders. Without a [tree] the server keeps none. [smart] are the playlists with rules; null says nothing of them. */
internal data class PlaylistFoldersRead(val tree: PlaylistFolderTree?, val smart: Map<String, Boolean>? = null)

/** Of the `playlists` in an answer. */
internal fun JsonObject.readerPlaylistFolders(): PlaylistFoldersRead {
    fun rows(name: String) = (get(name) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    if ("dulcetFolders" !in this) return PlaylistFoldersRead(null, readerSmartPlaylists())
    return PlaylistFoldersRead(PlaylistFolderTree(
        rows("dulcetFolders").mapNotNull { PlaylistFolder(it.words("id") ?: return@mapNotNull null, it.words("name") ?: return@mapNotNull null, it.words("parent")) },
        rows("playlist").mapNotNull { (it.words("id") ?: return@mapNotNull null) to (it.words("dulcetFolder") ?: return@mapNotNull null) }.toMap(),
    ), readerSmartPlaylists())
}

private fun JsonObject.words(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)

/** What a person wants of a folder. Null is as it was, and an empty [parent] the top. [made] here, and never heard of by the server for certain. */
@Serializable
internal data class PendingFolder(val name: String? = null, val parent: String? = null, val made: Boolean = false, val deleted: Boolean = false)

/** One row of the queue. It holds the last word about its folder or playlist, so a later one replaces it. */
internal sealed interface PendingFolderRow {
    val target: String
    val sequence: Long

    data class Folder(override val target: String, val change: PendingFolder, override val sequence: Long) : PendingFolderRow
    data class Place(override val target: String, val folder: String?, override val sequence: Long) : PendingFolderRow
}

/** A folder that could not go where it was put, because the server knows of it being the other way round. */
public data class PlaylistFolderRefusal(public val name: String, public val into: String?)

/** What the server said of folders, unless something asked for later has been answered already. */
internal fun BoundSeenCache.keepPlaylistFolders(read: PlaylistFoldersRead, issue: Long) {
    if (playlistFoldersReadAt() <= issue) putPlaylistFolders(read, issue)
}

private fun BoundSeenCache.playlistFoldersReadAt(): Long = depthValue(FOLDERS, FOLDERS_READ_AT)?.toLongOrNull() ?: -1

private fun BoundSeenCache.putPlaylistFolders(read: PlaylistFoldersRead, issue: Long) {
    depthPut(FOLDERS, FOLDERS_READ_AT, issue.toString(), issue)
    if (read.tree == null) depthQueries.deleteEntry(serverId, FOLDERS, FOLDERS_TREE)
    else depthPut(FOLDERS, FOLDERS_TREE, FOLDERS_JSON.encodeToString(PlaylistFolderTree.serializer(), read.tree), issue)
    read.smart?.let { keepSmartPlaylists(it, issue) }
}

private fun BoundSeenCache.playlistFolders(): PlaylistFolderTree? = depthValue(FOLDERS, FOLDERS_TREE)?.let { text ->
    try { FOLDERS_JSON.decodeFromString(PlaylistFolderTree.serializer(), text) } catch (_: IllegalArgumentException) { null }
}

/** A playlist made on this device goes into its folder under the id that the server gave it, or not at all once it was deleted. */
internal fun carryPlaylistPlace(database: DulcetDatabase, serverId: String, localId: String, serverPlaylistId: String, kept: Boolean) {
    val queries = database.protectedReservedDataQueries
    val row = queries.selectPendingMutation(serverId, localId, PLACE_FIELD).executeAsOneOrNull() ?: return
    queries.deletePendingMutation(serverId, localId, PLACE_FIELD)
    if (kept) queries.insertPendingMutation(serverId, serverPlaylistId, PLACE_FIELD, row.value_, row.local_sequence, row.wall_clock)
}

/**
 * The folders of a person's playlists (`dulcetPlaylistFolders`, spec §29.9). A change shows at once and is queued in
 * `mutation_outbox`, so everything works without a connection. The server takes each request any number of times, and the
 * last word wins; so a request whose answer was lost is simply sent again, and nothing here has to find out what became of it.
 */
internal class PlaylistFolders(private val database: DulcetDatabase, private val reader: LibraryReader, private val formPost: () -> Boolean) {
    private val cache get() = reader.cache
    private val queries get() = database.protectedReservedDataQueries
    private val sending = Mutex()
    private val refusalListeners = mutableListOf<(PlaylistFolderRefusal) -> Unit>()

    fun addRefusalListener(listener: (PlaylistFolderRefusal) -> Unit) { reader.checkConfined(); refusalListeners += listener }

    /** With what waits to be sent. Null where the server keeps no folders. */
    fun tree(): PlaylistFolderTree? = cache.playlistFolders()?.let { said -> said.afterAll(rows()).arranged() }

    /** The new folder's id, or null where the server keeps none. */
    fun create(name: String, parent: String?): String? {
        reader.checkConfined()
        if (tree() == null || name.isBlank()) return null
        return Uuid.random().toString().also { id -> write { put(id, PendingFolder(name.trim(), parent.orEmpty(), made = true)) } }
    }

    fun rename(id: String, name: String) {
        if (name.isNotBlank() && tree()?.folder(id)?.let { it.name != name.trim() } == true) write { put(id, (find(id) ?: PendingFolder()).copy(name = name.trim())) }
    }

    /** Into [parent], or to the top. Never into itself or one of its own. */
    fun move(id: String, parent: String?) {
        val tree = tree() ?: return
        if (tree.folder(id)?.let { it.parent != parent } != true || tree.isWithin(parent, id)) return
        write { put(id, (find(id) ?: PendingFolder()).copy(parent = parent.orEmpty())) }
    }

    /** What is in it moves up to where it is. Said of each, because the server may not have heard yet where that is. */
    fun delete(id: String) {
        val tree = tree() ?: return
        val folder = tree.folder(id) ?: return
        write {
            tree.folders.filter { it.parent == id }.forEach { put(it.id, (find(it.id) ?: PendingFolder()).copy(parent = folder.parent.orEmpty())) }
            tree.places.filterValues { it == id }.keys.forEach { place(it, folder.parent) }
            put(id, PendingFolder(deleted = true))
        }
    }

    /** Puts playlists into [folder], or into none. */
    fun put(playlistIds: List<String>, folder: String?) {
        val tree = tree() ?: return
        if (folder != null && tree.folder(folder) == null) return
        val moved = playlistIds.map { reader.playlistOverlay.resolve(it) }.filter { tree.places[it] != folder }
        if (moved.isNotEmpty()) write { moved.forEach { place(it, folder) } }
    }

    /** Sends what waits. What fails for want of an answer stays; the next change or connection sends it. */
    suspend fun flush() = sending.withLock {
        if (cache.playlistFolders() == null) return@withLock
        var refused = false
        try {
            withContext(OutboxRequests) { while (true) { refused = send(next() ?: break) || refused } }
        } catch (_: LibraryRequestFailure) {
        }
        if (refused) reader.rereadList(LibraryQuery.Playlists)
    }

    fun launchFlush() {
        if (!reader.canSend || rows().isEmpty()) return
        reader.scope.launch {
            try { flush() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Throwable) { }
        }
    }

    // ---- What is sent, and in which order ----------------------------------------------------------

    /** Folders before what goes into them, moves in dependency order, and deletions last. */
    private fun next(): List<PendingFolderRow>? {
        val said = cache.playlistFolders() ?: return null
        val rows = rows()
        val folders = rows.filterIsInstance<PendingFolderRow.Folder>()
        val made = folders.filter { it.change.made }
        val updates = folders.filter { !it.change.made && !it.change.deleted }
        (made.firstOrNull(said::canApply)
            ?: made.firstOrNull { row -> made.none { it.target == row.change.parent } }
            ?: made.firstOrNull()
            ?: updates.firstOrNull(said::canApply)
            ?: updates.firstOrNull())?.let { return listOf(it) }
        val places = rows.filterIsInstance<PendingFolderRow.Place>().filterNot { waitsForItsPlaylist(it) }
        places.firstOrNull()?.let { first -> return places.filter { it.folder == first.folder }.take(PLACES_AT_ONCE) }
        return folders.firstOrNull()?.let(::listOf)
    }

    /** A playlist made here has no id that the server knows until it is created there. One that never will be needs no place. */
    private fun waitsForItsPlaylist(row: PendingFolderRow.Place): Boolean {
        if (!row.target.startsWith(LOCAL_PLAYLIST_PREFIX)) return false
        if (queries.selectPendingMutation(cache.serverId, row.target, PlaylistRowKind.Create.field).executeAsOneOrNull() == null) remove(row)
        return true
    }

    /** Whether the server refused. [rows] are one folder, or playlists for the same one. */
    private suspend fun send(rows: List<PendingFolderRow>): Boolean {
        val row = rows.first()
        try {
            val issue = when (row) {
                is PendingFolderRow.Place -> request("moveDulcetPlaylists", rows.map { "playlistId" to it.target } + ("folder" to row.folder.orEmpty())).issueSeq
                is PendingFolderRow.Folder -> when {
                    row.change.deleted -> request("deleteDulcetPlaylistFolder", listOf("id" to row.target)).issueSeq
                    row.change.made -> create(row)
                    else -> change(row)
                }
            }
            database.transaction {
                rows.forEach(::sent)
                // A list asked for later may have been answered first, and without this.
                val said = cache.playlistFolders() ?: return@transaction
                cache.putPlaylistFolders(PlaylistFoldersRead(rows.fold(said, PlaylistFolderTree::after)), maxOf(issue, cache.playlistFoldersReadAt()))
            }
            return false
        } catch (failure: LibraryRequestFailure) {
            val refused = failure.reason in REFUSALS
            // Of a folder that is gone there is nothing left to say. That one could not be moved has to be told.
            if (!refused && (failure.error as? DomainError.Server.Known)?.code != NOT_FOUND) throw failure
            val before = tree()
            database.transaction { rows.forEach(::remove) }
            reader.republishPlaylists(emptySet())
            if (refused && row is PendingFolderRow.Folder) before?.folder(row.target)?.let { folder ->
                val refusal = PlaylistFolderRefusal(folder.name, before.folder(row.change.parent)?.name)
                refusalListeners.forEach { it(refusal) }
            }
            return true
        }
    }

    /** One whose answer was lost is there already, as it was then: whatever changed since is said after it. */
    private suspend fun create(row: PendingFolderRow.Folder): Long {
        val wanted = row.change
        val sent = request("createDulcetPlaylistFolder", listOf("id" to row.target, "name" to wanted.name.orEmpty()) + listOfNotNull(wanted.parent?.takeIf(String::isNotEmpty)?.let { "parent" to it }))
        val made = parseLibraryEnvelope(sent.response.body)?.payload?.get("dulcetPlaylistFolder") as? JsonObject
        return if (made == null || made.words("name") == wanted.name && made.words("parent").orEmpty() == wanted.parent.orEmpty()) sent.issueSeq else change(row)
    }

    private suspend fun change(row: PendingFolderRow.Folder): Long =
        request("updateDulcetPlaylistFolder", listOf("id" to row.target) + listOfNotNull(row.change.name?.let { "name" to it }, row.change.parent?.let { "parent" to it })).issueSeq

    private suspend fun request(method: String, parameters: List<Pair<String, String>>) = reader.sendRepeatedChecked(method, parameters, formPost())

    // ---- The queue ----------------------------------------------------------------------------------

    private fun rows(): List<PendingFolderRow> = queries.selectPendingMutations(cache.serverId).executeAsList().mapNotNull { row ->
        try {
            when (row.field_) {
                FOLDER_FIELD -> PendingFolderRow.Folder(row.target_id, FOLDERS_JSON.decodeFromString(PendingFolder.serializer(), row.value_), row.local_sequence)
                PLACE_FIELD -> PendingFolderRow.Place(row.target_id, row.value_.ifEmpty { null }, row.local_sequence)
                else -> null
            }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun find(folder: String): PendingFolder? = rows().firstNotNullOfOrNull { row -> (row as? PendingFolderRow.Folder)?.takeIf { it.target == folder }?.change }

    private inline fun write(crossinline changes: () -> Unit) {
        reader.checkConfined()
        database.transaction { changes() }
        reader.republishPlaylists(emptySet())
        launchFlush()
    }

    private fun put(folder: String, change: PendingFolder) = replace(folder, FOLDER_FIELD, FOLDERS_JSON.encodeToString(PendingFolder.serializer(), change))

    private fun place(playlist: String, folder: String?) = replace(playlist, PLACE_FIELD, folder.orEmpty())

    private fun replace(target: String, field: String, value: String) {
        queries.deletePendingMutation(cache.serverId, target, field)
        queries.insertPendingMutation(cache.serverId, target, field, value, cache.issue(), cache.now())
    }

    private fun remove(row: PendingFolderRow) = queries.deletePendingMutationIfUnchanged(cache.serverId, row.target, if (row is PendingFolderRow.Folder) FOLDER_FIELD else PLACE_FIELD, row.sequence)

    /** One changed again while it was on its way stays, and the server has the folder now. */
    private fun sent(row: PendingFolderRow) {
        remove(row)
        if (row !is PendingFolderRow.Folder || !row.change.made) return
        val newer = rows().firstOrNull { it is PendingFolderRow.Folder && it.target == row.target } as PendingFolderRow.Folder? ?: return
        if (newer.change.made) queries.updatePendingMutationValue(FOLDERS_JSON.encodeToString(PendingFolder.serializer(), newer.change.copy(made = false)), cache.serverId, newer.target, FOLDER_FIELD, newer.sequence)
    }

    private companion object {
        const val PLACES_AT_ONCE = 100
        const val NOT_FOUND = 70
        val REFUSALS = setOf("conflict", "invalid-request")
    }
}

private const val FOLDERS = "playlist.folders"
private const val FOLDERS_TREE = "tree"
private const val FOLDERS_READ_AT = "readAt"
private const val FOLDER_FIELD = "playlistFolder.change"
private const val PLACE_FIELD = "playlistFolder.place"
private val FOLDERS_JSON = Json { ignoreUnknownKeys = true }
