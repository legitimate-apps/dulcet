import DulcetKit
import Intents

/// "Play Johnny Cash in Dulcet" where Siri has no Apple Intelligence. DulcetSiriMusic.swift answers the others.
@MainActor
final class DulcetSiriKitHandler: NSObject, @preconcurrency INPlayMediaIntentHandling {
    func resolveMediaItems(for intent: INPlayMediaIntent) async -> [INPlayMediaMediaItemResolutionResult] {
        if let items = intent.mediaItems, !items.isEmpty { return INPlayMediaMediaItemResolutionResult.successes(with: items) }
        let wish = Self.wish(intent.mediaSearch)
        guard case let .music(requests) = wish else {
            let name = switch wish { case .library: "library"; case .favourites: "favourites"; case .similar: "similar"; default: "anything" }
            return [.success(with: INMediaItem(identifier: name, title: nil, type: .music, artwork: nil))]
        }
        do {
            guard let match = try await DulcetSystemActions.shared.find(requests) else { return [.unsupported()] }
            let type: INMediaItemType = switch match.kind {
            case .song: .song
            case .album: .album
            case .artist: .artist
            case .playlist: .playlist
            case .genre: .genre
            }
            return [.success(with: INMediaItem(identifier: match.token, title: match.title, type: type, artwork: nil, artist: match.artist))]
        } catch DulcetSystemActions.Failure.connect {
            return [.unsupported(forReason: .loginRequired)]
        } catch {
            return [.unsupported(forReason: .serviceUnavailable)]
        }
    }

    func handle(intent: INPlayMediaIntent) async -> INPlayMediaIntentResponse {
        let actions = DulcetSystemActions.shared, shuffle = intent.playShuffled ?? false
        let repeats: DulcetRepeatMode? = switch intent.playbackRepeatMode { case .all: .all; case .one: .one; default: nil }
        do {
            let id = intent.mediaItems?.first?.identifier ?? intent.mediaContainer?.identifier ?? "anything"
            if let match = DulcetSpokenMatch(token: id) {
                switch intent.playbackQueueLocation {
                case .next: try await actions.add(match, next: true)
                case .later: try await actions.add(match, next: false)
                default: try await actions.play(match, shuffle: shuffle, repeats: repeats)
                }
            } else {
                let wish: DulcetSpokenWish = switch id { case "library": .library; case "favourites": .favourites; case "similar": .similar; default: .anything }
                let next: Bool? = switch intent.playbackQueueLocation { case .next: true; case .later: false; default: nil }
                try await actions.play(wish, shuffle: shuffle, repeats: repeats, next: next)
            }
            return INPlayMediaIntentResponse(code: .success, userActivity: nil)
        } catch {
            return INPlayMediaIntentResponse(code: .failure, userActivity: nil)
        }
    }

    /// Siri has taken the sentence apart already.
    private static func wish(_ search: INMediaSearch?) -> DulcetSpokenWish {
        guard let search else { return .anything }
        let artist = DulcetSpokenWish.withoutAppName(search.artistName)
        if search.reference == .currentlyPlaying { return .similar }
        let kind: DulcetSpokenRequest.Kind? = switch search.mediaType {
        case .song: .song
        case .album: .album
        case .artist: .artist
        case .playlist: .playlist
        case .genre: .genre
        default: nil
        }
        if let name = DulcetSpokenWish.withoutAppName(search.mediaName) {
            // The words alone may be a wish: "my favorites". But "music" by somebody is that artist.
            guard case let .music(readings) = DulcetSpokenWish(name) else {
                return artist.map { .music([.init(name: $0, kind: .artist), .init(name: $0)]) } ?? DulcetSpokenWish(name)
            }
            if let artist {
                return .music(readings.map { .init(name: $0.name, artist: artist, kind: kind ?? $0.kind) })
            }
            guard kind != nil else { return .music(readings) }
            // Siri's guess at what kind of thing it is can be wrong, so the name counts without it too.
            return .music([.init(name: name, kind: kind)] + readings)
        }
        if let album = DulcetSpokenWish.withoutAppName(search.albumName) { return .music([.init(name: album, artist: artist, kind: .album)]) }
        if let artist { return .music([.init(name: artist, kind: .artist), .init(name: artist)]) }
        if let genre = search.genreNames?.first { return .music([.init(name: genre, kind: .genre), .init(name: genre)]) }
        return search.reference == .my ? .library : .anything
    }
}
