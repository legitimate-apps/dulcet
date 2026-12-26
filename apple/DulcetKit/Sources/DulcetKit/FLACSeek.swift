import Foundation

/// Source offsets always refer to the original FLAC. A seek table is only a hint.
struct FLACIndex: Sendable {
    struct Point: Sendable {
        let frame: Int
        let offset: Int
    }
    let stream: [UInt8]
    let block, rate, channels, bits, samples, audio, length: Int
    let points: [Point]
    static let blocks = [0,192,576,1152,2304,4608,0,0,256,512,1024,2048,4096,8192,16384,32768]
    static let rates = [0,88200,176400,192000,8000,16000,22050,24000,32000,44100,48000,96000]
    static let depths = [0,8,0,12,16,20,24,32]

    init?(_ bytes: [UInt8], length: Int, extra: [Int:[UInt8]] = [:]) {
        guard bytes.count >= 42, bytes.starts(with: Array("fLaC".utf8)),
              bytes[4] & 127 == 0, bytes[5...7].elementsEqual([0,0,34]) else { return nil }
        func read(_ p: Int, _ count: Int) -> UInt64 {
            bytes[p..<(p+count)].reduce(0) { $0 << 8 | UInt64($1) }
        }
        stream = Array(bytes[8..<42])
        block = Int(read(8,2))
        let packed = read(18,8)
        rate = Int(packed >> 44)
        channels = Int(packed >> 41 & 7) + 1
        bits = Int(packed >> 36 & 31) + 1
        samples = Int(packed & 0xfffffffff)
        guard block > 0, block == read(10,2), Self.blocks.contains(block),
              rate > 0, Self.rates.contains(rate), [16,24].contains(bits),
              samples > 0, length > 42, length < Int.max / 2 else { return nil }
        self.length = length
        var p = 4
        var hints: [Point] = []
        while true {
            let tag: UInt8, size: Int
            if p + 4 <= bytes.count {
                tag = bytes[p]
                size = Int(read(p+1,3))
            } else if let next = extra[p], next.count >= 4 {
                tag = next[0]
                size = Int(next[1])*65536 + Int(next[2])*256 + Int(next[3])
            } else { return nil }
            p += 4
            guard p + size < length, tag & 127 != 127 else { return nil }
            if tag & 127 == 3, size % 18 == 0, p + size <= bytes.count {
                for i in stride(from: p, to: p+size, by: 18) {
                    let sample = read(i,8), offset = read(i+8,8)
                    if sample < samples, sample % UInt64(block) == 0, offset < length {
                        hints.append(Point(frame: Int(sample)/block, offset: Int(offset)))
                    }
                }
            }
            p += size
            if tag & 128 != 0 { break }
        }
        audio = p
        var valid = [Point(frame: 0, offset: p)]
        for hint in hints where hint.offset < length-p {
            if hint.frame > valid.last!.frame && p+hint.offset > valid.last!.offset {
                valid.append(Point(frame: hint.frame, offset: p+hint.offset))
            }
        }
        points = valid
    }

    static func crc<S: Sequence>(_ bytes: S, width: Int, polynomial: Int) -> Int where S.Element == UInt8 {
        if width == 16 {
            var v = 0
            for byte in bytes { v = ((v << 8) & 65535) ^ table[(v >> 8) ^ Int(byte)] }
            return v
        }
        var value = 0
        for byte in bytes {
            value ^= Int(byte) << (width-8)
            for _ in 0..<8 {
                value = (value << 1) ^ (value & (1 << (width-1)) == 0 ? 0 : polynomial)
            }
        }
        return value & ((1 << width)-1)
    }

    func header(_ b: [UInt8], at i: Int) -> Int? {
        guard i >= 0, i <= b.count-6, b[i] == 255, b[i+1] == 248, b[i+3] & 1 == 0 else { return nil }
        let assignment = Int(b[i+3] >> 4), depth = Int(b[i+3] >> 1 & 7)
        let r = Int(b[i+2] & 15), size = Int(b[i+2] >> 4)
        guard assignment <= 10, (assignment >= 8 ? 2 : assignment+1) == channels,
              depth == 0 || Self.depths[depth] == bits,
              r < Self.rates.count, r == 0 || Self.rates[r] == rate,
              size != 0 else { return nil }
        let first = b[i+4], n = (~first).leadingZeroBitCount
        guard n != 1, n <= 6, i+4+max(n,1) < b.count else { return nil }
        var frame = Int(first & (127 >> n))
        var j = i+5
        while j < i+4+n {
            guard b[j] & 192 == 128 else { return nil }
            frame = frame << 6 | Int(b[j] & 63)
            j += 1
        }
        var frameSamples = Self.blocks[size]
        if size == 6 || size == 7 {
            guard j+2 < b.count else { return nil }
            frameSamples = size == 6 ? Int(b[j])+1 : Int(b[j])*256+Int(b[j+1])+1
            j += size == 6 ? 1 : 2
        }
        guard frameSamples == min(block, samples - frame * block) else { return nil }
        guard frame >= [0,0,128,2048,65536,2097152,67108864][n], frame*block < samples,
              Self.crc(b[i..<j], width: 8, polynomial: 7) == b[j] else { return nil }
        return frame
    }

    // A strong heuristic, not a subframe parse. Encoded samples can deliberately
    // reproduce a valid frame CRC followed by the expected CRC-8 header.
    func find(_ b: [UInt8], offset: Int) -> Point? {
        var prior: (Int,Int)?
        for i in b.indices where b[i] == 255 {
            guard let frame = header(b, at: i) else { continue }
            if let (j,k) = prior, frame == k+1, i-j >= 10,
               Self.crc(b[j..<i], width: 16, polynomial: 0x8005) == 0 {
                return Point(frame: k, offset: offset+j)
            }
            prior = (i,frame)
        }
        return nil
    }

    private static let table = (0..<256).map { byte in
        var v = byte << 8
        for _ in 0..<8 { v = (v << 1) ^ (v & 32768 == 0 ? 0 : 0x8005) }
        return v & 65535
    }

    var frames: Int { (samples + block - 1) / block }
    var pitch: Int {
        let maxSize = Int(stream[7]) << 16 | Int(stream[8]) << 8 | Int(stream[9])
        return max(maxSize, verbatim) + 16
    }
    // Stereo side channels can take one extra bit per sample.
    var verbatim: Int {
        (block * (channels * bits + (channels == 2 ? 1 : 0)) + 7) / 8 + channels + 16
    }
    var prefix: Data {
        var info = stream
        // Apple also uses this bound to scan for the next sync. Allow
        // several missing headers without changing the actual frame stride.
        let scan = max(65536, 4 * pitch)
        info[4...8] = [0, 0, 0, UInt8(scan >> 16), UInt8(truncatingIfNeeded: scan >> 8)]
        info[9] = UInt8(truncatingIfNeeded: scan)
        for i in 18..<34 { info[i] = 0 }
        return Data([102,76,97,67,128,0,0,34] + info)
    }
}

/// Where a song goes that is brought to this device ahead of its turn.
public struct DulcetSongKeeper: Sendable {
    public typealias Keep = @MainActor @Sendable (DulcetPlaybackResourceLoadRequest, Data, DulcetPlaybackContentInformation) async -> Bool
    let keep: Keep
    let end: @MainActor @Sendable () -> Void

    /// `keep` answers whether that piece is kept, `end` is called once, after the last one.
    public init(keep: @escaping Keep, end: @escaping @MainActor @Sendable () -> Void) {
        self.keep = keep
        self.end = end
    }
}

public enum DulcetWholeRead: Sendable {
    case whole
    case failed(DulcetPlaybackFailure)
    /// Too long, or it can't be kept.
    case refused
    /// Called off, or the link was never free.
    case over
}

public extension DulcetPlaybackResourceLoading {
    /// Reads the song from its first byte to its last. The next piece is asked for once the last one is kept and the link
    /// `isFree`, for which it waits two minutes at most.
    func readWhole(when isFree: @escaping @MainActor () -> Bool, into keeper: DulcetSongKeeper) async -> DulcetWholeRead {
        let result = await readPieces(when: isFree, into: keeper)
        await keeper.end()
        return result
    }

    private func readPieces(when isFree: @escaping @MainActor () -> Bool, into keeper: DulcetSongKeeper) async -> DulcetWholeRead {
        var at: Int64 = 0, length = Int64.max
        while at < length {
            let since = ContinuousClock.now
            while await !isFree() {
                guard since.duration(to: .now) < .seconds(120), (try? await Task.sleep(for: .milliseconds(500))) != nil else { return .over }
            }
            let range = DulcetPlaybackByteRange(start: at, endInclusive: min(length, at + DulcetPlaybackPieces.largest / 2) - 1)
            switch await FLACProbe().read(self, range) {
            case .cancelled: return .over
            case let .failed(error, _): return .failed(error)
            case let .loaded(data, information):
                guard !Task.isCancelled else { return .over }
                guard !data.isEmpty, information.contentLength <= DulcetURLSessionPlaybackResource.mostAhead,
                      await keeper.keep(.init(range: range, requiresAudioSignature: at == 0), data, information) else { return .refused }
                at += Int64(data.count)
                length = information.contentLength
            }
        }
        return .whole
    }
}

private final class FLACProbe: @unchecked Sendable {
    typealias Result = DulcetPlaybackResourceLoadOutcome
    private let lock = NSLock()
    private var pending: CheckedContinuation<Result, Never>?
    private var operation: (any DulcetPlaybackResourceLoadOperation)?
    private var cancelled = false

    func read(_ source: any DulcetPlaybackResourceLoading, _ range: DulcetPlaybackByteRange) async -> Result {
        await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                let start = lock.withLock {
                    guard !cancelled else { return false }
                    pending = continuation
                    return true
                }
                guard start else { continuation.resume(returning: .cancelled); return }
                let op = source.load(.init(range: range, requiresAudioSignature: range.start == 0)) { [weak self] reply in
                    self?.complete(reply)
                }
                let stop = lock.withLock {
                    if pending != nil { operation = op }
                    return cancelled
                }
                if stop { op.cancel() }
            }
        } onCancel: {
            self.complete(.cancelled)
        }
    }

    private func complete(_ result: Result) {
        lock.lock()
        if case .cancelled = result { cancelled = true }
        let callback = pending
        let op = operation
        pending = nil
        operation = nil
        lock.unlock()
        callback?.resume(returning: result)
        if case .cancelled = result { op?.cancel() }
    }
}

/// One reader per asset. The observer that stores original bytes sits below this
/// adapter. Only this side of the boundary knows the virtual length and offsets.
actor PaddedFLAC: DulcetPlaybackResourceLoading {
    nonisolated let description = "FLAC frame reader"
    private let source: any DulcetPlaybackResourceLoading
    private var opening: Task<FLACIndex?, Error>?
    private var head: DulcetPlaybackResourceLoadOutcome?
    private var offsets = [Int:Int]()
    private var blocks: [(start: Int, bytes: [UInt8])] = []
    /// What ``readOn(whole:)`` brought. It stays as long as the song does.
    private var early: [(start: Int, bytes: [UInt8])] = []
    /// Where the player itself is reading. At times it does go on in the next song, and then nothing is read twice.
    private var reads: [Int] = []
    private var contiguousEnd = 0
    typealias MetadataRefill = @Sendable () -> Void
    private let scheduleRefill: @Sendable (@escaping MetadataRefill) -> Void
    private var metadataStarted = false
    /// Metadata the start skipped over, read later so that a complete listen can keep the file.
    private var skipped: [Range<Int>] = []
    /// The head of most files. It holds a whole window of ``PlaybackTransfer/measure(_:now:)`` as well: on a link nobody
    /// knows, that window decides whether the original comes in time.
    static let firstRead = 40960
    /// Room for the block headers behind a cover and the usual 8 KB of padding. More of either costs a
    /// trip of its own.
    private static let metadataBehindCover = 32768
    /// So many reads of that size, whatever kind of block they lie behind. After them, only the next header.
    private static let readsAhead = 4
    private static func opening(_ pitch: Int) -> Int { max(131072, 2 * pitch + 32) }
    private var trailerStarted = false
    /// The piece ``readOn()`` is getting. Who needs it waits for it instead of asking for it again.
    private var ahead: (range: Range<Int>, piece: Task<Void, Never>)?
    /// The player starts a song with about half of this in hand. The rest is for a gap in the network, when the
    /// song's turn comes in the middle of one.
    private static let secondsAhead = 30, mostAhead = 5 * 1024 * 1024
    /// Nine of ten lossless songs are smaller.
    static let mostWhole = 48 * 1024 * 1024

    init(_ source: any DulcetPlaybackResourceLoading,
         scheduleRefill: @escaping @Sendable (@escaping MetadataRefill) -> Void = { $0() }) {
        self.source = source
        self.scheduleRefill = scheduleRefill
    }

    nonisolated func observeTransfers(_ observer: @escaping @Sendable (DulcetPlaybackTransferTiming) -> Void) -> Bool {
        source.observeTransfers(observer)
    }
    /// Its own reads and the refill go through the source too, so they wait there.
    nonisolated func holdTransfers(_ held: Bool, interrupting: Bool) {
        source.holdTransfers(held, interrupting: interrupting)
    }

    private final class Read: DulcetPlaybackResourceLoadOperation {
        let task: Task<Void, Never>
        init(_ task: Task<Void, Never>) { self.task = task }
        func cancel() { task.cancel() }
    }

    private struct Failure: Error {
        let outcome: DulcetPlaybackResourceLoadOutcome
        init(_ outcome: DulcetPlaybackResourceLoadOutcome = .failed(error: .protocolViolation, refreshReason: nil)) {
            self.outcome = outcome
        }
    }

    nonisolated func load(_ request: DulcetPlaybackResourceLoadRequest,
                          completion: @escaping @Sendable (DulcetPlaybackResourceLoadOutcome) -> Void)
        -> any DulcetPlaybackResourceLoadOperation {
        Read(Task {
            do { completion(try await read(request)) }
            catch let failure as Failure { completion(failure.outcome) }
            catch { completion(.cancelled) }
        })
    }

    private func fetch(_ start: Int, _ count: Int) async throws -> (Data, DulcetPlaybackContentInformation) {
        try Task.checkCancellation()
        abandonSkippedMetadataIfNeeded()
        let range = DulcetPlaybackByteRange(start: Int64(start), endInclusive: Int64(start + count - 1))
        let result = await FLACProbe().read(source, range)
        guard case let .loaded(data, info) = result else { throw Failure(result) }
        guard !data.isEmpty else { throw Failure() }
        return (data, info)
    }

    /// Every read is a trip of its own, and the player starts only with many seconds in hand. What
    /// goes on where the last read ended grows, up to four seconds of the song; the first read at a new
    /// place stays small, so that a jump on a slow link isn't kept waiting.
    private func piece(_ start: Int, _ count: Int, _ idx: FLACIndex) -> Int {
        guard let last = (blocks + early).last(where: { $0.start + $0.bytes.count == start }) else { return count }
        let four = 4 * (idx.length - idx.audio) / max(1, idx.samples / max(1, idx.rate))
        return min(idx.length - start, max(count, min(2 * last.bytes.count, four, Int(DulcetPlaybackPieces.largest))))
    }

    enum ReadAhead: Sendable {
        case beginning, whole, limit, cancelled
        case failed(DulcetPlaybackFailure, DulcetPlaybackSourceRefreshReason?)
    }

    /// Reads the song's beginning before anyone asks for it, or all of it. AVFoundation opens the song behind the one
    /// that plays, looks at its first moments and then asks for nothing more until its turn has come. One piece for
    /// each call, so that the link is judged anew for the next: nil when more is to come, else how it ended.
    /// The metadata comes last. With it the file is complete, and the cache keeps it even if its turn never comes.
    func readOn(whole: Bool = false) async -> ReadAhead? {
        guard let idx = try? await opening?.value else { return .cancelled }
        guard ahead == nil else { return nil }
        let rate = (idx.length - idx.audio) / max(1, idx.samples / max(1, idx.rate))
        let goal = min(idx.length, idx.audio + (whole ? Self.mostWhole : min(Self.mostAhead, Self.secondsAhead * rate)))
        // What the player has read without a gap it has, even where it is no longer kept here.
        var start = max(idx.audio, contiguousEnd)
        while let hit = block(at: start) { start = hit.start + hit.bytes.count }
        guard !reads.contains(start) else { return nil }
        let isMusic = start < goal
        let count: Int
        if isMusic {
            count = piece(start, min(131072, idx.length - start), idx)
        } else {
            guard whole else { return .beginning }
            guard start == idx.length else { return .limit }
            guard let gap = skipped.first, !metadataStarted, mayRefillMetadata else { return .whole }
            (start, count) = (gap.lowerBound, min(262144, gap.count))
        }
        var ended: ReadAhead?
        let piece = Task {
            defer { ahead = nil }
            do {
                let (data, info) = try await fetch(start, count)
                guard info.contentLength == idx.length, data.count <= count else { throw Failure() }
                if isMusic { return early.append((start, Array(data))) }
                guard let gap = skipped.first, gap.lowerBound == start else { return }
                skipped.replaceSubrange(0..<1, with: data.count < gap.count ? [start + data.count..<gap.upperBound] : [])
            } catch let failure as Failure {
                if case let .failed(error, reason) = failure.outcome { ended = .failed(error, reason) }
                else { ended = .cancelled }
            } catch { ended = .cancelled }
        }
        ahead = (start..<(start + count), piece)
        await withTaskCancellationHandler { await piece.value } onCancel: { piece.cancel() }
        return ended
    }

    private func block(at place: Int) -> (start: Int, bytes: [UInt8])? {
        func holds(_ block: (start: Int, bytes: [UInt8])) -> Bool { block.start <= place && place < block.start + block.bytes.count }
        return blocks.last(where: holds) ?? early.last(where: holds)
    }

    private func keep(_ start: Int, _ data: Data) {
        blocks.append((start, Array(data)))
        while blocks.reduce(0, { $0 + $1.bytes.count }) > 8 * 1024 * 1024 { blocks.removeFirst() }
    }

    private func bytes(_ start: Int, _ count: Int, _ idx: FLACIndex) async throws -> [UInt8] {
        try Task.checkCancellation()
        guard start >= 0, start < idx.length else { throw Failure() }
        let end = min(idx.length, start + count)
        var result = [UInt8]()
        var at = start
        while at < end {
            if let hit = block(at: at) {
                let part = hit.bytes.dropFirst(at - hit.start).prefix(end - at)
                result += part
                at += part.count
            } else if let ahead, ahead.range.contains(at) {
                await ahead.piece.value
                try Task.checkCancellation()
            } else {
                let count = piece(at, end-at, idx), place = at
                reads.append(place)
                defer { reads.removeAll { $0 == place } }
                let (data, info) = try await fetch(at, count)
                guard info.contentLength == idx.length, data.count <= count else { throw Failure() }
                keep(at, data)
                let part = data.prefix(end-at)
                result += part
                at += part.count
            }
        }
        // Artwork can be much larger than the header. Skip it on startup,
        // and only refill once the song's audio is wholly loaded and not competing with the next song.
        // A tail probe or a jump over a hole must never start a refill.
        if start <= max(idx.audio, contiguousEnd) { contiguousEnd = max(contiguousEnd, end) }
        if contiguousEnd >= idx.length { startMetadataRefillIfReady() }
        return result
    }

    private func abandonSkippedMetadataIfNeeded() {
        if !skipped.isEmpty, DulcetLowDataMode.isOn {
            (source as? DulcetCachingPlaybackResource)?.cacheWrite?.abandon()
            skipped.removeAll()
        }
    }

    private var mayRefillMetadata: Bool {
        abandonSkippedMetadataIfNeeded()
        return (source as? DulcetCachingPlaybackResource)?.cachesRemoteResponses == true
    }

    private func startMetadataRefillIfReady() {
        guard !metadataStarted, !skipped.isEmpty, mayRefillMetadata else { return }
        metadataStarted = true
        // A short track can hand off immediately. Keep only the source and the missing ranges.
        scheduleRefill { [source, skipped] in Self.refill(skipped, from: source) }
    }

    private static func refill(_ gaps: [Range<Int>], from source: any DulcetPlaybackResourceLoading) {
        Task(priority: .utility) {
            for gap in gaps {
                var at = gap.lowerBound
                while at < gap.upperBound, !Task.isCancelled {
                    if DulcetLowDataMode.isOn {
                        (source as? DulcetCachingPlaybackResource)?.cacheWrite?.abandon()
                        return
                    }
                    let range = DulcetPlaybackByteRange(start: Int64(at),
                        endInclusive: Int64(min(gap.upperBound, at + 262144)-1))
                    guard case let .loaded(data, _) = await FLACProbe().read(source, range),
                          !data.isEmpty else { return }
                    at += data.count
                }
            }
        }
    }

    private func locate(_ frame: Int, _ idx: FLACIndex) async throws -> FLACIndex.Point {
        if let offset = offsets[frame] { return .init(frame: frame, offset: offset) }
        var low = FLACIndex.Point(frame: 0, offset: idx.audio)
        var high = FLACIndex.Point(frame: idx.frames, offset: idx.length)
        let span = max(32768, 2 * idx.pitch + 32)
        // End probes need the real last frame, including its short block.
        if idx.frames - frame <= 8 {
            let start = max(idx.audio, idx.length - (idx.frames-frame+2)*idx.pitch)
            if let p = idx.find(try await bytes(start, idx.length-start, idx), offset: start),
               p.frame <= frame { return p }
        }
        var hint = idx.points.last { $0.frame > 0 && $0.frame <= frame }
        var visited = Set<Int>()
        for _ in 0..<9 {
            if frame == low.frame { break }
            let fraction = Double(frame-low.frame) / Double(high.frame-low.frame)
            let estimate = low.offset + Int(Double(high.offset-low.offset) * fraction)
            let start = hint?.offset ?? max(low.offset, estimate - span/2)
            hint = nil
            guard visited.insert(start).inserted else { break }
            let block = try await bytes(start, span, idx)
            guard let p = idx.find(block, offset: start),
                  p.frame >= low.frame, p.frame < high.frame,
                  p.offset >= low.offset, p.offset < high.offset else { continue }
            offsets[p.frame] = p.offset
            if p.frame <= frame {
                low = p
                if (frame-p.frame)*idx.pitch <= 65536 { break }
            } else { high = p }
        }
        return low
    }

    private func decide() async throws -> FLACIndex? {
        let (data, info) = try await fetch(0, Self.firstRead)
        head = .loaded(data: data, contentInformation: info)
        let raw = Array(data)
        // Reject unsupported STREAMINFO before following any metadata.
        guard info.supportsByteRanges, raw.count >= 42 else { return nil }
        var stream = Array(raw.prefix(42))
        stream[4] |= 128
        guard let format = FLACIndex(stream, length: Int(info.contentLength)),
              format.pitch <= 262144, format.frames <= 2_000_000 else { return nil }
        var extra = [Int:[UInt8]]()
        // A block that ends behind the first read is a cover, and what follows it is small: the
        // remaining headers and the first audio come with one read. It takes one read for each such
        // block, and the audio in the last of them isn't asked for again.
        var behind = [(start: Int, bytes: [UInt8])]()
        do {
            var at = 4
            for _ in 0..<64 {
                guard at+4 <= info.contentLength else { break }
                let h: [UInt8]
                if at+4 <= raw.count { h = Array(raw[at..<at+4]) }
                else {
                    if let last = behind.last, at+4 <= last.start+last.bytes.count {
                        h = Array(last.bytes[(at-last.start)...].prefix(4))
                    } else {
                        let ahead = behind.count < Self.readsAhead ? Self.opening(format.pitch) + Self.metadataBehindCover : 4
                        let count = min(ahead, Int(info.contentLength)-at)
                        let (more, now) = try await fetch(at, count)
                        guard more.count >= 4, more.count <= count else { break }
                        h = Array(more.prefix(4))
                        // The audio read finds out about a file that changed meanwhile.
                        if ahead > 4, now.contentLength == info.contentLength { behind.append((at, Array(more))) }
                    }
                    extra[at] = h
                }
                if h[0] >= 128 { break }
                at += 4 + Int(h[1])*65536 + Int(h[2])*256 + Int(h[3])
            }
        }
        guard let idx = FLACIndex(raw, length: Int(info.contentLength), extra: extra) else { return nil }
        blocks = [(0, raw)] + behind
        skipped = []
        var known = raw.count
        for (start, bytes) in behind {
            if start > known { skipped.append(known..<start) }
            known = max(known, start + bytes.count)
        }
        if known < idx.audio { skipped.append(known..<idx.audio) }
        if idx.audio + 16 <= raw.count, idx.header(raw, at: idx.audio) != 0 { return nil }
        let first = try await bytes(idx.audio, min(Self.opening(idx.pitch), idx.length-idx.audio), idx)
        guard idx.header(first, at: 0) == 0,
              idx.frames == 1 || idx.find(first, offset: idx.audio)?.frame == 0 else {
            return nil
        }
        abandonSkippedMetadataIfNeeded()
        offsets[0] = idx.audio
        head = nil
        return idx
    }

    private func read(_ request: DulcetPlaybackResourceLoadRequest) async throws -> DulcetPlaybackResourceLoadOutcome {
        // Install the shared decision before the first suspension. No later
        // malformed packet can change this asset's byte coordinates.
        if opening == nil {
            // Only the shared task can retire itself. A cancelled waiter
            // must neither cancel another read nor clear a newer attempt.
            opening = Task {
                do { return try await decide() }
                catch {
                    opening = nil
                    throw error
                }
            }
        }
        let decision = try await opening?.value
        try Task.checkCancellation()
        guard let idx = decision else {
            if request.range.start == 0, let head { return head }
            return await FLACProbe().read(source, request.range)
        }
        let pitch = idx.pitch, length = 42 + pitch * idx.frames
        let a = Int(request.range.start)
        guard a < length else { throw Failure() }
        let end = min(length, a + min(Int(request.range.length), 262144))
        // Virtual frame n occupies [42 + n*P, 42 + (n+1)*P).
        // Stop on a complete frame at a read boundary. The next load
        // continues at its known original offset without another lookup.
        var output = Data()
        if a < 42 { output += idx.prefix[a..<min(42,end)] }
        if end > 42 {
            let target = max(0, a-42)/pitch
            var point = try await locate(target, idx)
            while point.frame < idx.frames && point.offset < idx.length {
                let count = max(131072, 2*pitch+32)
                let raw = try await bytes(point.offset, count, idx)
                var i = 0
                while i < raw.count {
                    let n = point.frame
                    let last = n == idx.frames-1
                    let eof = point.offset + raw.count == idx.length
                    var j = i + 1
                    if last {
                        j = idx.length - point.offset
                        if j > raw.count && i > 0 { break }
                        if eof {
                            j = Self.audioEnd(raw, from: i)
                        } else {
                            // APE artwork can exceed a complete read block.
                            let footer = try await bytes(idx.length-160, 160, idx)
                            j = Self.audioEnd(raw, from: i, footer: footer, length: j)
                            if !trailerStarted, contiguousEnd >= point.offset + raw.count,
                               contiguousEnd < idx.length-160 {
                                trailerStarted = true
                                skipped.append(contiguousEnd..<(idx.length-160))
                                startMetadataRefillIfReady()
                            }
                        }
                    } else {
                        // A convincing header can be verbatim PCM. Search the
                        // entire possible frame before using any recovery hint.
                        var hint: (offset: Int, frame: Int)?
                        while j < raw.count {
                            if raw[j] == 255, let next = idx.header(raw, at: j), next > n {
                                if next == n+1, FLACIndex.crc(raw[i..<j], width: 16, polynomial: 0x8005) == 0 {
                                    hint = nil
                                    break
                                }
                                if hint == nil { hint = (j, next) }
                            }
                            if j-i >= pitch && hint != nil { break }
                            j += 1
                        }
                        var advance = 1
                        if let hint {
                            // A partial block cannot rule out a healthy boundary.
                            if !eof && i + pitch + 16 > raw.count { break }
                            j = hint.offset
                            advance = hint.frame-n
                            if hint.frame != idx.frames-1 {
                                if let verified = idx.find(Array(raw[j...]), offset: j), verified.frame > n {
                                    j = verified.offset
                                    advance = verified.frame-n
                                } else if !eof && i > 0 { break }
                            }
                        }
                        if j >= raw.count-16 && !eof && i > 0 { break }
                        if advance > 1 {
                            // Partition a run of damaged slots deterministically
                            // so arbitrary reads meet the same surviving frame.
                            j = i + max(1, (j-i)/advance)
                        }
                    }
                    let v = 42+n*pitch
                    if n >= target {
                        let lo = max(0,a-v), hi = min(pitch,end-v)
                        let stop = max(lo,min(hi,j-i))
                        if stop > lo { output.append(contentsOf: raw[(i+lo)..<(i+stop)]) }
                        output += Data(count: hi-stop)
                    }
                    offsets[n] = point.offset+i
                    offsets[n+1] = point.offset+j
                    point = .init(frame: n+1, offset: point.offset)
                    i = j
                    if v+pitch >= end { break }
                }
                if !output.isEmpty && point.frame > target { break }
                guard i > 0, point.offset+i < idx.length else { break }
                point = .init(frame: point.frame, offset: point.offset+i)
            }
        }
        // Physical EOF can precede the declared sample count on a truncated
        // file. Complete the requested slot padding without another source
        // read or a synthetic audio frame.
        if output.isEmpty { output = Data(count: end-a) }
        return .loaded(data: output, contentInformation: .init(contentLength: Int64(length), supportsByteRanges: true, container: .flac))
    }

    static func audioEnd(_ bytes: [UInt8], from start: Int,
                         footer: [UInt8]? = nil, length: Int? = nil) -> Int {
        let tail = footer ?? bytes
        var end = length ?? bytes.count
        var at = tail.count
        if end-start >= 128, tail[(at-128)...].starts(with: "TAG".utf8) {
            at -= 128
            end -= 128
        }
        if end-start >= 32, tail[(at-32)...].starts(with: "APETAGEX".utf8) {
            let size = tail[(at-20)..<(at-16)].reversed().reduce(0) { $0*256 + Int($1) }
            if size >= 32 && size <= end-start {
                end -= size
                if end <= bytes.count, end-start >= 32,
                   bytes[(end-32)...].starts(with: "APETAGEX".utf8) { end -= 32 }
            }
        }
        // A tag signature can be part of the samples. Keep a complete frame, and trim only
        // when the proposed boundary itself ends a frame with a valid checksum.
        guard end < bytes.count, end - start >= 10,
              FLACIndex.crc(bytes[start..<end], width: 16, polynomial: 0x8005) == 0,
              footer != nil || FLACIndex.crc(bytes[start...], width: 16, polynomial: 0x8005) != 0
        else { return bytes.count }
        return end
    }
}
