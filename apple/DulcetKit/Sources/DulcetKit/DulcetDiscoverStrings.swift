import Foundation

extension DulcetStrings {
    static let discoverCredit = dynamicText("discover.discoverCredit", fallback: "Data from MusicBrainz and ListenBrainz")
    static let searchMyLibraryTitle = dynamicText("search.idle.myLibrary", fallback: "Search My Library")
    static let searchNotOnServer = dynamicText("search.missing.title", fallback: "Not on the Server")
    static let searchElsewhereFailed = dynamicText("search.elsewhere.failed", fallback: "Couldn’t Search")
    static let searchShowMore = dynamicText("search.missing.more", fallback: "Show More")
    static let discoverHeld = dynamicText("discover.discoverHeld", fallback: "On the server")
    static let discoverNotHeld = dynamicText("discover.discoverNotHeld", fallback: "Not on the server")
    static let discoverUnknown = dynamicText("discover.discoverUnknown", fallback: "May be on the server")
    static let discoverReadFailed = dynamicText("discover.discoverReadFailed", fallback: "Could not refresh. Your last results are still here.")
    static let discoverLoadFailed = dynamicText("discover.loadFailed", fallback: "Couldn’t load this page.")
    static let discoverSongsFailed = dynamicText("discover.songsFailed", fallback: "Couldn’t load the songs.")
    static let discoverAlbumsFailed = dynamicText("discover.albumsFailed", fallback: "Couldn’t load the albums.")
    static let discoverWaiting = dynamicText("discover.discoverWaiting", fallback: "Not synced yet")
    static let discoverNotSaved = dynamicText("discover.discoverNotSaved", fallback: "Not saved")
    static let discoverAddWish = dynamicText("discover.discoverAddWish", fallback: "Request")
    static let discoverRemoveWish = dynamicText("discover.discoverRemoveWish", fallback: "Cancel Request")
    static let discoverOpenLibrary = dynamicText("discover.discoverOpenLibrary", fallback: "Open")
    static let discoverReject = dynamicText("discover.discoverReject", fallback: "This Isn’t It")
    static let discoverEdition = dynamicText("discover.discoverEdition", fallback: "Edition")
    static let discoverUnknownDate = dynamicText("discover.discoverUnknownDate", fallback: "Date unavailable")
    static let wishlist = dynamicText("discover.wishlist", fallback: "Requests")
    static let wishlistAdded = dynamicText("discover.wishlistAdded", fallback: "Added")
    static let wishlistUpdated = dynamicText("discover.wishlistUpdated", fallback: "Updated")
    static let wishlistNoteUpdated = dynamicText("discover.wishlistNoteUpdated", fallback: "Note updated")
    static let wishlistEmpty = dynamicText("discover.wishlistEmpty", fallback: "No Requests")
    static let wishlistEmptyBody = dynamicText("discover.wishlistEmptyBody", fallback: "Music you ask for shows up here.")
    static let wishlistFilters = dynamicText("discover.wishlistFilters", fallback: "Filter Requests")
    static let wishlistRefresh = dynamicText("discover.wishlistRefresh", fallback: "Refresh Requests")
    static let wishlistNoMatches = dynamicText("discover.wishlistNoMatches", fallback: "No Matching Requests")
    static let wishlistClearFilters = dynamicText("discover.wishlistClearFilters", fallback: "Clear Filters")
    static let wishlistLoading = dynamicText("discover.wishlistLoading", fallback: "Loading Requests")
    static let wishlistHistory = dynamicText("discover.wishlistHistory", fallback: "Include older arrivals")
    static let wishlistKind = dynamicText("discover.wishlistKind", fallback: "Kind")
    static let wishlistState = dynamicText("discover.wishlistState", fallback: "State")
    static let wishlistWanted = dynamicText("discover.wishlistWanted", fallback: "Requested")
    static let wishlistRequested = dynamicText("discover.wishlistRequested", fallback: "Accepted")
    static let wishlistSearching = dynamicText("discover.wishlistSearching", fallback: "Searching")
    static let wishlistUnavailable = dynamicText("discover.wishlistUnavailable", fallback: "Not Found")
    static let wishlistArrived = dynamicText("discover.wishlistArrived", fallback: "Arrived")
    static let wishlistAll = dynamicText("discover.wishlistAll", fallback: "All")
    static let discoverLookupUnavailable = dynamicText("discover.discoverLookupUnavailable", fallback: "This item is not available in the current Library view. Open its album in Library to play it.")
    static func discoverSongsHere(_ count: Int, _ total: Int) -> String {
        dynamicFormatted("discover.songsHere", fallback: "%1$ld of %2$@", count, readerCount(.tracks, total))
    }
    static func discoverPartial(_ count: Int, _ total: Int) -> String {
        dynamicFormatted("discover.discoverPartial", fallback: "%ld of %ld on the server", count, total)
    }
    static func discoverBusy(_ seconds: Int) -> String {
        dynamicFormatted("discover.discoverBusy", fallback: "Server is busy. Try again in %ld seconds.", seconds)
    }
    static func discoverShowingOlderResults(_ age: String) -> String {
        dynamicFormatted("discover.discoverShowingOlderResults", fallback: "Showing results from %@", age)
    }
    static let discoverShowingEarlierResults = dynamicText("discover.discoverShowingEarlierResults", fallback: "Showing earlier results")
    static func discoverUpdated(_ age: String) -> String {
        dynamicFormatted("discover.discoverUpdated", fallback: "Updated %@", age)
    }
    static func discoverEditionTitle(_ date: String, _ count: Int?) -> String {
        guard let count else { return date }
        return dynamicFormatted("discover.discoverEditionTitle", fallback: "%1$@ · %2$@", date, discoverSongCount(count))
    }
    static let discoverTitle = dynamicText("discover.discoverTitle", fallback: "Discover")
    static let discoverTrending = dynamicText("discover.discoverTrending", fallback: "Trending on ListenBrainz")
    static let discoverForYou = dynamicText("discover.discoverForYou", fallback: "For You")
    static let discoverSuggestionsCredit = dynamicText("discover.discoverSuggestionsCredit", fallback: "Suggestions use ListenBrainz")
    static let discoverRecentWishes = dynamicText("discover.discoverRecentWishes", fallback: "Recent Requests")
    static let discoverRecentWishesEmpty = dynamicText("discover.discoverRecentWishesEmpty", fallback: "Music you ask for shows up here.")
    static let discoverAgeUnavailable = dynamicText("discover.discoverAgeUnavailable", fallback: "Age unavailable")
    static let discoverUnavailable = dynamicText("discover.discoverUnavailable", fallback: "Discovery is temporarily unavailable.")
    static let discoverLoading = dynamicText("discover.discoverLoading", fallback: "Loading")
    static let discoverSectionUnavailable = dynamicText("discover.sectionUnavailable", fallback: "Couldn’t load this section.")
    static let discoverPlaylistSearchPrompt = dynamicText("discover.discoverPlaylistSearchPrompt", fallback: "Search public playlists")
    static let discoverShowingAllPlaylists = dynamicText("discover.discoverShowingAllPlaylists", fallback: "Showing all public playlists")
    static let discoverLoadMore = dynamicText("discover.discoverLoadMore", fallback: "Load More")
    static let discoverDone = dynamicText("discover.discoverDone", fallback: "Done")
    static func discoverListens(_ count: Int64) -> String {
        dynamicFormatted("discover.discoverListens", fallback: "%@ listens", count.formatted(.number.notation(.compactName)))
    }
    static func discoverWishFor(_ title: String) -> String {
        dynamicFormatted("discover.discoverWishFor", fallback: "Request %@", title)
    }
    static func discoverShowingResults(_ query: String) -> String {
        dynamicFormatted("discover.discoverShowingResults", fallback: "Showing results for %@", query)
    }
    static func discoverSongPosition(_ position: Int) -> String {
        dynamicFormatted("discover.discoverSongPosition", fallback: "Song %ld", position)
    }
    static func discoverSongCount(_ count: Int) -> String {
        readerCount(.tracks, count)
    }
}
