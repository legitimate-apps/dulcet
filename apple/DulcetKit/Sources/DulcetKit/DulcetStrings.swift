import Foundation
#if os(iOS)
import UIKit
#endif

enum DulcetStrings {
    static let close = text("action.close", "Close")
    static let signIn = text("account.signIn", "Sign In")
    static let playbackSettings = text("settings.playback", "Playback")
    static let downloadsStorage = text("settings.downloadsStorage", "Downloads & Storage")
    static let streamingConnectAny = text("streaming.connectAny", "Connect a streaming service")
    static let serviceHintStation = text("streaming.hint.station", "Hear new songs on this station")
    static let serviceHintTitle = text("streaming.hint.title", "Hear new songs")
    static let serviceHintConnect = text("streaming.hint.connect", "Connect a Streaming Service")
    static let serviceHintConnectShort = text("streaming.hint.connectShort", "Connect")
    static func serviceHintWith(_ services: String) -> String { formatted("streaming.hint.with", "with %@", services) }
    /// The first services by name, and whether there are more; nil without any.
    static func serviceNames(_ services: [String], most: Int, kinds: [String: DulcetStreamingKind] = [:]) -> String? {
        let names = services.prefix(most).map { kinds[$0]?.name ?? DulcetStreamedSong.name(of: $0) }
        guard !names.isEmpty else { return nil }
        return services.count > most ? formatted("streaming.hint.more", "%@ and more", names.joined(separator: ", ")) : names.formatted(.list(type: .and))
    }
    static let streamingEnded = text("streaming.ended", "Sign-in ended before you could connect.")
    static let streamingNeedsApp = text("streaming.needsApp", "Needs Dulcet on your phone")
    static let streamingUsePhone = text("streaming.usePhone", "Use Dulcet on your phone")
    static let streamingHomeOnly = text("streaming.homeOnly", "Your phone needs to be on the same Wi-Fi.")
    static let streamingScan = text("streaming.scan", "Scan with your phone’s camera")
    static func streamingFor(_ service: String, _ person: String) -> String {
        formatted("streaming.for", "Connecting %@ for %@", service, person)
    }
    static let streamingWithPhone = text("streaming.withPhone", "Connect with your phone")
    static let streamingOnPhone = text("streaming.onPhone", "or in Dulcet on your phone: Account › Streaming Services")
    static let streamingSquare = text("streaming.square", "Square code that opens Streaming Services in Dulcet on your phone")
    static let serviceHintStations = text("streaming.hint.stations", "Hear new songs on your stations")
    static let streamingServices = text("settings.streaming", "Streaming Services")
    static let streamingNotWorking = text("streaming.notWorking", "Not working")
    static func streamingSharedBy(_ name: String) -> String { formatted("streaming.sharedBy", "Shared by %@", name) }
    static let streamingShared = text("streaming.shared", "Shared on this server")
    static let streamingOwnAccount = text("streaming.ownAccount", "Use your own account")
    static let streamingAskSharer = text("streaming.askSharer", "Ask the person who runs your server to sign in again.")
    static let streamingNotConnected = text("streaming.notConnected", "Not Connected")
    static let streamingDisconnect = text("streaming.disconnect", "Disconnect")
    static func streamingDisconnectAsk(_ service: String) -> String { formatted("streaming.disconnect.ask", "Disconnect %@?", service) }
    static let streamingSignInAgain = text("streaming.signInAgain", "Sign In Again")
    static let streamingMoreOptions = text("streaming.moreOptions", "More Options")
    static let streamingMore = text("streaming.more", "More")
    static let streamingUntested = text("streaming.untested", "Untested")
    static let streamingHelp = text("streaming.help", "Help")
    static let streamingContinue = text("streaming.continue", "Continue")
    static func streamingConfirmAccount(_ name: String) -> String {
        formatted("streaming.confirmAccount", "Signed in as %@ on this phone. Is that the account on the TV?", name)
    }
    static func streamingOtherPerson(_ name: String?) -> String { formatted("streaming.otherPerson", "This TV is signed in as %@", name ?? "") }
    static func streamingOtherPersonHelp(_ name: String?) -> String {
        formatted("streaming.otherPerson.help", "Sign in as %@ on this phone, or connect on the TV.", name ?? "")
    }
    static func streamingConnect(_ service: String) -> String { formatted("streaming.connect", "Connect %@", service) }
    static let serverSettings = text("settings.server", "Server")
    static let serverRequests = text("server.requests", "Requests")
    static let serverSendTo = text("server.requests.sendTo", "Send to")
    static let serverSendOff = text("server.requests.off", "Off")
    static let serverSendProgram = text("server.requests.program", "Another Program")
    static let lidarr = text("server.lidarr", "Lidarr")
    static let lidarrAddress = text("server.lidarr.address", "Address")
    static let lidarrKey = text("server.lidarr.key", "API Key")
    static let lidarrFolder = text("server.lidarr.folder", "Folder")
    static let lidarrQuality = text("server.lidarr.quality", "Quality")
    static let lidarrMetadata = text("server.lidarr.metadata", "Metadata")
    static let lidarrConnect = text("server.lidarr.connect", "Connect")
    static let lidarrTest = text("server.lidarr.test", "Test")
    static let lidarrConnected = text("server.lidarr.connected", "Connected")
    static let lidarrWrongKey = text("server.lidarr.wrongKey", "Wrong API key")
    static let lidarrNotLidarr = text("server.lidarr.notLidarr", "That isn't Lidarr")
    static let lidarrTooOld = text("server.lidarr.tooOld", "Lidarr is too old")
    static let lidarrNoRecycleBin = text("server.lidarr.noRecycleBin", "Set a Recycling Bin in Lidarr first")
    static let lidarrNoAnswer = text("server.lidarr.noAnswer", "No answer")
    static let serverUnmatched = text("server.unmatched", "Needs an Album")
    static let serverAlbumLink = text("server.unmatched.link", "MusicBrainz Album Link")
    static let serverAlbumSearch = text("server.unmatched.search", "Search MusicBrainz")
    static let serverAlbumUse = text("server.unmatched.use", "Use This Album")
    static let serverPeople = text("server.people", "Can Add Playlists to Server Library")
    static let serverPasswordTitle = text("server.password.title", "Enter Your Password")
    static let serverUnencrypted = text("server.password.unencrypted", "This connection isn't encrypted.")
    static let serverProblemPassword = text("server.problem.password", "Password needed")
    static let serverProblemNotAllowed = text("server.problem.notAllowed", "Only for administrators")
    static let serverProblemSetAtStart = text("server.problem.setAtStart", "Set on the server")
    static let serverProblemBusy = text("server.problem.busy", "Try again in a minute")
    static let serverProblemUnreachable = text("server.problem.unreachable", "Server not reached")
    static let serverProblemRefused = text("server.problem.refused", "Didn't work")
    static let accountShortFooter = text("account.shortFooter", "Your password is kept in the Keychain.")
    static let noServerTitle = text("library.noServer", "No Server Connected")
    static let noServerBody = text("library.noServerBody", "Connect a server to start listening.")
    static let clearCacheTitle = text("offline.clear.title", "Clear Streaming Cache?")
    static let clearCacheBody = text("offline.clear.body", "Downloaded music stays on this device.")
    static let appName = text("app.name", "Dulcet")
    static let addToLibrary = text("action.library.add", "Add to My Library")
    static let removeFromLibrary = text("action.library.remove", "Remove from My Library")
    static let remove = text("action.remove", "Remove")
    static func removeFromLibraryQuestion(_ song: String) -> String {
        formatted("library.remove.song.question", "Remove “%@” from My Library?", song)
    }
    static func removeFromLibraryQuestion(_ count: Int) -> String {
        pluralized("library.remove.songs.question", fallback: "Remove %d songs from My Library?", count: count)
    }
    static let menuHelp = text("menu.help", "Dulcet Help")
    static let removeAlbumFromLibrary = text("action.library.removeAlbum", "Remove Album from My Library")
    static let myLibraryRefresh = text("myLibrary.refresh", "Refresh Library")
    static let myLibraryRefreshFailedTitle = text("myLibrary.refreshFailedTitle", "Couldn\u{2019}t Refresh")
    static func myLibraryRefreshFailed(_ phrase: String) -> String {
        formatted("myLibrary.refreshFailed", "Couldn\u{2019}t refresh your library. %@", phrase)
    }
    static let myLibraryTitle = text("myLibrary.title", "My Library")
    static let serverLibraryTitle = text("serverLibrary.title", "Server Library")
    static func libraryLine(_ library: String, _ count: String) -> String { formatted("library.line", "%1$@ \u{00B7} %2$@", library, count) }
    static let showInServerLibrary = text("library.showInServer", "Show in Server Library")
    static func albumsAndSongs(_ albums: String, _ songs: String) -> String { formatted("library.albumsAndSongs", "%1$@, %2$@", albums, songs) }
    static func fold(_ list: String) -> String { formatted("library.fold", "Hide %@", list) }
    static func unfold(_ list: String) -> String { formatted("library.unfold", "Show %@", list) }
    static let newInMyLibrary = text("myLibrary.new", "New in My Library")
    static let recentlyDownloaded = text("downloaded.recent", "Recently Downloaded")
    static let newOnServer = text("serverLibrary.new", "New on the Server")
    static let openServerLibrary = text("serverLibrary.open", "Open Server Library")
    static let noAlbums = text("myLibrary.none.albums", "No Albums")
    static let noArtists = text("myLibrary.none.artists", "No Artists")
    static let noSongs = text("myLibrary.none.songs", "No Songs")
    static let loadingAllAlbums = text("reader.loadingAllAlbums", "Loading all albums…")
    static let browseServerAlbums = text("myLibrary.browseServerAlbums", "Browse Server Albums")
    static let browseServerArtists = text("myLibrary.browseServerArtists", "Browse Server Artists")
    static let myLibrarySongs = text("myLibrary.songs", "Songs")
    static let offlineMusic = text("offline.music", "Offline Music")
    static let downloadsOff = text("offline.downloadsOff", "Downloads are turned off for your account.")
    static let offlineAutomaticDownloads = text("offline.automaticDownloads", "Automatic Downloads")
    #if os(macOS)
    static let downloadAtmos = text("offline.downloadAtmos.mac", "Download Dolby Atmos")
    #else
    static let downloadAtmos = text("offline.downloadAtmos", "Download in Dolby Atmos")
    #endif
    static let automaticDownloadsOffTitle = text("offline.automaticOff.title", "Turn Off Automatic Downloads?")
    static let turnOff = text("offline.automaticOff.action", "Turn Off")
    static func automaticDownloadsOffBody(songs: Int, size: String) -> String {
        formatted("offline.automaticOff.body", "%1$@ (%2$@) will be removed from this device. Music you downloaded yourself stays.",
                  readerCount(.tracks, songs), size)
    }
    static let offlineAutomaticDownloadsOnCellular = text("offline.automaticDownloads.cellular", "Download Over Cellular")
    static let offlineDownloads = text("offline.downloads", "Downloads")
    static let offlineStreamingCache = text("offline.streamingCache", "Streaming Cache")
    static let offlineCacheSection = text("offline.cache.section", "Cache")
    static let offlineArtworkCache = text("offline.artworkCache", "Artwork Cache")
    static let offlineCacheSize = text("offline.cacheSize", "Cache Size")
    static let offlineCacheOff = text("offline.cache.off", "Off")
    static let offlineCache256MB = text("offline.cache.256mb", "256 MB")
    static let offlineCache512MB = text("offline.cache.512mb", "512 MB")
    static let offlineCache1GB = text("offline.cache.1gb", "1 GB")
    static let offlineCache2GB = text("offline.cache.2gb", "2 GB")
    static let offlineClearCache = text("offline.cache.clear", "Clear Streaming Cache")
    static let keepDownload = text("action.download.keep", "Keep Download")
    static let offlineStorage = text("offline.storage", "Storage")
    static func clearCacheBody(size: String) -> String {
        formatted("offline.clear.bodySized", "This removes %@ of cached music. Downloaded music stays on this device.", size)
    }
    static func offlineDownloadProgress(completed: Int, remaining: Int) -> String {
        if remaining == 0 { return formatted("album.downloadedCount", "%@ downloaded", readerCount(.tracks, completed)) }
        return formatted("offline.downloadProgress", "%1$@ downloaded · %2$@ remaining", groupedNumber(completed), groupedNumber(remaining))
    }
    static func offlineDownloadWaitingForWiFi(completed: Int, waiting: Int) -> String {
        if completed > 0 {
            return formatted(
                "offline.downloadProgress.waitingForWiFi",
                "%1$@ downloaded · %2$@ to download on Wi-Fi",
                groupedNumber(completed),
                groupedNumber(waiting)
            )
        }
        return formatted(
            "offline.downloadProgress.waitingForWiFiOnly",
            "%@ to download on Wi-Fi",
            groupedNumber(waiting)
        )
    }
    static let myLibraryEmptyTitle = text("myLibrary.empty.title", "Your Library Starts Here")
    static let findMusic = text("myLibrary.findMusic", "Find Music")
    static let sidebar = text("sidebar.title", "Sidebar")
    static let homeTab = text("sidebar.home", "Home")
    static let newTab = text("sidebar.new", "New")
    static let radioTab = text("sidebar.radio", "Radio")
    static let radioMadeForYou = text("radio.yours", "Made for You")
    static let radioDiscovery = text("radio.discovery", "Discovery")
    static let radioNoStations = text("radio.none", "No Stations Yet")
    static let radioPlaying = text("radio.playing", "Playing")
    static let radioPaused = text("radio.paused", "Paused")
    static let radioTapToPause = text("radio.tapToPause", "Pauses the station")
    static let radioTapToPlay = text("radio.tapToPlay", "Plays the station")
    static func radioNothingToPlay(_ title: String) -> String { formatted("radio.nothing", "%@ has nothing to play right now.", title) }
    static func radioCouldNotStart(_ title: String) -> String { formatted("radio.failed", "Couldn't start %@.", title) }
    static let homeEmptyTitle = text("home.empty.title", "Nothing Played Yet")
    static let homeScanningTitle = text("home.scanning.title", "Your Server Is Adding Music")
    static let filterNoFavorites = text("filter.noFavorites", "No Favorites")
    static let filterNothingDownloaded = text("filter.nothingDownloaded", "Nothing Downloaded")
    static let filterShowAll = text("filter.showAll", "Show All")
    static let homeHearTheRest = text("home.hearTheRest", "Hear the Rest")
    static let homeBecauseYouPlayAnyone = text("home.because", "Because You Play")
    static func homeBecauseYouPlay(_ artist: String) -> String { formatted("home.becauseArtist", "Because You Play %@", artist) }
    static func homeSongsSaved(_ saved: Int, of total: Int) -> String {
        formatted("home.songsSaved", "%1$@ of %2$@", saved.formatted(), readerCount(.tracks, total))
    }
    /// The count stays in one piece when a narrow card wraps the line.
    static func homePickSongsSaved(_ artist: String, _ saved: String) -> String {
        formatted("home.pick.songsSaved", "%1$@ · %2$@", artist, saved.replacingOccurrences(of: " ", with: "\u{00A0}"))
    }
    static func homePickNewFrom(_ artist: String) -> String { formatted("home.pick.newFrom", "New from %@", artist) }
    static let newReleases = text("new.releases", "New Releases")
    static let newSongs = text("new.songs", "Best New Songs")
    static let newJustAdded = text("new.justAdded", "Just Added")
    static let newEssentials = text("new.essentials", "Essentials You Haven't Played")
    static let newTopSongs = text("new.topSongs", "Top Songs")
    static let newChristmas = text("new.christmas", "Christmas")
    static let newHiRes = text("new.hiRes", "In Hi-Res")
    static let newTopSongsToday = text("new.topSongsToday", "Top Songs Today")
    static let newTopAlbumsToday = text("new.topAlbumsToday", "Top Albums Today")
    static let newPopularPlaylists = text("new.popularPlaylists", "Popular Playlists")
    static let homeSimilarArtists = text("home.similarArtists", "Artists You Might Like")
    static let newNotOnServer = text("new.notOnServer", "Not on Your Server Yet")
    static let newMoreToExplore = text("new.moreToExplore", "More to Explore")
    static let newLabelAlbum = text("new.label.album", "New Album")
    static let newLabelEP = text("new.label.ep", "New EP")
    static let newLabelSingle = text("new.label.single", "New Single")
    static let newLabelUnplayed = text("new.label.unplayed", "You Haven't Played This")
    static let newLabelSeason = text("new.label.season", "For the Season")
    static let newLabelJustAdded = text("new.label.justAdded", "Just Added")
    static let newLabelFromServer = text("new.label.fromServer", "From Your Server")
    static func newCardCaption(_ date: String, _ songs: String) -> String { formatted("new.card.caption", "%1$@ · %2$@", date, songs) }
    static func newReleased(_ date: String) -> String { formatted("new.released", "Released %@", date) }
    static func newOut(_ date: String) -> String { formatted("new.out", "Out %@", date) }
    static let homeTitle = text("home.title", "Find your next listen")
    static let homeBody = text("home.body", "Your music, ready when you are. Return to an album, revisit a favorite or explore your server.")
    static let continueListening = text("home.continue", "Continue Listening")
    static let resume = text("action.resume", "Resume")
    static let homeRefresh = text("home.refresh", "Refresh")
    static let homeRecent = text("home.recent", "Recently Played")
    static let homeRecentPlaylists = text("home.recentPlaylists", "Recently Played Playlists")
    static let homeFrequent = text("home.frequent", "Heavy Rotation")
    static let homeRediscover = text("home.rediscover", "Rediscover")
    static let homeDailyMix = text("home.dailyMix", "Daily Mix")
    static let homeFavourites = text("home.favourites", "Your Favorites")
    static let homeArtistStation = text("home.artistStation", "From Your Artists")
    static let homeGenreStation = text("home.genreStation", "From Your Genres")
    static let homeRandom = text("home.random", "Explore Your Server")
    static let createStation = dynamicText("station.create", fallback: "Create Station")
    static func stationName(_ title: String) -> String { dynamicFormatted("station.name", fallback: "%@ Station", title) }
    static func homePlay(_ title: String) -> String { formatted("home.play", "Play %@", title) }
    static let homeTopPicks = text("home.topPicks", "Top Picks for You")
    static let homePickMadeForYou = text("home.pick.madeForYou", "Made for You")
    static let homePickJumpBackIn = text("home.pick.jumpBackIn", "Jump Back In")
    static func homePickBecauseYouPlay(_ artist: String) -> String {
        formatted("home.pick.becauseYouPlay", "Because You Listen to %@", artist)
    }
    static func homePickBecauseYouLove(_ genre: String) -> String {
        formatted("home.pick.becauseYouLove", "Because You Love %@", genre)
    }
    static let homePickRediscover = text("home.pick.rediscover", "Rediscover")
    static let homePickOnRepeat = text("home.pick.onRepeat", "On Repeat")
    static let homePickJustAdded = text("home.pick.justAdded", "Just Added")
    static func homeArtistMix(_ artist: String) -> String { formatted("home.artistMix", "%@ Mix", artist) }
    static func homeGenreMix(_ genre: String) -> String { formatted("home.genreMix", "%@ Mix", genre) }
    static let homeFavouritesMix = text("home.favouritesMix", "Favorites Mix")
    static func homeMoreFrom(_ artist: String) -> String { formatted("home.moreFrom", "More from %@", artist) }
    static func homeMoreGenre(_ genre: String) -> String { formatted("home.moreGenre", "More %@", genre) }
    static func homeArtistsAndMore(_ artists: String) -> String {
        formatted("home.artistsAndMore", "%@ and more", artists)
    }
    static func homePickOpen(_ reason: String, _ title: String, _ subtitle: String) -> String {
        formatted("home.pick.open", "%@: %@, %@", reason, title, subtitle)
    }
    static let library = text("sidebar.library", "Library")
    static let search = text("sidebar.search", "Search")
    static let nowPlaying = text("sidebar.nowPlaying", "Now Playing")
    static let settings = text("sidebar.settings", "Connection")
    static let browseSection = text("sidebar.browseSection", "Browse")
    static let accountSection = text("sidebar.accountSection", "Account")
    static let noServer = text("sidebar.noServer", "No Server Connected")
    static let online = text("status.online", "Online")
    static let disconnected = text("status.disconnected", "Disconnected")
    static let connectionFailed = text("status.connectionFailed", "Connection Failed")
    static let offline = text("status.offline", "Offline")
    static let albums = text("library.albums", "Albums")
    static let artists = text("library.artists", "Artists")
    static let recentlyAdded = text("library.recentlyAdded", "Recently Added")
    static let songs = text("library.songs", "songs")
    static let tracks = text("library.tracks", "songs")
    static let playAll = text("action.playAll", "Play All")
    static let shuffle = text("action.shuffle", "Shuffle")
    static let connectServer = text("action.connectServer", "Connect a Server")
    static let reconnect = text("action.reconnect", "Reconnect")
    static let tryAgain = text("action.tryAgain", "Try Again")
    static let signInAgain = text("action.signInAgain", "Sign In Again")
    static let learnMore = text("action.learnMore", "Learn More")
    static let connectionSettings = text("action.connectionSettings", "Review Connection Settings")
    static let openCertificateHelp = text("action.certificateHelp", "Open CA Installation Guide")
    static let openLocalNetworkSettings = text("action.localNetworkSettings", "Open Settings")
    static let more = text("action.more", "More")
    static let play = text("action.play", "Play")
    static let download = text("action.download", "Download")
    static let removeDownload = text("action.download.remove", "Remove Download")
    static func playlistDownloading(_ completed: Int, of total: Int) -> String {
        formatted("download.playlist.progress", "Downloading %1$@ of %2$@", groupedNumber(completed), groupedNumber(total))
    }
    /// The person looking at a playlist several people share, and the first letter on their disc.
    static let you = text("person.you", "You")
    /// Said after a song's own words, for the disc at the end of its row.
    static let playlistAddedByYou = text("playlist.addedBy.you", "added by you")
    static func playlistAddedBy(_ name: String) -> String { formatted("playlist.addedBy", "added by %@", name) }
    static let playlistDownloadWaiting = text("download.playlist.waiting", "Waiting to Download")
    static let downloadNotEnoughSpace = text("download.notEnoughSpace", "Not Enough Space")
    static let downloadWaitingForWiFi = text("download.state.waitingForWiFi", "Downloads on Wi-Fi")
    static let downloadNow = text("action.download.now", "Download Now")
    static let downloadQueued = text("download.state.queued", "Queued")
    static let downloading = text("download.state.downloading", "Downloading")
    static let downloaded = text("download.state.downloaded", "Downloaded")
    static let retryDownload = text("action.download.retry", "Retry Download")
    static let downloadAgain = text("action.download.again", "Download Again")
    static let downloadFailed = text("download.state.failed", "Download Failed")
    #if os(macOS)
    static let downloadStoppedNotice = text(
        "download.stopped.retryLimit.mac",
        "Download stopped after repeated failures. To try again, choose Retry Download in the song's menu."
    )
    #elseif os(tvOS)
    static let downloadStoppedNotice = text(
        "download.stopped.retryLimit.tv",
        "Download stopped after repeated failures. To try again, choose Retry Download in the song's menu."
    )
    #else
    static let downloadStoppedNotice = text(
        "download.stopped.retryLimit",
        "Download stopped after repeated failures. To try again, choose Retry Download in the song's menu."
    )
    #endif
    static let playbackRetryStoppedShort = text(
        "player.failed.retryLimit.short",
        "Stopped retrying after repeated failures"
    )
    static let playbackRetryStoppedBody = text(
        "player.failed.retryLimit.body",
        "Dulcet stopped retrying this song after repeated failures. Choose Try Again when you want to retry."
    )
    static let downloadMissing = text("download.state.missing", "Download Missing")
    static let downloadMissingOfflineHint = text(
        "download.missing.offlineHint",
        "This download is missing from this device. Connect to your server to download it again."
    )
    static let downloadKeptByAutomatic = text(
        "download.removed.keptAutomatic",
        "Still kept by Automatic Downloads or a downloaded playlist."
    )
    static func missingDownloadsNotice(count: Int) -> String {
        if count == 1 {
            return text(
                "download.missing.notice.singular",
                "A downloaded song is missing from this device and can be downloaded again."
            )
        }
        return formatted(
            "download.missing.notice.plural",
            "%@ downloaded songs are missing from this device and can be downloaded again.",
            groupedNumber(count)
        )
    }
    static let downloadUpdateAvailable = text(
        "download.state.updateAvailable",
        "Downloaded · Update Available"
    )
    static let pause = text("action.pause", "Pause")
    static let previous = text("action.previous", "Previous Song")
    static let next = text("action.next", "Next Song")
    static let repeatMode = text("action.repeat", "Repeat Mode")
    static let repeatOff = text("player.repeat.off", "Off")
    static let repeatAll = text("player.repeat.all", "Repeat All")
    static let repeatOne = text("player.repeat.one", "Repeat One")
    static let playbackMenu = text("menu.playback", "Playback")
    static let turnShuffleOn = text("menu.playback.shuffleOn", "Turn Shuffle On")
    static let turnShuffleOff = text("menu.playback.shuffleOff", "Turn Shuffle Off")
    static let seekForward15Seconds = text(
        "menu.playback.seekForward15",
        "Seek Forward 15 Seconds"
    )
    static let seekBackward15Seconds = text(
        "menu.playback.seekBackward15",
        "Seek Backward 15 Seconds"
    )

    static func repeatMenuValue(_ value: String) -> String {
        formatted("menu.playback.repeatValue", "Repeat: %@", value)
    }
    static let controlOn = text("control.on", "On")
    static let controlOff = text("control.off", "Off")
    static let buffering = text("player.buffering", "Buffering…")
    static let favorite = text("action.favorite", "Add to Favorites")
    static let unfavorite = text("action.unfavorite", "Remove from Favorites")
    static let favoriteShort = text("action.favorite.short", "Favorite")
    static let unfavoriteShort = text("action.unfavorite.short", "Unfavorite")
    static let shareShort = text("action.share.short", "Share")
    static let volume = text("action.volume", "Volume")
    static let queue = text("player.queue", "Queue")
    static let playingOn = text("player.playingOn", "Playing on")
    static let firstRunTitle = text("empty.title", "Your Music, Wherever You Listen")
    static let connectedEmptyTitle = text("library.empty.connected.title", "This Library Is Empty")
    static let savedAccountDisconnectedBody = text("library.savedAccount.disconnected.body", "This server account is saved, but Dulcet has not connected during this launch.")
    static let savedAccountDisconnectedFootnote = text("library.savedAccount.disconnected.footnote", "Dulcet reconnects automatically when the server is reachable.")
    static let libraryLoadingTitle = text("library.loading.title", "Reading your library…")
    static let libraryLoadingBody = text("library.loading.body", "Fetching artists and albums from your server.")
    static let libraryErrorTitle = text("library.error.title", "The Library Could Not Be Loaded")
    static let libraryErrorTimeout = text("library.error.timeout", "The server took too long to return the library.")
    static let libraryErrorAuthentication = text("library.error.authentication", "The server no longer accepts this account. Review the connection settings and connect again.")
    static let libraryErrorSecurity = text("library.error.security", "A security or certificate check stopped the library request.")
    static let libraryErrorProtocol = text("library.error.protocol", "The server returned a library response Dulcet could not read.")
    static let libraryErrorGeneric = text("library.error.generic", "Check the server and network, then try again.")
    static let albumTracksLoading = text("album.tracks.loading", "Reading this album\u{2026}")
    static let albumTracksErrorTitle = text("album.tracks.error.title", "This Album\u{2019}s Songs Could Not Be Read")
    static let albumTracksRetry = text("album.tracks.retry", "Try Again")
    static let libraryTracksLoading = text("library.tracks.loading", "Song lists are still loading.")
    static let nowPlayingPreparingTitle = text("player.preparing.title", "Preparing playback…")
    static let nowPlayingPreparingBody = text("player.preparing.body", "Dulcet is opening the selected song.")
    static let nowPlayingFailedTitle = text("player.failed.title", "This Song Could Not Be Played")
    static let nowPlayingFailedBody = text("player.failed.body", "Return to your library and choose another song.")
    static let nowPlayingUnavailableTitle = text("player.unavailable.title", "Nothing Playing")
    static let nowPlayingUnavailableBody = text("player.unavailable.body", "Choose a song from your library.")
    static let searchTitle = text("search.title", "Search")
    static let searchPrompt = text("search.prompt", "Search")
    static let searchClearQuery = text("search.clearQuery", "Clear Search")
    static let searchSummary = text("search.summary", "Results come from the connected server. Search begins after two characters.")
    static let searchIdleTitle = text("search.idle.title", "Search Your Server")
    static let searchIdleBody = text("search.idle.body", "Find artists, albums and songs on your server.")
    static let searchLoading = text("search.loading", "Searching the server…")
    static let searchEmptyTitle = text("search.empty.title", "No Results")
    static let searchEmptyBody = text("search.empty.body", "Check the spelling or try a different artist, album or song.")
    static let searchErrorTitle = text("search.error.title", "Search Could Not Be Completed")
    static let searchErrorBody = text("search.error.body", "Check the server and network, then try again.")
    static let searchRetry = text("search.retry", "Try Again")
    static let searchShowMoreSongs = text("search.showMoreSongs", "Show More Songs")
    static let searchShowMoreAlbums = text("search.showMoreAlbums", "Show More Albums")
    static let searchShowMoreArtists = text("search.showMoreArtists", "Show More Artists")
    static let searchSongType = text("search.kind.song", "Song")
    static let loadMoreTracks = text("search.more.tracks", "More Songs")
    static let loadMoreAlbums = text("search.more.albums", "More Albums")
    static let loadMoreArtists = text("search.more.artists", "More Artists")
    static let loadingMore = text("search.more.loading", "Loading more…")
    static let bestMatches = text("search.bestMatches", "Best Matches")
    static let searchTopResult = text("search.topResult", "Top Result")
    static let searchTopResults = text("search.topResults", "Top Results")
    static let album = text("search.kind.album", "Album")
    static let artist = text("search.kind.artist", "Artist")
    static let track = text("search.kind.track", "Song")
    static let searchKindPlaylist = text("search.kind.playlist", "Playlist")
    static let tlsTitle = text("tls.title", "This Server’s Certificate Isn’t Trusted")
    static let tlsBody = text("tls.body", "Dulcet stopped before sending your password.")
    static let tlsWhy = text("tls.why", "Why Dulcet stopped the connection")
    static let tlsRemedyTitle = text("tls.remedyTitle", "How to reconnect safely")
    static let tlsRemedyBody = text("tls.remedyBody", "Fix or renew the server certificate. If your server uses a private certificate authority, install that CA at the operating-system level, then try again.")
    static let offlineTitle = text("offline.title", "Browsing saved library metadata")
    static let offlineBody = text("offline.body", "Album and song details are available. Music remains on your server, so playback returns when the connection does.")
    static let offlineUnavailable = text("offline.unavailable", "Unavailable offline")
    static let trackStreamingUnavailable = text("track.streamingUnavailable", "Streaming unavailable")
    static let lastSynced = text("offline.lastSynced", "Last synced")
    static let disc = text("album.disc", "Disc")
    static let duration = text("track.duration", "Duration")
    static let withoutAlbum = text("track.withoutAlbum", "Single · no album")
    static let controlBad = text("control.bad", "DELIBERATELY BAD CONTROL")
    static let accountConnectTitle = text("account.connect.title", "Connect Your Music Server")
    static let accountConnectBody = text("account.connect.body", "Enter your server’s address and your account there.")
    static let accountDetails = text("account.connect.details", "Server account")
    static let serverAddress = text("account.connect.server", "Server address")
    static let serverAddressPlaceholder = text("account.connect.server.placeholder", "https://music.example.com")
    static let username = text("account.connect.username", "Username")
    static let password = text("account.connect.password", "Password")
    static let allowLocalHTTP = text("account.connect.localHTTP", "Allow HTTP on this local network")
    static let allowLocalHTTPHint = text("account.connect.localHTTP.hint", "Use only for a server you control on a private local network.")
    static let connect = text("account.connect.submit", "Connect")
    static let connecting = text("account.connect.progress", "Connecting to the server…")
    static let connectingBody = text("account.connect.progress.body", "Dulcet is checking the server, signing in, and reading account capabilities. You can cancel at any time.")
    static let cancel = text("action.cancel", "Cancel")
    static let accountCredentialFootnote = text("account.connect.keychain", "Dulcet keeps your password in the Keychain.")
    static let savedAccountReconnectBody = text("account.connect.saved.body", "This account is saved. Dulcet reconnects automatically when the server is reachable.")
    static let connectionLocalNetworkBlocked = text("account.connections.localNetworkBlocked", "Local Network access blocked")
    static let connectionsAutomatic = text("account.connections.automatic", "Automatic · Uses the server administrator’s connection order")
    static let connectionDifferentServer = text("account.connections.differentServer", "Different server · Connection refused")
    static func connectionLastChecked(_ timestamp: String) -> String {
        formatted("account.connections.lastChecked", "Last checked: %@", timestamp)
    }
    static func removeConnectionNamed(_ name: String) -> String {
        formatted("account.connections.remove.named", "Remove connection: %@", name)
    }
    static let connectionsTitle = text("account.connections.title", "Connections")
    static let connectionCurrentHTTPS = text("account.connections.current", "Current HTTPS connection")
    static let connectionVerifiedHTTPS = text("account.connections.verified", "Verified HTTPS connection")
    static let connectionUnavailable = text("account.connections.unavailable", "Unavailable")
    static let removeConnection = text("account.connections.remove", "Remove Connection")
    static let connectionHTTPSAddress = text("account.connections.httpsAddress", "HTTPS server address")
    static let upgradeConnectionHTTPS = text("account.connections.upgrade", "Upgrade to HTTPS")
    static let addHTTPSConnection = text("account.connections.add_https", "Add HTTPS Connection")
    static let verifyConnections = text("account.connections.verify", "Verify Connections")
    static let connectionsOfflineDownloads = text("account.connections.offline", "Offline · Your downloads are available")
    static let savedServers = text("account.savedServers.title", "Servers")
    static let currentServer = text("account.savedServers.current", "Current server")
    static let addServer = text("account.savedServers.add", "Add Server")
    static let plainHTTPOfferTitle = text("account.plainHTTP.title", "Connect Without Encryption?")
    static let plainHTTPOfferConnect = text("account.plainHTTP.connect", "Connect")
    static func plainHTTPOfferBody(_ address: String) -> String {
        formatted("account.plainHTTP.body", "%@ has no encrypted connection. Others on this network could listen in and get into your account. Connect only if this is your server at home.",
                  address.replacingOccurrences(of: "http://", with: ""))
    }
    static let serverReplacementTitle = text("account.replace.confirm.title", "Replace This Server’s Local Data?")
    static let serverReplacementAction = text("account.replace.confirm.action", "Remove Downloads and Connect")
    static func serverReplacementBody(downloadCount: Int) -> String {
        formatted("account.replace.confirm.body", "Connecting will remove %@ downloads and rebuild this server’s library, queue and saved position. Other saved servers are kept.", groupedNumber(downloadCount))
    }
    static let tvTextEntryHint = text("account.connect.tv.textEntryHint", "Select a field to enter text with the Apple TV keyboard or a nearby Apple device.")
    static let signOut = text("account.remove.action", "Sign Out")
    static let signOutConfirmationTitle = text("account.remove.confirm.title", "Sign Out of This Server?")
    static func signOutConfirmationBody(downloads: Int) -> String {
        downloads == 1 ? text("account.remove.confirm.body.one", "Its download will be removed from this device.")
            : formatted("account.remove.confirm.body.many", "Its %@ downloads will be removed from this device.", groupedNumber(downloads))
    }
    static let signingOut = text("account.remove.progress.title", "Signing out…")
    static let signOutErrorTitle = text("account.remove.error.title", "Dulcet Couldn’t Finish Signing Out")
    static let signOutErrorBody = text("account.remove.error.body", "You’re still signed in.")
    static let keepAccount = text("account.remove.keep", "Keep Account")
    static func signOutConfirmationTitle(_ address: String) -> String {
        formatted("account.remove.confirm.titleNamed", "Sign Out of %@?", address)
    }
    static let notConnected = text("status.notConnected", "Not Connected")
    static let streamingQualityTitle = text("settings.streamingQuality.title", "Audio Quality")
    static let streamingQualityUnmetered = text("settings.streamingQuality.unmetered", "Wi-Fi Streaming")
    static let streamingQualityMetered = text("settings.streamingQuality.metered", "Cellular Streaming")
    static let streamingQualityStandardNetworks = text("settings.streamingQuality.standardNetworks", "Streaming")
    static let streamingQualityLimitedNetworks = text("settings.streamingQuality.limitedNetworks", "Streaming on Limited Networks")
    static let downloadQualityRow = text("settings.downloadQuality.row", "Downloads")
    static let streamingQualityLimitedFootnote = text("settings.streamingQuality.limitedFootnote", "A limited network is a personal hotspot or Low Data Mode. Changes apply to the next song.")
    static let streamingQualityAutomatic = text("settings.streamingQuality.automatic", "Automatic")
    static let streamingQualityAutomaticFootnote = text("settings.streamingQuality.automaticFootnote", "Automatic plays the original when your connection can keep up, and a lighter version when it can't.")
    static let streamingQualityOriginal = text("settings.streamingQuality.original", "Original")
    static func streamingQualityKbps(_ kbps: Int) -> String {
        formatted("settings.streamingQuality.kbps", "%@ kbps", String(kbps))
    }
    static let playNext = text("action.playNext", "Play Next")
    static let addToQueue = text("action.addToQueue", "Add to Queue")
    static let goToLibrary = text("action.goToLibrary", "Go to Library")
    static let albumLinkMissing = text("album.link.missing", "This album isn’t in your music")
    static let playlistLinkMissing = text("playlist.link.missing", "This playlist isn’t available")
    static let shareAlbum = text("action.shareAlbum", "Share Album")
    static let sharePlaylist = text("action.sharePlaylist", "Share Playlist")
    static let shareSong = text("action.shareSong", "Share Song")
    /// A sent song as its link's preview names it.
    static func songShareTitle(_ title: String, artists: [String]) -> String {
        artists.isEmpty ? title : formatted("song.share.title", "%1$@ by %2$@", title, artistNames(artists))
    }
    static let songLinkLooking = text("song.link.looking", "Looking for This Song")
    static let songLinkMissing = text("song.link.missing", "This song isn\u{2019}t in your music")
    static let songLinkLooksAgain = text("song.link.looksAgain", "Dulcet will look for this song when it\u{2019}s back.")
    static let goToAlbum = text("action.goToAlbum", "Go to Album")
    static let goToArtist = text("action.goToArtist", "Go to Artist")
    static let upNext = text("player.upNext", "Up Next")
    static let showUpNext = text("player.upNext.show", "Show Up Next")
    static let hideUpNext = text("player.upNext.hide", "Hide Up Next")
    static let closeNowPlaying = text("player.close", "Close Now Playing")
    static let openNowPlayingHint = text("player.open.hint", "Opens the full player")
    static let playbackLoading = text("player.loading", "Loading…")
    static let playbackFailedShort = text("player.failed.short", "Couldn\u{2019}t play this song")
    static let playbackStoppedPartwayShort = text("player.failed.short.partway", "Stopped partway through")
    // What the player says under a failed track's name: one whole sentence per case, so no
    // translation is ever assembled from pieces.
    static let playbackFailedToStartRetryOrSkip = text(
        "player.failed.message.start.both",
        "Dulcet couldn\u{2019}t start this song. Try it again, or skip to the next one."
    )
    static let playbackFailedToStartRetry = text(
        "player.failed.message.start.retry",
        "Dulcet couldn\u{2019}t start this song. Try it again."
    )
    static let playbackFailedToStartSkip = text(
        "player.failed.message.start.skip",
        "Dulcet couldn\u{2019}t start this song. Skip to the next one."
    )
    static let playbackStoppedPartwayRetryOrSkip = text(
        "player.failed.message.partway.both",
        "This song stopped partway through. Try it again, or skip to the next one."
    )
    static let playbackStoppedPartwayRetry = text(
        "player.failed.message.partway.retry",
        "This song stopped partway through. Try it again."
    )
    static let playbackStoppedPartwaySkip = text(
        "player.failed.message.partway.skip",
        "This song stopped partway through. Skip to the next one."
    )
    static let playbackRetry = text("player.failed.retry", "Try Again")
    static let playbackSkip = text("player.failed.skip", "Skip to Next Song")
    static let playbackSkipShort = text("player.failed.skip.short", "Skip")
    static let playbackFailureDismiss = text("player.failed.dismiss", "Dismiss")
    static let queueEditRefused = text("queue.edit.refused", "Couldn\u{2019}t change Up Next")
    static let playbackSkippedAfterFailureUntitled = text(
        "player.skipped",
        "Couldn\u{2019}t play a song. Skipped."
    )
    static let queueDragRefused = text("queue.drag.refused", "Can\u{2019}t be added to Up Next")
    static let openAlbumHint = text("library.album.hint", "Opens the album")
    static let remainingTime = text("player.remaining", "Remaining")
    static let elapsedTime = text("player.elapsed", "Elapsed")
    static let menuSearch = text("menu.search", "Search Library")
    static let menuSong = text("menu.song", "Song")
    static let menuGoToCurrentSong = text("menu.goToCurrentSong", "Go to Current Song")
    static let menuVolumeUp = text("menu.volumeUp", "Increase Volume")
    static let menuVolumeDown = text("menu.volumeDown", "Decrease Volume")
    static let menuShowNowPlaying = text("menu.showNowPlaying", "Show Now Playing")
    static let menuGo = text("menu.go", "Go")
    static let menuBack = text("menu.back", "Back")
    static let menuFavoritePlaying = text("menu.favoritePlaying", "Add Playing Song to Favorites")
    static let menuUnfavoritePlaying = text("menu.unfavoritePlaying", "Remove Playing Song from Favorites")

    static func remaining(_ value: String) -> String {
        formatted("player.remainingValue", "\u{2212}%@", value)
    }

    static func miniPlayerAccessibility(title: String, artists: String) -> String {
        formatted("player.mini.accessibility", "Now Playing, %1$@, %2$@", title, artists)
    }

    static func albumCount(_ count: Int) -> String {
        pluralized("library.albumCount", fallback: "%d albums", count: count)
    }

    /// An artist summary's server count includes singles, EPs and compilations.
    static func moreBy(_ artist: String) -> String { formatted("libraryDepth.moreBy", "More By %@", artist) }
    static func artistReleaseCount(_ count: Int) -> String {
        pluralized("library.artistReleaseCount", fallback: "%d releases", count: count)
    }

    static func trackCount(_ count: Int) -> String {
        pluralized("library.trackCount", fallback: "%d songs", count: count)
    }

    static func searchResultCount(_ count: Int) -> String {
        pluralized("search.resultCount", fallback: "%d results", count: count)
    }

    static func discTitle(_ number: Int) -> String {
        formatted("album.discNumber", "Disc %@", identifierNumber(number))
    }

    static func serverStatus(_ name: String) -> String {
        formatted("status.server", "%@ · Online", name)
    }

    static func playbackFailed(title: String) -> String {
        formatted("player.failed.track", "Couldn\u{2019}t play \u{201C}%@\u{201D}", title)
    }

    static func playbackSkippedAfterFailure(title: String) -> String {
        formatted("player.skipped.track", "Couldn\u{2019}t play \u{201C}%@\u{201D}. Skipped.", title)
    }

    static let sleepTimer = text("player.sleepTimer", "Sleep Timer")
    static let sleepTimerOff = text("player.sleepTimer.off", "Off")
    static let sleepTimerEndOfTrack = text("player.sleepTimer.endOfTrack", "End of Song")
    static let sleepTimerEndOfQueue = text("player.sleepTimer.endOfQueue", "End of Queue")
    static func sleepTimerMinutes(_ minutes: Int) -> String {
        pluralized("player.sleepTimer.minutes", fallback: "%d minutes", count: minutes)
    }
    static func sleepTimerUntil(_ time: String) -> String {
        formatted("player.sleepTimer.until", "Sleep timer until %@", time)
    }
    static let sleepTimerAfterTrack = text("player.sleepTimer.set.endOfTrack", "Sleep timer at the end of this song")
    static let sleepTimerAfterQueue = text("player.sleepTimer.set.endOfQueue", "Sleep timer at the end of the queue")
    static let autoplay = text("player.autoplay", "AutoPlay")
    static let autoplayFootnote = text("player.autoplay.footnote", "When your queue ends, keep playing similar music from your server.")
    static let autoplayPaused = text("player.autoplay.inactive", "AutoPlay is paused while Shuffle or Repeat is on.")
    static let crossfadeTitle = text("settings.crossfade.title", "Crossfade")
    static let crossfadeOff = text("settings.crossfade.off", "Off")
    static let equalizer = text("settings.equalizer", "EQ")
    static let siri = text("settings.siri", "Siri")
    static let soundCheck = text("settings.soundCheck", "Sound Check")
    static let soundCheckFootnote = text("settings.soundCheckFootnote", "Evens out volume between songs.")
    static let dolbyAtmos = text("settings.dolbyAtmos.title", "Dolby Atmos")
    static let dolbyAtmosSwitchTitle = text("player.dolbyAtmosSwitch", "Songs with a Dolby Atmos mix")
    static let stereo = text("player.stereo", "Stereo")
    static let lossless = text("player.lossless", "Lossless")
    static let dolbyAtmosAutomatic = text("settings.dolbyAtmos.automatic", "Automatic")
    static let dolbyAtmosAlwaysOn = text("settings.dolbyAtmos.alwaysOn", "Always On")
    static let dolbyAtmosOff = text("settings.dolbyAtmos.off", "Off")
    static let dolbyAtmosFootnote = text("settings.dolbyAtmos.footnote", "Plays songs that have a Dolby Atmos mix in Dolby Atmos. Automatic uses it when what you listen on plays Spatial Audio or surround sound; Always On uses it everywhere.")
    static let crossfadeFootnote = text("settings.crossfade.footnote", "Overlaps songs from different albums. Songs on the same album stay gapless.")
    static func crossfadeSeconds(_ seconds: Int) -> String {
        pluralized("settings.crossfade.seconds", fallback: "%d seconds", count: seconds)
    }
    static func queueConfirmPlayNext(title: String) -> String {
        formatted("queue.confirm.playNext", "\u{201C}%@\u{201D} will play next", title)
    }
    static func queueConfirmAddToQueue(title: String) -> String {
        formatted("queue.confirm.addToQueue", "Added \u{201C}%@\u{201D} to Up Next", title)
    }
    static func queueConfirmPlayNextCount(_ count: Int) -> String {
        pluralized("queue.confirm.playNext.count", fallback: "%d songs will play next", count: count)
    }
    static func queueConfirmAddToQueueCount(_ count: Int) -> String {
        pluralized("queue.confirm.addToQueue.count", fallback: "Added %d songs to Up Next", count: count)
    }

    static func playbackStoppedPartway(title: String) -> String {
        formatted("player.failed.track.partway", "\u{201C}%@\u{201D} stopped partway through", title)
    }

    static func serverConnectionFailed(_ name: String) -> String {
        formatted("status.serverConnectionFailed", "%@ · Connection failed", name)
    }

    static func serverDisconnected(_ name: String) -> String {
        formatted("status.serverDisconnected", "%@ · Disconnected", name)
    }

    /// A state message's title for a saved server Dulcet cannot reach, with nothing cached.
    static func serverUnreachableTitle(_ name: String) -> String {
        formatted("state.serverUnreachable.title", "Can’t Reach %@", name)
    }

    static let serverUnreachableGenericTitle = text("state.serverUnreachable.genericTitle", "Can’t Reach Your Server")

    static func reconnectToServer(_ name: String) -> String {
        formatted("account.connect.reconnectToServer", "Reconnect to %@", name)
    }

    static func artistNames(_ names: [String]) -> String {
        ListFormatter.localizedString(byJoining: names)
    }

    static func librarySummary(albumCount: Int, trackCount: Int) -> String {
        formatted(
            "library.summary",
            "%1$@ · %2$@",
            self.albumCount(albumCount),
            self.trackCount(trackCount)
        )
    }

    static func musicFolderSummary(_ names: [String]) -> String {
        formatted(
            "library.musicFolders",
            "Music folders: %@",
            ListFormatter.localizedString(byJoining: names)
        )
    }

    static func albumAccessibility(_ title: String, artists: String, tracks: String) -> String {
        formatted("album.accessibility", "%1$@, %2$@, %3$@", title, artists, tracks)
    }

    static func playlistLength(songs: String, runtime: String) -> String {
        formatted("playlist.length", "%1$@, %2$@", songs, runtime)
    }

    static func albumMetadata(
        genre: String? = nil, year: Int?, originalReleaseDate: String? = nil, trackCount: Int?,
        downloadedCount: Int? = nil, dolbyAtmos: Bool = false
    ) -> String? {
        let displayYear = DulcetReleaseDatePresentation.year(year, originalReleaseDate: originalReleaseDate)
        let songs: String?
        if let downloadedCount {
            if let trackCount, trackCount > downloadedCount {
                songs = formatted("album.downloadedCountOfTotal", "%1$@ of %2$@ downloaded",
                                  downloadedCount.formatted(), readerCount(.tracks, trackCount))
            } else {
                songs = formatted("album.downloadedCount", "%@ downloaded", readerCount(.tracks, downloadedCount))
            }
        } else {
            songs = trackCount.map { readerCount(.tracks, $0) }
        }
        let parts = [
            genre?.trimmingCharacters(in: .whitespacesAndNewlines),
            displayYear.map { identifierNumber($0) },
            // After the year, as Apple Music's album line names it (§29.4).
            dolbyAtmos ? Self.dolbyAtmos : nil,
            songs,
        ].compactMap { $0 }.filter { !$0.isEmpty }
        return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }

    static func trackSubtitle(artists: String, album: String) -> String {
        formatted("track.subtitle", "%1$@ · %2$@", artists, album)
    }

    static func trackAccessibility(title: String, subtitle: String, duration: String) -> String {
        formatted("track.accessibility", "%1$@, %2$@, %3$@", title, subtitle, duration)
    }

    static func currentTrackAccessibility(_ track: String) -> String {
        formatted("track.accessibility.current", "Current song, %@", track)
    }

    static func unavailableTrackAccessibility(
        title: String,
        subtitle: String,
        duration: String,
        availability: String
    ) -> String {
        formatted(
            "track.accessibility.unavailable",
            "%1$@, %2$@, %3$@, %4$@",
            title,
            subtitle,
            duration,
            availability
        )
    }

    static func playbackProgress(elapsed: String, duration: String) -> String {
        formatted("player.progress", "%1$@ of %2$@", elapsed, duration)
    }

    static func volumeValue(_ volume: Double) -> String {
        volume.formatted(.percent.precision(.fractionLength(0)))
    }

    static func playingOn(_ outputName: String) -> String {
        formatted("player.playingOnOutput", "Playing on %@", outputName)
    }

    static func playingFrom(_ sourceName: String) -> String {
        formatted("player.playingFrom", "Playing from %@", sourceName)
    }

    static func searchResultSubtitle(kind: String, detail: String) -> String {
        guard !detail.isEmpty else { return kind }
        return formatted("search.result.subtitle", "%1$@ · %2$@", kind, detail)
    }

    static func searchResultAccessibility(
        title: String,
        subtitle: String,
        kind: String
    ) -> String {
        guard !subtitle.isEmpty else { return readerRowAccessibility(title, kind) }
        return formatted(
            "search.result.accessibility",
            "%1$@, %2$@, %3$@",
            title,
            subtitle,
            kind
        )
    }

    static func lastSynced(_ description: String) -> String {
        formatted("offline.lastSyncedValue", "Last synced %@", description)
    }

    static func connectedTo(_ serverName: String) -> String {
        formatted("account.connect.connected", "Connected to %@", serverName)
    }

    // MARK: The library reader (§16.14, §16.15). Words the person sees are "Available offline",
    // "Downloaded" and "Not available offline"; never "cached" or "sync".

    static let readerUntitled = text("reader.untitled", "Untitled")
    /// Where a track's length would read had the server stated it: it never did (§16.11).
    static let readerTrackDurationUnknown = text("reader.track.durationUnknown", "\u{2013}")
    static let readerHome = text("reader.section.home", "Home")
    static let readerAlbums = text("reader.section.albums", "Albums")
    static let readerArtists = text("reader.section.artists", "Artists")
    static let genresChooseOne = text("genres.chooseOne", "Select a Genre")
    static let findInGenres = text("find.genres", "Find in Genres")
    static let artistsChooseOne = text("artists.chooseOne", "Select an Artist")
    static let allArtists = text("artists.all", "All Artists")
    static let miniPlayerWindow = text("miniPlayer.window", "Mini Player")
    static let miniPlayerNothing = text("miniPlayer.nothing", "Not Playing")
    static let miniPlayerSwitch = text("miniPlayer.switch", "Switch to Mini Player")
    static let miniPlayerSwitchBack = text("miniPlayer.switchBack", "Switch from Mini Player")
    static let miniPlayerOnTop = text("miniPlayer.onTop", "Keep Mini Player on Top")
    static let miniPlayerMainWindow = text("miniPlayer.mainWindow", "Show Main Window")
    static let miniPlayerLargeCover = text("miniPlayer.largeCover", "Show Large Cover")
    static let miniPlayerSmallCover = text("miniPlayer.smallCover", "Show Small Cover")
    static let findInSongs = text("find.songs", "Find in Songs")
    static let findInAlbum = text("find.album", "Find in Album")
    static let findInAlbums = text("find.albums", "Find in Albums")
    static let findInRecentlyAdded = text("find.recentlyAdded", "Find in Recently Added")
    static let addedThisWeek = text("added.thisWeek", "This Week")
    static let addedThisMonth = text("added.thisMonth", "This Month")
    static let addedLastThreeMonths = text("added.lastThreeMonths", "Last 3 Months")
    static let addedLastSixMonths = text("added.lastSixMonths", "Last 6 Months")
    static let addedThisYear = text("added.thisYear", "This Year")
    static let findInArtists = text("find.artists", "Find in Artists")
    static let findInFavorites = text("find.favorites", "Find in Favorites")
    static let findInPlaylist = text("find.playlist", "Find in Playlist")
    static let findInPlaylists = text("find.playlists", "Find in Playlists")
    static let readerGenres = text("reader.section.genres", "Genres")
    static let readerPlaylists = text("reader.section.playlists", "Playlists")
    static let readerFavorites = text("reader.section.favorites", "Favorites")
    static let readerSongs = text("reader.section.songs", "Songs")
    static let readerSortBy = text("reader.sort", "Sort By")
    static let readerSortTitle = text("reader.sort.title", "Title")
    static let getInfo = text("action.getInfo", "Get Info")
    static let infoTrack = text("info.track", "Track")
    static let infoDisc = text("info.disc", "Disc")
    static let infoYear = text("info.year", "Year")
    static let infoComposer = text("info.composer", "Composer")
    static let infoAdded = text("info.added", "Date Added")
    static let infoKind = text("info.kind", "Kind")
    static let infoBitRate = text("info.bitRate", "Bit Rate")
    static let infoSampleRate = text("info.sampleRate", "Sample Rate")
    static let infoBitDepth = text("info.bitDepth", "Bit Depth")
    static let infoChannels = text("info.channels", "Channels")
    static let infoMono = text("info.mono", "Mono")
    static let infoStereo = text("info.stereo", "Stereo")
    static let infoSize = text("info.size", "Size")
    static let infoComment = text("info.comment", "Comments")
    static func infoKbps(_ rate: Int) -> String { formatted("info.kbps", "%lld kbps", rate) }
    static func infoBits(_ depth: Int) -> String { formatted("info.bits", "%lld-bit", depth) }
    static let songColumnTime = text("songs.column.time", "Time")
    static let songColumnGenre = text("songs.column.genre", "Genre")
    static let songColumnPlays = text("songs.column.plays", "Plays")
    static let songColumnLastPlayed = text("songs.column.lastPlayed", "Last Played")
    static func songColumnReversed(_ heading: String) -> String { formatted("songs.column.reversed", "%@, Reversed", heading) }
    static let readerSortName = text("reader.sort.name", "Name")
    static let readerSortArtist = text("reader.sort.artist", "Artist")
    static let readerSortRecentlyAdded = text("reader.sort.recentlyAdded", "Recently Added")
    static let readerSortRecentlyPlayed = text("reader.sort.recentlyPlayed", "Recently Played")
    static let readerSortMostPlayed = text("reader.sort.mostPlayed", "Most Played")
    static let readerSortTopRated = text("reader.sort.topRated", "Top Rated")
    static let readerSortRandom = text("reader.sort.random", "Random")
    static let readerSortFavorites = text("reader.sort.favorites", "Favorites")
    static let readerJustNow = text("reader.age.justNow", "just now")
    static let readerSeenUnknownAge = text("reader.seen.unknownAge", "Showing what this device had saved, age unknown")
    static let readerReasonRevalidating = text("reader.reason.revalidating", "checking your server")
    static let readerReasonStale = text("reader.reason.stale", "your library has changed since")
    static let readerReasonOwed = text("reader.reason.owed", "more is still to load")
    static let readerReasonInternal = text("reader.reason.internal", "something went wrong on this device")
    static let readerPageOffline = text("reader.page.offline", "You\u{2019}re offline")
    static func readerRefreshFailed(_ reason: String) -> String {
        formatted("reader.page.refreshFailed", "Couldn\u{2019}t refresh \u{00B7} %@", reason)
    }
    static let readerPageSignInRefused = text("reader.page.signInRefused", "Sign-in wasn\u{2019}t accepted")
    static let readerPageDeviceRemoved = text("reader.page.deviceRemoved", "This device was removed")
    static let readerPageDifferentServer = text("reader.page.differentServer", "A different server answered")
    static let readerPageServerUnreachable = text("reader.page.serverUnreachable", "Can\u{2019}t reach your server")
    static let readerErrorUnreachable = text("reader.error.unreachable", "couldn\u{2019}t reach your server")
    static let readerErrorTimeout = text("reader.error.timeout", "your server didn\u{2019}t answer in time")
    static let readerErrorCredentials = text("reader.error.credentials", "your server didn\u{2019}t accept your sign-in")
    static let readerErrorForbidden = text("reader.error.forbidden", "your account isn\u{2019}t allowed to see this")
    static let readerErrorBusy = text("reader.error.busy", "your server is busy")
    static let readerErrorNotFound = text("reader.error.notFound", "your server no longer has this")
    static let readerErrorTLS = text("reader.error.tls", "your server\u{2019}s certificate isn\u{2019}t trusted")
    static let readerErrorAccessRefused = text("reader.error.accessRefused", "your server refused access")
    static let readerErrorServer = text("reader.error.server", "your server couldn\u{2019}t answer")
    static let readerUnavailableAlbum = text("reader.unavailable.album", "Not Available Offline")
    static let readerUnavailableList = text("reader.unavailable.list", "Not Available Offline")
    static let readerUnavailableAlbumTracks = text("reader.unavailable.albumTracks", "Not Available Offline")
    static let readerUnavailableGone = text("reader.unavailable.gone", "This is no longer on your server.")
    static let readerUnavailableInternal = text("reader.unavailable.internal", "Couldn\u{2019}t load this · something went wrong on this device.")
    static let readerUnavailableClosed = text("reader.unavailable.closed", "This screen has closed.")
    static let readerNoFavorites = text("reader.favorites.empty.title", "No Favorites Yet")
    static let readerEmptyList = text("reader.empty", "Nothing Here Yet")
    static let readerNoPlaylists = text("reader.playlists.empty.title", "No Playlists Yet")
    static let readerCoverageScanning = text("reader.coverage.scanning", "Your server is updating its library · music may appear here soon")
    static let readerCoverageChanging = text("reader.coverage.changing", "This list kept changing while it was read · it may be incomplete")
    static let readerAvailableOffline = text("reader.availableOffline", "Available offline")
    static let readerNotAvailableOffline = text("reader.notAvailableOffline", "Not available offline")
    static let readerDownloaded = text("reader.downloaded", "Downloaded")
    static let showCompleteAlbum = text("album.showComplete", "Show Complete Album")
    static let readerPlaysOnReconnect = text("reader.playsOnReconnect", "Not downloaded. It\u{2019}ll play when you reconnect.")
    static let downloadUnavailableOffline = text("download.unavailableOffline", "Connect to your server to load the album’s songs.")
    static let readerNothingPlayable = text("reader.nothingPlayable", "Nothing here can play right now.")
    static let readerFreshness = text("reader.freshness", "Last Updated")
    static let readerNoEpoch = text("reader.noEpoch", "Your server doesn\u{2019}t say when its library changes, so a long list can occasionally miss an item while the library is changing.")
    static let readerChangeHeldBusy = text("reader.change.heldBusy", "That change isn\u{2019}t sent yet · your server is busy. It will be sent later.")
    static let readerChangeSuperseded = text("reader.change.superseded", "Changed on another device · showing your server\u{2019}s value")
    static let readerChangeNotRecorded = text("reader.change.notRecorded", "Couldn\u{2019}t save that change on this device")
    static let readerFavoritePending = text("reader.favorite.pending", "Waiting to send")
    static let readerFavoriteHeld = text("reader.favorite.held", "Not sent yet")
    static let readerFavoriteOn = text("reader.favorite.on", "Favorite")
    static let readerRating = text("reader.rating", "Rating")
    static let readerRatingNone = text("reader.rating.none", "Not rated")
    static let readerRatingUnknown = text("reader.rating.unknown", "Rating unknown")
    static let readerRatingRemove = text("reader.rating.remove", "Remove Rating")
    static let readerRatingMenuNone = text("reader.rating.menuNone", "No Rating")
    static let readerDeviceOnlyTitle = text("reader.deviceOnly.title", "Showing what\u{2019}s on this device")
    static let readerSearchScopeServer = text("reader.search.scope.server", "Your server")
    static let readerSearchRowDevice = text("reader.search.row.device", "On this device")
    static let readerSearchIdleBody = text("reader.search.idle.body", "Find artists, albums and songs on your server and on this device.")
    static let readerSearchEmptyTitle = text("reader.search.empty.title", "No Matches")
    static let readerSearchCheckingDevice = text("reader.search.checking.device", "Searching this device…")
    static let readerSearchServerOffline = text("reader.search.server.offline", "Server results unavailable offline")
    static let readerSearchOfflineEmptyTitle = text("reader.search.offline.empty.title", "No Matches on This Device")
    static let readerSignOutPendingStay = text("reader.signOut.stay", "Stay Signed In")
    static let readerSignOutDiscard = text("reader.signOut.discard", "Sign Out and Discard")
    static let readerSignOutSend = text("reader.signOut.send", "Send Changes, Then Sign Out")
    static let readerSignOutPendingUnknown = text("reader.signOut.pendingUnknown", "Dulcet couldn\u{2019}t check for changes that haven\u{2019}t reached your server. Signing out now discards any there are.")
    static let readerSignOutSending = text("reader.signOut.sending", "Sending your changes\u{2026}")
    static let readerSignOutSendFailed = text("reader.signOut.sendFailed", "Your server couldn\u{2019}t be reached, so your changes weren\u{2019}t sent.")
    static let readerTryAgain = text("reader.tryAgain", "Try Again")
    static let readerPlayAll = text("reader.playAll", "Play")
    static let readerSeeAll = text("reader.seeAll", "See All")
    static let readerSignOutTitle = text("reader.signOut.title", "Changes Not Sent")

    static func readerSeenAt(_ age: String) -> String {
        formatted("reader.seen.at", "Showing what you last saw %@", age)
    }

    /// A reader row read aloud: its title, then its subtitle.
    static func readerRowAccessibility(_ title: String, _ subtitle: String) -> String {
        formatted("reader.row.accessibility", "%1$@, %2$@", title, subtitle)
    }

    static func readerSeenWithReason(_ seen: String, _ reason: String) -> String {
        formatted("reader.seen.withReason", "%1$@ · %2$@", seen, reason)
    }

    static func readerUnavailableFailed(_ phrase: String) -> String {
        formatted("reader.unavailable.failed", "Couldn\u{2019}t load this · %@.", phrase)
    }

    static func readerCoverageOpen(shown: String, total: String) -> String {
        formatted("reader.coverage.openTotal", "Showing %1$@ of %2$@ · the rest need a connection", shown, total)
    }

    static func readerCoverageOpen(shown: String) -> String {
        formatted("reader.coverage.open", "Showing %@ · the rest need a connection", shown)
    }

    static func readerCount(_ kind: DulcetReaderCountKind, _ count: Int) -> String {
        switch kind {
        case .albums: pluralized("reader.count.albums", fallback: "%d albums", count: count)
        case .artists: pluralized("reader.count.artists", fallback: "%d artists", count: count)
        case .tracks: pluralized("reader.count.tracks", fallback: "%d songs", count: count)
        case .playlists: pluralized("reader.count.playlists", fallback: "%d playlists", count: count)
        case .genres: pluralized("reader.count.genres", fallback: "%d genres", count: count)
        case .items: pluralized("reader.count.items", fallback: "%d items", count: count)
        }
    }

    static func readerConnectionFailed(_ phrase: String) -> String {
        formatted("reader.connectionFailed", "Couldn\u{2019}t connect to your server · %@", phrase)
    }

    static func readerDeviceOnlyBody(_ serverName: String) -> String {
        formatted(
            "reader.deviceOnly.body",
            "Dulcet reconnects to %@ automatically when it is reachable.",
            serverName
        )
    }

    static func readerDiscardedChanges(_ count: Int) -> String {
        pluralized(
            "reader.discardedChanges",
            fallback: "%d favorites or ratings weren\u{2019}t sent and have been discarded: this device is now signed in as someone else.",
            count: count
        )
    }

    static func readerChangeNotSaved(_ phrase: String) -> String {
        formatted("reader.change.notSaved", "Couldn\u{2019}t save that change · %@", phrase)
    }

    static func readerChangeHeldRefused(_ phrase: String) -> String {
        formatted(
            "reader.change.heldRefused",
            "That change isn\u{2019}t sent yet · %@. It\u{2019}s kept, and will be sent once your server accepts it.",
            phrase
        )
    }

    static func readerSearchFailedBody(_ phrase: String) -> String {
        formatted("reader.search.failed.body", "Nothing on this device matches, and %@.", phrase)
    }

    static func readerSignOutPending(_ count: Int) -> String {
        pluralized(
            "reader.signOut.pending",
            fallback: "%d changes haven\u{2019}t reached your server. Signing out now discards them.",
            count: count
        )
    }

    static func readerSignOutPendingOnline(_ count: Int) -> String {
        pluralized(
            "reader.signOut.pendingOnline",
            fallback: "%d changes haven\u{2019}t reached your server yet. Send them before signing out, or sign out and discard them.",
            count: count
        )
    }

    static func readerRatingAccessibility(_ title: String) -> String {
        formatted("reader.rating.accessibility", "Rating for %@", title)
    }

    /// The Mac stars group's label: what it rates, then the rating it shows.
    static func readerRatingGroupAccessibility(_ label: String, value: String) -> String {
        formatted("reader.rating.group", "%1$@, %2$@", label, value)
    }

    static func readerRatingValue(_ stars: Int) -> String {
        pluralized("reader.rating.value", fallback: "%d stars", count: stars)
    }

    static func readerRatingRate(_ stars: Int) -> String {
        pluralized("reader.rating.rate", fallback: "Rate %d stars", count: stars)
    }

    static func readerRatingMenuStars(_ stars: Int) -> String {
        pluralized("reader.rating.menuStars", fallback: "%d Stars", count: stars)
    }

    static func readerFavoriteAccessibility(_ title: String) -> String {
        formatted("reader.favorite.accessibility", "%@, Favorite", title)
    }

    static func readerGenreSummary(albums: Int?, songs: Int?) -> String {
        let parts = [albums.map { readerCount(.albums, $0) }, songs.map { readerCount(.tracks, $0) }].compactMap { $0 }
        return ListFormatter.localizedString(byJoining: parts)
    }

    /// Why the reader could not read, in the words the screens use.
    static func readerErrorPhrase(_ kind: DulcetReaderErrorKind) -> String {
        switch kind {
        case .unreachable, .cancelled: readerErrorUnreachable
        case .timeout: readerErrorTimeout
        case .invalidCredentials, .authentication: readerErrorCredentials
        case .forbidden: readerErrorForbidden
        case .serverBusy: readerErrorBusy
        case .tlsUntrusted, .security: readerErrorTLS
        case .serverIdentityChanged: "a different server answers at your server’s address"
        case .notFound: readerErrorNotFound
        case .internalFailure, .closed: readerReasonInternal
        case .protocol, .server, .playback, .input, .capability: readerErrorServer
        }
    }

    /// Why a held change waits: what the ping that checked the account said -- never the item.
    static func readerHeldPhrase(_ kind: DulcetReaderErrorKind) -> String {
        switch kind {
        case .invalidCredentials: readerErrorCredentials
        case .authentication, .forbidden: readerErrorAccessRefused
        default: readerErrorServer
        }
    }

    static func dynamicText(_ key: String, fallback: String) -> String {
        Bundle.module.localizedString(forKey: key, value: fallback, table: nil)
    }

    static func dynamicFormatted(
        _ key: String,
        fallback: String,
        _ arguments: CVarArg...
    ) -> String {
        String(
            format: dynamicText(key, fallback: fallback),
            locale: Locale.current,
            arguments: arguments
        )
    }

    /// A quantity, grouped as the locale groups quantities ("2,950").
    static func groupedNumber(_ value: Int, locale: Locale = .current) -> String {
        value.formatted(.number.locale(locale))
    }

    static func identifierNumber(_ value: Int, locale: Locale = .current) -> String {
        value.formatted(.number.grouping(.never).locale(locale))
    }

    // Supporting Dulcet (DulcetSupport.swift).
    static let supportTitle = text("support.title", "Support Dulcet")
    static let supportThanksTitle = text("support.thanks.title", "Thank You")
    static let supportIntro = text("support.intro", "Dulcet is free, and nothing in it is locked. If you like it, you can chip in to help keep it going.")
    static let supportThanksPlan = text("support.thanks.plan", "You\u{2019}re helping keep Dulcet going.")
    static let supportThanksTip = text("support.thanks.tip", "Your tip helps keep Dulcet going.")
    static let supportMonthlyFooter = text("support.monthly.footer", "Renews automatically until you cancel. You can cancel anytime in your App Store account.")
    static let supportPlanUnnamed = text("support.plan.unnamed", "Monthly Support")
    static let supportRenews = text("support.plan.renews", "Renews")
    static let supportEnds = text("support.plan.ends", "Ends")
    static let supportPaidUntil = text("support.plan.paidUntil", "Paid Until")
    static let supportChangesTo = text("support.plan.changesTo", "Changes To")
    static let supportNextPrice = text("support.plan.nextPrice", "New Price")
    static let supportProblemTitle = text("support.problem.title", "Payment Problem")
    static let supportProblemIntro = text("support.problem.intro", "The App Store couldn\u{2019}t take the payment for your monthly plan, so it isn\u{2019}t running right now.")
    static let supportProblemFooter = text("support.problem.footer", "The App Store will keep trying for a while. Check the payment method in your App Store account, or cancel in Manage Subscription.")
    static let supportManage = text("support.plan.manage", "Manage Subscription")
    static let supportPlanFooter = text("support.plan.footer", "Change or cancel it anytime. Dulcet works the same either way.")
    static let supportWaitingTitle = text("support.waiting.title", "Waiting for Approval")
    static func supportWaitingBody(_ name: String) -> String { formatted("support.waiting.body", "If your request for %@ is approved, it\u{2019}ll go through on its own. If it isn\u{2019}t, you won\u{2019}t be charged.", name) }
    static let supportRestore = text("support.restore", "Restore Purchases")
    static let supportPrivacy = text("support.privacy", "Privacy Policy")
    static let supportTerms = text("support.terms", "Terms of Use")
    static let supportOfflineTitle = text("support.failed.offline.title", "Couldn\u{2019}t Reach the App Store")
    static let supportOfflineBody = text("support.failed.offline.body", "Check your connection and try again.")
    static let supportNotAllowedTitle = text("support.failed.notAllowed.title", "Purchases Are Turned Off")
    static let supportNotAllowedBody = text("support.failed.notAllowed.body", "This device doesn\u{2019}t allow in-app purchases.")
    static let supportUnavailableTitle = text("support.failed.unavailable.title", "Not Available Right Now")
    static let supportUnavailableBody = text("support.failed.unavailable.body", "The App Store isn\u{2019}t offering this at the moment.")
    static let supportFailedTitle = text("support.failed.other.title", "That Didn\u{2019}t Go Through")
    static let supportFailedBody = text("support.failed.other.body", "Something went wrong at the App Store. Try again in a little while.")
    static let supportUnverifiedTitle = text("support.unverified.title", "Couldn\u{2019}t Confirm the Purchase")
    static let supportUnverifiedBody = text("support.unverified.body", "The App Store\u{2019}s receipt didn\u{2019}t check out, so Dulcet didn\u{2019}t count it. If you were charged, Apple can refund it at reportaproblem.apple.com.")
    static let supportNothingTitle = text("support.nothingToRestore.title", "Nothing to Restore")
    static let supportNothingBody = text("support.nothingToRestore.body", "There\u{2019}s no active monthly plan on this Apple Account. One-time tips can\u{2019}t always be restored, but thank you if you left one.")
    static func supportOffer(_ name: String, _ price: String) -> String { formatted("support.offer", "%1$@, %2$@", name, price) }
    static func supportPrice(_ price: String, _ period: String) -> String { formatted("support.price", "%1$@ %2$@", price, period) }
    static let supportPerDay = text("support.period.day", "per day")
    static let supportPerWeek = text("support.period.week", "per week")
    static let supportPerMonth = text("support.period.month", "per month")
    static let supportPerYear = text("support.period.year", "per year")
    static func supportEvery(_ length: String) -> String { formatted("support.period.every", "every %@", length) }

    private static func formatted(
        _ key: StaticString,
        _ fallback: String.LocalizationValue,
        _ arguments: CVarArg...
    ) -> String {
        String(
            format: text(key, fallback),
            locale: Locale.current,
            arguments: arguments
        )
    }

    static func pluralized(
        _ key: String,
        fallback: String,
        count: Int
    ) -> String {
        let format = Bundle.module.localizedString(forKey: key, value: fallback, table: nil)
        return String.localizedStringWithFormat(format, count)
    }

    private static func text(
        _ key: StaticString,
        _ fallback: String.LocalizationValue
    ) -> String {
        String(localized: key, defaultValue: fallback, bundle: .module)
    }
}

extension DulcetStrings {
    static let listenTogether = String(localized: "listen.together", defaultValue: "Listen Together", bundle: .module)
    static let stopListening = String(localized: "listen.together.leave", defaultValue: "Leave SharePlay", bundle: .module)
    static let listenAlone = String(localized: "listen.together.waiting", defaultValue: "Waiting for others", bundle: .module)
    static let listenRejoins = String(
        localized: "listen.together.missing.next", defaultValue: "You\u{2019}ll be back with the next song", bundle: .module)

    static func listening(withOthers count: Int) -> String {
        count == 1
            ? String(localized: "listen.together.one", defaultValue: "Listening with 1 other", bundle: .module)
            : String(localized: "listen.together.count", defaultValue: "Listening with \(count) others", bundle: .module)
    }

    static func listenMissing(_ title: String) -> String {
        String(localized: "listen.together.missing", defaultValue: "\u{201C}\(title)\u{201D} isn\u{2019}t in your music", bundle: .module)
    }
}

public enum DulcetPlaybackStrings {
    public static let listeningTogether = String(
        localized: "listen.together.source",
        defaultValue: "Listening Together",
        bundle: .module
    )
    public static let thisDevice = String(
        localized: "player.thisDevice",
        defaultValue: "This Device",
        bundle: .module
    )
    public static let unknownAudioFormat = String(
        localized: "player.unknownAudioFormat",
        defaultValue: "Audio",
        bundle: .module
    )
    /// The format the More menu names while a song's Dolby Atmos mix plays.
    public static let dolbyAtmosCodec = String(
        localized: "player.dolbyAtmosCodec",
        defaultValue: "Dolby Atmos",
        bundle: .module
    )
    /// Audio format with bitrate for a transcoded download (e.g. "MP3 256 kbps").
    public static func audioFormatBitrate(codec: String, kbps: Int) -> String {
        let format = String(
            localized: "player.audioFormatBitrate",
            defaultValue: "%1$@ %2$@ kbps",
            bundle: .module
        )
        return String(format: format, locale: .current, codec, String(kbps))
    }
}

enum DulcetReaderCountKind {
    case albums
    case artists
    case tracks
    case playlists
    case genres
    case items
}

enum DulcetLinks {
    static let privacyPolicy = URL(string: "https://getdulcet.com/privacy")!
    static let support = URL(string: "https://getdulcet.com/support")!
    /// Apple's standard licence agreement, which covers every app that brings none of its own.
    static let termsOfUse = URL(string: "https://www.apple.com/legal/internet-services/itunes/dev/stdeula/")!
    /// The App Store's own page for changing and cancelling subscriptions. A Mac opens it, because
    /// the in-app sheet does not exist there before macOS 27.3.
    static let manageSubscriptions = URL(string: "https://apps.apple.com/account/subscriptions")!
    static let certificateInstallationGuide = URL(
        string: "https://support.apple.com/guide/keychain-access/add-certificates-to-a-keychain-kyca2431/mac"
    )!

    /// Where Dulcet's Local Network switch lives: the app's own page in Settings on iOS, the
    /// Local Network privacy pane on the Mac. ASSUMED for the Mac: the pane URL is not documented
    /// API, and a wrong one opens System Settings at its top level rather than failing.
    ///
    /// What is and is not known (checked against macOS 26.7): Apple's own help for this setting
    /// links only to Privacy & Security, and TN3179 names no URL. The installed Privacy & Security
    /// extension declares `com.apple.preference.security` as its legacy identifier, which is what
    /// the URL's host names. The `Privacy_LocalNetwork` anchor does not appear among the anchors
    /// that extension carries for its other rows. Opening this URL was not observed at all, so
    /// both where it lands and whether it reaches the pane are ASSUMED.
    static let localNetworkSettings: URL? = {
#if os(iOS)
        URL(string: UIApplication.openSettingsURLString)
#elseif os(macOS)
        URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_LocalNetwork")
#else
        nil
#endif
    }()
}

// MARK: Letting another device in

extension DulcetStrings {
    static let demoTry = text("demo.try", "Try with Demo Music")
    static let demoNote = text("demo.note", "14 free albums. No server needed.")
    static let demoName = text("demo.name", "Demo Music")
    static let demoEnd = text("demo.end", "Connect Your Server")
    static let demoFull = text("demo.full", "The demo is full right now. Try again later.")
    static let demoOver = text("demo.over", "This demo has ended.")
    static let demoUnreachable = text("demo.unreachable", "Can’t reach the demo. Check your internet connection.")
    static let demoRandom = text("demo.random", "Explore")
    static let demoNewest = text("demo.newest", "New")
    static let joinTitle = text("join.title", "Sign In with Another Device")
    static let joinNote = text("join.note", "If Dulcet is already signed in on another device, you only need a six-digit code.")
    static let joinOpenThere = text("join.open", "On the device that’s signed in, open Account in Dulcet and choose Add a Device.")
    static let joinLooking = text("join.looking", "Looking for your other device…")
    static let joinNothingYet = text("join.nothing", "Nothing yet. Check that both devices are on the same Wi-Fi and that Add a Device is open on the other one.")
    static let joinNetworkRefused = text("join.networkRefused", "Dulcet can’t look around your network. Turn on Local Network for Dulcet in Settings.")
    static let joinShowsACode = text("join.showsCode", "Get a code")
    static let joinNoCodeBody = text("join.noCode.body", "Open Account in Dulcet there and choose Add a Device.")
    static let joinCodeField = text("join.codeField", "Code, six digits")
    static let joinWrongNew = text("join.wrong.new", "That wasn’t the code. There’s a new one now.")
    static let joinWrong = text("join.wrong", "That wasn’t the code. Try again.")
    static let joinTwin = text("join.twin", "Another device here has the same name. If this one shows no code, go back and choose the other.")
    static let joinTwins = text("join.twins", "Two devices here have the same name. If the code is wrong for one, choose the other.")
    static let joinYourServer = text("join.yourServer", "Is this your server?")
    static let joinYourServerYes = text("join.yourServer.yes", "Yes, Continue")
    static let joinNo = text("join.no", "No")
    static let joinPanelTitle = text("join.panel.title", "Already have Dulcet on another device?")
    static let joinPanelBody = text("join.panel.body", "Open Account there and choose Add a Device. Scan this, or type the code.")
    static let joinPanelQR = text("join.panel.qr", "Square code for Dulcet on your other device")
    static let joinNewCode = text("join.newCode", "New Code")
    static let joinContinueThere = text("join.continueThere", "Continue on your other device")
    static let joinTooManyTries = text("join.tooManyTries", "That wasn’t the code. Check that you chose the right device.")
    static let joinYourOtherDevice = text("join.yourOtherDevice", "your other device")
    static let joinKindPhone = text("join.kind.phone", "Phone")
    static let joinKindTablet = text("join.kind.tablet", "Tablet")
    static let joinKindTV = text("join.kind.tv", "TV")
    static let joinKindComputer = text("join.kind.computer", "Computer")
    static let addDevice = text("join.add", "Add a Device")
    static let addDeviceOpen = text("join.add.open", "Open Dulcet on the new device. A TV shows its code right away. Anywhere else, choose Sign In with Another Device.")
    static let addDeviceOpenTV = text("join.add.open.tv", "On your phone, tablet, or Mac, open Dulcet, choose Sign In with Another Device, and pick this Apple TV. The code comes up here.")
    static let addDeviceScan = text("join.add.scan", "Scan Its Code")
    static let addDeviceCamera = text("join.add.camera", "Camera. Point it at the square code on the new device.")
    static let addDeviceCameraOff = text("join.add.cameraOff", "To scan the code on it, turn on Camera for Dulcet in Settings.")
    static let goBack = text("join.goBack", "Go Back")
    static let addDeviceLooking = text("join.add.looking", "Looking for new devices…")
    static let addDeviceNothingYet = text("join.add.nothing", "Nothing yet. Check that both devices are on the same Wi-Fi and that Dulcet is open on the new one.")
    static let addDeviceFound = text("join.add.found", "New Devices")
    static let addDeviceTypeThere = text("join.add.typeThere", "Type this code there. For your own devices only: it can play and change your library as you, and let in or remove others.")
    static let addDeviceAskKeys = text("join.add.ask.keys", "It can play and change your library as you, and let in or remove your other devices. It can’t change your password or the server. Only go on if that device is in front of you.")
    static let addDeviceAskPassword = text("join.add.ask.password", "It gets your server’s address and your username, and asks for your password. Only go on if that device is in front of you.")
    static let letItIn = text("join.add.letIn", "Let It In")
    static let notNow = text("join.add.notNow", "Not Now")
    static let addAnother = text("join.add.another", "Add Another Device")
    static let joinNotReached = text("join.add.notReached", "Couldn’t reach it. Check that both devices are on the same Wi-Fi.")
    static let joinUnreadable = text("join.add.unreadable", "That code can’t be read here. Update Dulcet on both devices, then scan it again.")
    static let joinServerSaidNo = text("join.add.serverNo", "Your server didn’t let it in. Try again with a new code. If it happens again, sign in there with your password.")
    static let joinNotValid = text("join.add.notValid", "That code isn’t valid any more. Use the one on the screen now.")
    static let joinBrokeOffAgain = text("join.add.brokeOff", "The connection broke off. Try again.")
    static let devices = text("devices.title", "Devices")
    static let devicesNote = text("devices.note", "Devices that signed in with your password aren’t listed here. To sign those out, change your password.")
    static let devicesNone = text("devices.none", "No device has been let in yet.")
    static let devicesFailed = text("devices.failed", "Your devices couldn’t be loaded.")
    static let thisDevice = text("devices.this", "This Device")
    static let removeDevice = text("devices.remove", "Remove")
    static let deviceUsedLately = text("devices.usedLately", "Used in the last hour")
    static let removeDeviceBody = text("devices.remove.body", "It can’t use your server any more. Music already downloaded on it may stay there.")
    static let joinServerBusy = text("join.serverBusy", "Your server is getting too many requests. Wait a minute, then try again.")
    static let removeThisDeviceBody = text("devices.remove.this.body", "You’ll be signed out here, and music downloaded here is deleted.")
    static let removeDeviceFailed = text("devices.remove.failed", "It couldn’t be removed. Try again.")
    static func joinTheOther(_ name: String) -> String { formatted("join.theOther", "the other %@", name) }
    static func joinEnter(_ device: String) -> String { formatted("join.enter", "Enter the code shown on %@", device) }
    static func joinNoCode(_ device: String) -> String { formatted("join.noCode", "No code on %@ yet", device) }
    static func joinNowLetIn(_ device: String) -> String { formatted("join.nowLetIn", "Now choose Let It In on %@.", device) }
    static func joinAsksThere(_ this: String) -> String { formatted("join.asksThere", "It asks whether to let this %@ in.", this) }
    static func joinRefused(_ this: String, by other: String) -> String { formatted("join.refused", "This %1$@ wasn’t let in on %2$@.", this, other) }
    static func joinOtherServer(_ this: String) -> String { formatted("join.otherServer", "Something else answers at your server’s address. Connect this %@ to the same Wi-Fi as your other device, then try again.", this) }
    static func joinSignInAgain(_ this: String) -> String { formatted("join.add.signInAgain", "Your server no longer accepts this %@, so it can’t let anybody in. Sign in again on it first.", this) }
    static func joinSignInFirst(_ this: String) -> String { formatted("join.add.signInFirst", "To let a new device in, sign in on this %@ first. Then scan its code again.", this) }
    static func joinServerSilent(_ this: String) -> String { formatted("join.serverSilent", "This %@ can’t reach your server right now, so it can’t let anybody in. Check that the server is on, then try again.", this) }
    static func joinNoNetwork(_ this: String) -> String { formatted("join.noNetwork", "Connect this %@ to your home network, and a code for it comes up here.", this) }
    static func joinServerNotReached(_ this: String) -> String { formatted("join.serverNotReached", "This %@ can’t reach your server. Check that both devices are on the same Wi-Fi.", this) }
    static func joinNotApproved(_ this: String) -> String { formatted("join.notApproved", "Your server didn’t let this %@ in. Try again.", this) }
    static func joinKeyFailed(_ this: String) -> String { formatted("join.keyFailed", "Your server let this %@ in, but signing in failed. If a proxy stands in front of the server, it may be removing the sign-in. Use your password instead.", this) }
    static func joinBrokeOff(_ other: String) -> String { formatted("join.brokeOff", "The connection to %@ broke off. Try again.", other) }
    static func joinWants(_ device: String) -> String { formatted("join.add.wants", "%@ wants to join", device) }
    static func joinLetIn(_ device: String) -> String { formatted("join.add.question", "Let %@ in?", device) }
    static func joinShowsNoCode(_ device: String) -> String { formatted("join.add.noCode", "%@ isn’t showing a code any more. Close Dulcet there and open it again.", device) }
    static func joinIsIn(_ device: String, as user: String) -> String { formatted("join.add.isIn", "%1$@ is in as %2$@.", device, user) }
    static func joinAsksPassword(_ device: String, of user: String) -> String { formatted("join.add.asksPassword", "%1$@ has the address. It asks for %2$@’s password.", device, user) }
    static func joinCouldNotReach(_ device: String) -> String { formatted("join.add.couldNotReach", "%@ couldn’t reach your server. Connect it to the same Wi-Fi, then try again.", device) }
    static func joinNoAnswer(_ device: String) -> String { formatted("join.add.noAnswer", "There was no answer, so %@ may or may not be in. Look there, and try again if it isn’t.", device) }
    static func joinSomethingElse(_ device: String) -> String { formatted("join.add.somethingElse", "%@ isn’t in, although your server let something in. Look at Devices.", device) }
    static func deviceLetInBy(_ device: String, on date: String) -> String { formatted("devices.letInBy", "Let in by %1$@ on %2$@", device, date) }
    static func deviceLetIn(_ date: String) -> String { formatted("devices.letIn", "Let in on %@", date) }
    static func deviceLastUsed(_ when: String) -> String { formatted("devices.lastUsed", "Last used %@", when) }
    static let newDeviceKeep = text("devices.new.keep", "It’s Mine")
    static func newDevice(_ name: String?) -> String { formatted("devices.new.title", "New Device: %@", name ?? "") }
    static func newDeviceBody(_ device: DulcetOwnDevice, as username: String) -> String {
        let on = device.added?.formatted(date: .abbreviated, time: .omitted) ?? ""
        return if let by = device.letInBy { formatted("devices.new.body.by", "%1$@ let it in on %2$@. It’s signed in as %3$@. If you don’t know it, remove it.", by, on, username) } else {
            formatted("devices.new.body", "It was let in on %1$@ and is signed in as %2$@. If you don’t know it, remove it.", on, username) }
    }
    static func removeDeviceQuestion(_ device: String?) -> String { formatted("devices.remove.question", "Remove %@?", device ?? "") }
    static func removeDeviceSpoken(_ device: String) -> String { "\(removeDevice), \(device)" }
    static var addDeviceMenu: String { "\(addDevice)…" }
    static var devicesMenu: String { "\(devices)…" }
    static func joinStaysAt(_ this: String, _ address: String) -> String { formatted("join.staysAt", "You’re signed in at a new address. The music already downloaded on this %1$@ stays with the old one, %2$@. You can switch between them in Account.", this, address) }
    static func joinNotice(_ notice: String?) -> String { notice ?? "" }
    static func joinWrongHint(_ again: Bool) -> String { again ? joinWrong : "" }
    /// A code the way it is read: three and three, and out loud one by one.
    static func joinDigits(_ digits: String) -> String { "\(digits.prefix(3)) \(digits.suffix(3))" }
    static func joinDigitsSpoken(_ digits: String) -> String { digits.map(String.init).joined(separator: " ") }
    static func joinDigit(_ digits: String, at place: Int) -> String {
        place < digits.count ? String(digits[digits.index(digits.startIndex, offsetBy: place)]) : " "
    }
}
