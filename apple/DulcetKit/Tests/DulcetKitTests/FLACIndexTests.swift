import Foundation
import Testing
@testable import DulcetKit

struct FLACIndexTests {
    private func metadata(block: Int = 4096, rate: Int = 44100, bits: Int = 16,
                          channels: Int = 2, table: [UInt8]? = nil) -> [UInt8] {
        let word = [UInt8(block >> 8), UInt8(block & 255)]
        var result: [UInt8] = [102,76,97,67,table == nil ? 128 : 0,0,0,34]
        result += word + word
        result += Array(repeating: 0, count: 6)
        var format = UInt64(rate) << 44
        format |= UInt64(channels-1) << 41
        format |= UInt64(bits-1) << 36
        format |= UInt64(block*5000)
        result += withUnsafeBytes(of: format.bigEndian) { Array($0) }
        result += Array(repeating: 0, count: 16)
        if let table {
            result += [131,0,0,UInt8(table.count)]
            result += table
        }
        return result
    }

    @Test func malformedMetadata() throws {
        var bytes = metadata()
        for n in 0..<bytes.count {
            #expect(FLACIndex(Array(bytes.prefix(n)), length: 99999) == nil)
        }
        bytes[11] ^= 1
        #expect(FLACIndex(bytes, length: 99999) == nil)
        bytes = metadata()
        bytes[21] &= 240
        bytes.replaceSubrange(22..<26, with: [0,0,0,0])
        #expect(FLACIndex(bytes, length: 99999) == nil)
        for size in [17,18,36] {
            let garbage = metadata(table: Array(repeating: 255, count: size))
            let index = try #require(FLACIndex(garbage, length: 99999))
            #expect(index.points.count == 1)
            #expect(index.audio == garbage.count)
        }
        var table = [UInt8](repeating: 0, count: 18)
        table[6] = 16
        table[15] = 19
        table[16] = 16
        let index = try #require(FLACIndex(metadata(table: table), length: 99999))
        #expect(index.points.last?.offset == 83)
        #expect(index.points.last?.frame == 1)
    }

    @Test(arguments: [4096,4608,1152])
    func frameChecks(block: Int) throws {
        for (rate,bits,channels) in [(44100,16,2),(48000,24,1),(96000,24,2)] {
            let bytes = metadata(block: block, rate: rate, bits: bits, channels: channels)
            let index = try #require(FLACIndex(bytes, length: 99999))
            #expect(index.pitch >= block * channels * bits / 8)
            let size = UInt8(try #require(FLACIndex.blocks.firstIndex(of: block))) << 4
            func packet(_ number: UInt8) -> [UInt8] {
                var b: [UInt8] = [255,248,size,UInt8(channels-1)<<4,number]
                b.append(UInt8(FLACIndex.crc(b, width: 8, polynomial: 7)))
                b += [0,255,248,0,1]
                let check = FLACIndex.crc(b, width: 16, polynomial: 0x8005)
                return b + [UInt8(check >> 8),UInt8(check & 255)]
            }
            let valid = packet(1) + packet(2)
            #expect(index.find(valid, offset: 99)?.frame == 1)
            for byte in [1,5,8,12] {
                var bad = valid
                bad[byte] ^= 1
                #expect(index.find(bad, offset: 99) == nil)
            }
        }
    }
}

/// What a FLAC costs before its first sound: every read is a trip of its own, one after the other.
struct FLACOpeningTests {
    struct Shape: Sendable, CustomTestStringConvertible {
        let testDescription: String
        /// The metadata blocks behind STREAMINFO: type and length.
        let blocks: [(type: UInt8, length: Int)]
        var frames = 30
        /// Reads up to the first audio. A file without a cover takes two.
        let reads: Int
        /// Those of them that fetch only the next header.
        var headers = 0
    }
    static let comments = (type: UInt8(4), length: 300), padding = (type: UInt8(1), length: 8192)
    static let cover = (type: UInt8(6), length: 200_000)
    static let shapes: [Shape] = [
        .init(testDescription: "no cover", blocks: [comments, padding], reads: 2),
        .init(testDescription: "nothing but audio", blocks: [], reads: 2),
        .init(testDescription: "cover behind the comments", blocks: [comments, cover, padding], reads: 2),
        .init(testDescription: "cover before the comments", blocks: [cover, comments, padding], reads: 2),
        .init(testDescription: "cover last", blocks: [comments, cover], reads: 2),
        .init(testDescription: "two covers", blocks: [comments, cover, cover, padding], reads: 3),
        .init(testDescription: "long lyrics, then a cover", blocks: [(4, 50_000), cover, padding], reads: 3),
        .init(testDescription: "cover above 8 MB", blocks: [(6, 9_000_000), comments, padding], reads: 2),
        // More of them than are read ahead for: behind the fifth only the header, and then the audio.
        .init(testDescription: "six covers", blocks: Array(repeating: cover, count: 6), reads: 7, headers: 1),
        .init(testDescription: "little audio behind the cover", blocks: [cover, comments], frames: 3, reads: 2),
    ]

    @Test(arguments: shapes)
    func aCoverCostsNoTripOfItsOwn(shape: Shape) async throws {
        let file = Self.file(shape.blocks, frames: shape.frames), source = Source(file, .exact)
        let view = PaddedFLAC(source)
        guard case let .loaded(data, _) = await Self.read(view, 0, 42 + 8201) else { Issue.record("no audio"); return }
        #expect(data.count == 42 + 8201)
        #expect(source.ranges.count == shape.reads, "\(source.ranges)")
        #expect(source.ranges.filter { $0.length < 8192 && $0.endInclusive < file.count - 1 }.map(\.length) == Array(repeating: 4, count: shape.headers))
    }

    /// Whatever stands before the audio and however the server cuts its answers: the same music.
    @Test(arguments: shapes, [Source.Answers.exact, .short])
    func theMusicIsTheSameWithAndWithoutACover(shape: Shape, answers: Source.Answers) async throws {
        let plain = try await Self.everything(PaddedFLAC(Source(Self.file([], frames: shape.frames), .exact)))
        let source = Source(Self.file(shape.blocks, frames: shape.frames), answers)
        #expect(try await Self.everything(PaddedFLAC(source)) == plain)
    }

    /// A server that answers a range with the whole file: the file goes to the player as it is.
    @Test
    func aServerWithoutRangesHandsOutTheFileItself() async throws {
        let file = Self.file([Self.comments, Self.cover, Self.padding]), view = PaddedFLAC(Source(file, .wholeAfterTheFirst))
        guard case let .loaded(data, info) = await Self.read(view, 0, 262_144) else { Issue.record("no answer"); return }
        #expect(data == file.prefix(PaddedFLAC.firstRead))
        #expect(info.contentLength == Int64(file.count))
    }

    /// A complete listen still leaves the whole original behind, and no cover is read twice.
    @Test
    func aCompleteListenKeepsTheCoverToo() async throws {
        let file = Self.file([Self.comments, Self.cover, Self.cover, Self.padding], frames: 90)
        let source = Source(file, .exact)
        let view = PaddedFLAC(DulcetCachingPlaybackResource(source: source) { _, _, _ in })
        _ = try await Self.everything(view)
        let audio = file.count - 90 * 8201
        func uncovered() -> Int {
            source.ranges.sorted { $0.start < $1.start }.reduce(into: (at: Int64(0), missing: Int64(0))) { sum, range in
                sum.missing += max(0, range.start - sum.at)
                sum.at = max(sum.at, range.endInclusive + 1)
            }.missing == 0 ? 0 : 1
        }
        for _ in 0..<500 where uncovered() != 0 { try await Task.sleep(for: .milliseconds(10)) }
        #expect(uncovered() == 0, "\(source.ranges)")
        let ahead = source.ranges.filter { $0.start < audio }.reduce(0) { $0 + min(Int($1.endInclusive) + 1, audio) - Int($1.start) }
        #expect(ahead == audio, "\(source.ranges)")
    }

    /// The next song's beginning is fetched before its turn. The player finds it there, also what is still on
    /// its way, and the music is the same.
    @Test(arguments: [Source.Answers.exact, .short, .slow])
    func theNextSongsBeginningIsReadOnceAndAheadOfThePlayer(answers: Source.Answers) async throws {
        let file = Self.file([Self.comments, Self.cover], frames: 120), source = Source(file, answers), view = PaddedFLAC(source)
        await Self.readOn(view)
        #expect(source.ranges.isEmpty, "a song nobody opened is left alone")
        _ = await Self.read(view, 0, 2)
        async let ahead: Void = Self.readOn(view)
        let music = try await Self.everything(view)
        await ahead
        #expect(music == (try await Self.everything(PaddedFLAC(Source(Self.file([], frames: 120), .exact)))))
        if answers != .short {
            let starts = source.ranges.map(\.start)
            #expect(Set(starts).count == starts.count, "\(source.ranges)")
        }
    }

    @Test
    func aSongReadAheadStartsWithoutTheNetwork() async throws {
        let source = Source(Self.file([Self.comments, Self.cover], frames: 120), .exact), view = PaddedFLAC(source)
        _ = await Self.read(view, 0, 2)
        await Self.readOn(view)
        let trips = source.ranges.count
        for start in stride(from: 0, to: 900_000, by: 262_144) { _ = await Self.read(view, start, 262_144) }
        #expect(source.ranges.count == trips)
    }

    /// Read whole, the next song plays through a dead spot that began before it did, and the cache can keep it.
    @Test
    func theWholeNextSongPlaysWithoutTheNetwork() async throws {
        let file = Self.file([Self.comments, Self.cover], frames: 400)
        let source = Source(file, .exact), view = PaddedFLAC(DulcetCachingPlaybackResource(source: source) { _, _, _ in })
        _ = await Self.read(view, 0, 2)
        await Self.readOn(view)
        #expect(source.ranges.allSatisfy { $0.endInclusive < file.count - 400_000 }, "its beginning only")
        while await view.readOn(whole: true) == nil {}
        let read = source.ranges.sorted { $0.start < $1.start }
        #expect(read.first?.start == 0 && read.last?.endInclusive == Int64(file.count - 1) &&
                zip(read, read.dropFirst()).allSatisfy { $0.endInclusive + 1 == $1.start }, "\(read)")
        let music = try await Self.everything(view)
        #expect(source.ranges.count == read.count)
        #expect(music == (try await Self.everything(PaddedFLAC(Source(Self.file([], frames: 400), .exact)))))
    }

    /// At times the player goes on in the next song by itself. Twice the mobile data is something nobody would see.
    @Test
    func thePlayersOwnReadingAndTheReadingAheadShareTheirPieces() async throws {
        let source = Source(Self.file([], frames: 400), .exact), view = PaddedFLAC(source)
        _ = await Self.read(view, 0, 2)
        async let ahead: Void = { while await view.readOn(whole: true) == nil { await Task.yield() } }()
        _ = try await Self.everything(view)
        await ahead
        let read = source.ranges.sorted { $0.start < $1.start }
        #expect(zip(read, read.dropFirst()).allSatisfy { $0.endInclusive < $1.start }, "\(read)")
    }

    /// A server that is busy says so before the song's turn comes, not in its middle.
    @Test
    func aRefusedPieceOfTheNextSongIsReported() async throws {
        let source = Source(Self.file([], frames: 120), .refusedLater), view = PaddedFLAC(source)
        _ = await Self.read(view, 0, 2)
        guard case .failed(.serverBusy, _) = await view.readOn() else { Issue.record("not reported"); return }
    }

    private static func readOn(_ view: PaddedFLAC) async {
        while true { if await view.readOn() != nil { return } }
    }

    private static func read(_ view: PaddedFLAC, _ start: Int, _ count: Int) async -> DulcetPlaybackResourceLoadOutcome {
        await withCheckedContinuation { answer in
            _ = view.load(.init(range: .init(start: Int64(start), endInclusive: Int64(start + count - 1)),
                                requiresAudioSignature: start == 0)) { answer.resume(returning: $0) }
        }
    }

    private static func everything(_ view: PaddedFLAC) async throws -> Data {
        var result = Data()
        while true {
            guard case let .loaded(data, info) = await read(view, result.count, 262_144), !data.isEmpty else {
                throw URLError(.cannotDecodeRawData)
            }
            result += data
            if result.count >= info.contentLength { return result }
        }
    }

    @Test
    func aShortFinalBlockKeepsAllItsSamplesEvenWhenTheyLookLikeATag() async throws {
        let file = Self.file([], frames: 6, shortLast: true)
        let index = try #require(FLACIndex(Array(file.prefix(42)), length: file.count))
        let padded = try await Self.everything(PaddedFLAC(Source(file, .exact)))
        let last = 42 + 5 * index.pitch
        #expect(padded.count == last + index.pitch)
        #expect(padded.dropFirst(last).prefix(4105) == file.suffix(4105))
    }

    static func file(_ blocks: [(type: UInt8, length: Int)], frames: Int = 30, shortLast: Bool = false) -> Data {
        var file = Data([102, 76, 97, 67, blocks.isEmpty ? 128 : 0, 0, 0, 34, 16, 0, 16, 0]) + Data(count: 6)
        let format = (UInt64(44100) << 44) | (UInt64(15) << 36) | UInt64(4096 * frames - (shortLast ? 2048 : 0))
        file += withUnsafeBytes(of: format.bigEndian) { Data($0) }
        file += Data(count: 16)
        for (number, block) in blocks.enumerated() {
            file += Data([block.type | (number == blocks.count - 1 ? 128 : 0), UInt8(block.length >> 16),
                          UInt8(block.length >> 8 & 255), UInt8(block.length & 255)])
            file += Data(count: block.length)
        }
        for number in 0..<frames {
            let short = shortLast && number == frames - 1
            var frame: [UInt8] = [255, 248, short ? 0xb9 : 0xc9, 8]
            frame += number < 128 ? [UInt8(number)] : [UInt8(192 | number >> 6), UInt8(128 | number & 63)]
            frame.append(UInt8(FLACIndex.crc(frame, width: 8, polynomial: 7)))
            frame += [2] + Array(repeating: UInt8(truncatingIfNeeded: number), count: short ? 4096 : 8192)
            if short {
                let at = frame.count + 2 - 128
                frame.replaceSubrange(at..<(at+3), with: "TAG".utf8)
            }
            let crc = FLACIndex.crc(frame, width: 16, polynomial: 0x8005)
            file += Data(frame + [UInt8(crc >> 8), UInt8(truncatingIfNeeded: crc)])
        }
        return file
    }

    final class Source: DulcetPlaybackResourceLoading, @unchecked Sendable {
        enum Answers: Sendable { case exact, short, slow, refusedLater, wholeAfterTheFirst }
        private final class Nothing: DulcetPlaybackResourceLoadOperation { func cancel() {} }
        let description = "FLAC file"
        private let file: Data
        private let answers: Answers
        private let lock = NSLock()
        private var asked: [DulcetPlaybackByteRange] = []
        init(_ file: Data, _ answers: Answers) { self.file = file; self.answers = answers }
        var ranges: [DulcetPlaybackByteRange] { lock.withLock { asked } }

        func load(_ request: DulcetPlaybackResourceLoadRequest,
                  completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void)
            -> any DulcetPlaybackResourceLoadOperation {
            let first = lock.withLock { asked.append(request.range); return asked.count == 1 }
            var body = Data(file.dropFirst(Int(request.range.start)).prefix(Int(request.range.length)))
            switch answers {
            case .exact, .slow, .refusedLater: break
            case .short: body = body.prefix(50_000)
            case .wholeAfterTheFirst: if !first { body = file }
            }
            if answers == .refusedLater, request.range.start > 131_072 {
                completion(.failed(error: .serverBusy(retryAfter: 1), refreshReason: nil))
                return Nothing()
            }
            let reply = DulcetPlaybackResourceLoadOutcome.loaded(
                data: body, contentInformation: .init(contentLength: Int64(file.count), supportsByteRanges: true))
            if answers == .slow {
                DispatchQueue.global().asyncAfter(deadline: .now() + 0.02) { completion(reply) }
            } else { completion(reply) }
            return Nothing()
        }
    }
}
