#if os(iOS)
@preconcurrency import AVFoundation
import Foundation
import UIKit

/// The file is a completed, core-authorized download. Its local name need not carry a suffix.
@MainActor public protocol DulcetWatchDownloads: AnyObject {
    func watchDownload(_ id: DulcetProviderItemID) -> (URL, Int64, DulcetAudioContainer)?
}

@MainActor public protocol DulcetWatchReporting: AnyObject {
    func acceptWatchReport(provider: String, raw: String, source: String, sequence: Int64,
                           began: Int64, heard: Int64, duration: Int64, heart: Int32) async -> Bool
}

struct WatchTransfer {
    let url: URL
    let file: WatchFile

    static func prepare(_ download: (URL, Int64, DulcetAudioContainer), id: UUID, originals: Bool) async throws -> Self {
        let (source, bytes, container) = download
        let suffix: String
        switch container {
        case .mp3: suffix = "mp3"
        case .mp4: suffix = "m4a"
        case .adtsAAC: suffix = "aac"
        case .wav: suffix = "wav"
        case .flac: suffix = "flac"
        default: throw CocoaError(.fileReadUnsupportedScheme)
        }
        let manager = FileManager.default
        let base = URL.cachesDirectory.appending(path: "WatchTransfers", directoryHint: .isDirectory)
        try manager.createDirectory(at: base, withIntermediateDirectories: true)
        let link = base.appending(path: UUID().uuidString + "." + suffix)
        var keep = false
        defer { if !keep { try? manager.removeItem(at: link) } }
        // Pin the exact inode until WatchConnectivity finishes, even if a download is replaced.
        try manager.linkItem(at: source, to: link)
        guard bytes > 0, try link.resourceValues(forKeys: [.fileSizeKey]).fileSize == Int(exactly: bytes)
        else { throw CocoaError(.fileReadCorruptFile) }
        let format = try AVAudioFile(forReading: link).fileFormat.streamDescription.pointee
        guard format.mChannelsPerFrame <= 2 else { throw CocoaError(.fileReadUnsupportedScheme) }
        let lossless = [kAudioFormatAppleLossless, kAudioFormatFLAC, kAudioFormatLinearPCM].contains(format.mFormatID)
        if lossless && !originals && bytes > 10 * 1024 * 1024 {
            let url = base.appending(path: UUID().uuidString + ".m4a")
            do {
                try await encode(link, to: url, channels: Int(format.mChannelsPerFrame))
                guard let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize, size > 0
                else { throw CocoaError(.fileReadCorruptFile) }
                return Self(url: url, file: .init(id: id, bytes: Int64(size), suffix: "m4a"))
            } catch {
                try? manager.removeItem(at: url)
                throw error
            }
        }
        keep = true
        return Self(url: link, file: .init(id: id, bytes: bytes, suffix: suffix))
    }

    private static func encode(_ source: URL, to destination: URL, channels: Int) async throws {
        let asset = AVURLAsset(url: source)
        guard let track = try await asset.loadTracks(withMediaType: .audio).first else { throw CocoaError(.fileReadCorruptFile) }
        let reader = try AVAssetReader(asset: asset)
        let output = AVAssetReaderTrackOutput(track: track, outputSettings: [AVFormatIDKey: kAudioFormatLinearPCM])
        let writer = try AVAssetWriter(outputURL: destination, fileType: .m4a)
        let input = AVAssetWriterInput(mediaType: .audio, outputSettings: [
            AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 48_000,
            AVNumberOfChannelsKey: channels, AVEncoderBitRateKey: 256_000
        ])
        guard reader.canAdd(output), writer.canAdd(input) else { throw CocoaError(.fileWriteUnknown) }
        reader.add(output)
        writer.add(input)
        guard reader.startReading(), writer.startWriting() else { throw CocoaError(.fileWriteUnknown) }
        writer.startSession(atSourceTime: .zero)
        while writer.status == .writing {
            try Task.checkCancellation()
            if !input.isReadyForMoreMediaData {
                try await Task.sleep(for: .milliseconds(10))
                continue
            }
            guard let buffer = output.copyNextSampleBuffer() else { break }
            guard input.append(buffer) else { throw CocoaError(.fileWriteUnknown) }
        }
        guard reader.status == .completed else { throw CocoaError(.fileReadCorruptFile) }
        input.markAsFinished()
        await writer.finishWriting()
        guard writer.status == .completed else { throw CocoaError(.fileWriteUnknown) }
    }
}
#endif
