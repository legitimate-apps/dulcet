import DulcetCore
import DulcetKit
import Foundation

// The person's streaming services over the core's client, which completes on the main thread.

extension DulcetCoreLibraryReader: DulcetStreamingConnecting {
    private var streaming: AppleStreamingServicesClient { AppleStreamingServicesClient(reader: client) }

    func readStreamingServices() async -> DulcetStreamingPage? { await page { self.streaming.page(completion: $0) } }
    func orderStreamingServices(_ ids: [String]) async -> DulcetStreamingPage? { await page { self.streaming.order(ids: ids, completion: $0) } }
    func disconnectStreamingService(_ id: String) async -> DulcetStreamingPage? { await page { self.streaming.disconnect(id: id, completion: $0) } }

    func callStreamingStep(_ call: DulcetStreamingCall) async -> DulcetStreamingStep? {
        await withCheckedContinuation { continuation in
            let done: (AppleStreamingStepOutcome) -> Void = { continuation.resume(returning: $0.step.flatMap(DulcetStreamingStep.init(core:))) }
            switch call {
            case let .connect(service): _ = streaming.connect(service: service, app: DulcetServicesLink.scheme, completion: done)
            case let .read(id): _ = streaming.step(id: id, completion: done)
            case let .answer(id, answers): _ = streaming.answer(id: id, answers: answers.map { StreamingAnswer(key: $0.key, value: $0.value, isSwitch: $0.isSwitch) }, completion: done)
            case let .cancel(id): _ = streaming.cancel(id: id, completion: done)
            }
        }
    }

    func sendPlayedElsewhere(_ artists: [String: Double], songs: [DulcetPlayedElsewhere.Loved]) async -> Bool {
        await withCheckedContinuation { continuation in
            _ = streaming.playedElsewhere(artists: artists.map { StreamingTaste(artist: $0.key, weight: $0.value) },
                                          songs: songs.map { StreamingPlayed(artist: $0.artist, title: $0.title, weight: $0.weight) }) { continuation.resume(returning: $0.errorKind == nil) }
        }
    }

    func readStationFinds(_ station: String) async -> DulcetStationFinds? {
        await withCheckedContinuation { continuation in
            _ = streaming.finds(station: station) { outcome in
                continuation.resume(returning: outcome.finds.map { finds in
                    DulcetStationFinds(brings: finds.brings, songs: finds.song.map {
                        .init(id: $0.id, title: $0.title, artist: $0.artist, artworkID: $0.coverArt, isPlayable: $0.playable)
                    })
                })
            }
        }
    }

    func findServiceSongs(_ songs: [DulcetServiceWant], on album: DulcetServiceWantedAlbum?) async -> DulcetServiceFinds? {
        func number(_ value: Int?) -> KotlinInt? { value.map { KotlinInt(int: Int32(clamping: $0)) } }
        let wanted = songs.map { StreamingWanted(key: $0.key, artist: $0.artist, title: $0.title, isrc: $0.isrc,
                                                  disc: number($0.disc), track: number($0.track), duration: number($0.duration)) }
        return await withCheckedContinuation { continuation in
            _ = streaming.find(songs: wanted, album: album.map { StreamingWantedAlbum(title: $0.title, artist: $0.artist, tracks: number($0.tracks)) }) { outcome in
                continuation.resume(returning: outcome.songs.map { answer in
                    DulcetServiceFinds(songs: Dictionary(zip(answer.keys, answer.songs).compactMap { key, song in DulcetReaderItem(core: song)?.playableTrack.map { (key, $0) } }) { first, _ in first },
                                       missing: answer.missing, albumFound: answer.albumFound?.boolValue)
                })
            }
        }
    }

    var streamingNotesKey: String { myLibraryServerID }

    private func page(_ ask: (@escaping (AppleStreamingPageOutcome) -> Void) -> AppleLibraryReaderOperation) async -> DulcetStreamingPage? {
        await withCheckedContinuation { continuation in
            _ = ask { outcome in
                continuation.resume(returning: outcome.page.map { page in
                    DulcetStreamingPage(connections: page.service.map { .init(id: $0.id, service: $0.service, account: $0.account, isOwn: $0.own, isWorking: $0.working, label: $0.label, sharedBy: $0.sharedBy) }, available: page.available, more: page.more,
                                        kinds: page.about.map { .init(service: $0.service, name: $0.name, color: $0.color, needs: $0.needs, isTried: $0.tried, symbolID: $0.symbol, needsApp: $0.needsApp) },
                                        person: page.person, personName: page.personName)
                })
            }
        }
    }
}

private extension DulcetStreamingStep {
    init?(core step: StreamingStep) {
        guard let kind = Kind(rawValue: step.type) else { return nil }
        self.init(id: step.id, service: step.service, kind: kind, title: step.title, text: step.text, url: step.url.flatMap(URL.init(string:)), code: step.code,
                  developerToken: step.developerToken, progress: step.progress, error: step.error,
                  fields: step.fields.map { field in
                      Field(id: field.key, kind: Field.Kind(rawValue: field.type) ?? .text, cookie: field.cookie, isWhole: field.whole, label: field.label, help: field.help, link: field.link.flatMap(URL.init(string:)), linkTitle: field.linkTitle,
                            isRequired: field.required, isAdvanced: field.advanced, value: field.text, error: field.error,
                            options: field.options.map { .init(value: $0.text, title: $0.title ?? $0.text) })
                  }, shortURL: step.shortUrl.flatMap(URL.init(string:)), person: step.person, personName: step.personName, homeOnly: step.homeOnly)
    }
}
