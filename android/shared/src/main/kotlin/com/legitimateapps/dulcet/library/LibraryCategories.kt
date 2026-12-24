package com.legitimateapps.dulcet.library

/** Destination ownership shared by the phone and television shells. */
public object LibraryCategories {
    public fun rootIds(browse: Boolean, personalLibrary: Boolean): List<String> = if (browse) {
        listOf("artists", "albums", "songs", "genres")
    } else {
        listOf("playlists", "favourites", "downloaded", "wishlist", "pinned", "mostPlayed") +
            if (personalLibrary) listOf("artists", "albums", "songs") else emptyList()
    }

    /** The phone's Library, in the iPhone's order: the person's own list, the server's, or the only one there is. */
    public enum class PhoneList(public val ids: List<String>) {
        MyLibrary(listOf("playlists", "artists", "albums", "songs", "downloaded", "favourites", "wishlist", "pinned")),
        Server(listOf("playlists", "artists", "albums", "songs", "genres")),
        Only(listOf("playlists", "artists", "albums", "songs", "genres", "downloaded", "favourites", "wishlist", "pinned")),
    }

    /** Keep filter keys and ordering consistent; their labels remain platform resources. */
    public fun filterKeys(category: String): List<String> =
        listOf("all", "favorites") + if (category == "downloaded") emptyList() else listOf("downloaded")
}
