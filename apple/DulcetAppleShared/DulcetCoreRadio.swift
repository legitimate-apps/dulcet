#if os(macOS) || os(iOS)
import DulcetCore
import DulcetKit
import Foundation

/// The Radio page and a station's first songs (§29.4), through the account's reader.
extension DulcetCoreLibraryReader: DulcetRadioReading {
    private var radioClient: AppleRadioClient { AppleRadioClient(reader: client) }

    func cachedRadioPage(_ completion: @escaping @MainActor ([DulcetRadioSection]?) -> Void) -> any DulcetLibraryReaderCancellable {
        let operation = radioClient.cachedPage { outcome in
            let sections = outcome.sections.map(Self.sections)
            MainActor.assumeIsolated { completion(sections) }
        }
        return DulcetCoreRadioCancellable(operation)
    }

    func radioPage(_ completion: @escaping @MainActor (DulcetRadioOutcome<[DulcetRadioSection]>) -> Void) -> any DulcetLibraryReaderCancellable {
        let operation = radioClient.page { outcome in
            let answer: DulcetRadioOutcome<[DulcetRadioSection]> = outcome.sections.map { .answered(Self.sections($0)) }
                ?? .failed(outcome.errorKind.map { DulcetReaderErrorKind(coreName: $0) })
            MainActor.assumeIsolated { completion(answer) }
        }
        return DulcetCoreRadioCancellable(operation)
    }

    func startStation(_ station: DulcetRadioStation, count: Int,
                      _ completion: @escaping @MainActor (DulcetRadioOutcome<DulcetRadioStart>) -> Void) -> any DulcetLibraryReaderCancellable {
        let dto = AppleRadioStationDto(id: station.id, title: station.title, kind: station.kind, source: station.source,
                                       artworkKey: station.artworkKey, artistRawId: station.artistID)
        let operation = radioClient.start(station: dto, count: Int32(count)) { outcome in
            let answer: DulcetRadioOutcome<DulcetRadioStart>
            if let tracks = outcome.tracks, let kept = outcome.station {
                answer = .answered(DulcetRadioStart(
                    tracks: tracks.map { DulcetCoreLibraryTrackCopy.track($0) },
                    station: DulcetStationQueue(source: kept.source, id: kept.id, title: kept.title,
                                                session: kept.session, nextOffset: Int(kept.nextOffset))))
            } else {
                answer = .failed(outcome.errorKind.map { DulcetReaderErrorKind(coreName: $0) })
            }
            MainActor.assumeIsolated { completion(answer) }
        }
        return DulcetCoreRadioCancellable(operation)
    }

    private static func sections(_ sections: [AppleRadioSectionDto]) -> [DulcetRadioSection] {
        sections.map { section in
            DulcetRadioSection(id: section.id, title: section.title, stations: section.stations.map { station in
                DulcetRadioStation(id: station.id, title: station.title, kind: station.kind, source: station.source,
                                   artworkKey: station.artworkKey, artistID: station.artistRawId, queueTitle: station.queueTitle)
            })
        }
    }
}

@MainActor
private final class DulcetCoreRadioCancellable: DulcetLibraryReaderCancellable {
    private var operation: AppleLibraryReaderOperation?
    init(_ operation: AppleLibraryReaderOperation) { self.operation = operation }
    func cancel() {
        operation?.cancel()
        operation = nil
    }
}
#endif
