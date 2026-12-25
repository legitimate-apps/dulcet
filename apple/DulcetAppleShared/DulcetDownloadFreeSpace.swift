import Foundation

/// What this device can still take for downloads (spec §14.6): the system's own answers, which keep
/// room for the person's other things. The core takes off what is already on its way.
struct DulcetDownloadFreeSpace: Sendable, Equatable {
    /// For songs that load by themselves.
    let automatic: Int64
    /// For songs somebody asked for.
    let requested: Int64
    /// False where the two are worked out from the plain free space.
    let isSystemAnswer: Bool

    /// Without the system's answers, songs that load by themselves leave this much free.
    static let automaticFloor: Int64 = 2 * 1_024 * 1_024 * 1_024

    /// [opportunistic] and [important] are both zero on a volume the system doesn't manage, such as
    /// some external drives, however much is free there; then the plain figure counts.
    init(opportunistic: Int64?, important: Int64?, plain: Int64) {
        if let opportunistic, let important, important > 0 {
            automatic = opportunistic
            requested = important
            isSystemAnswer = true
        } else {
            automatic = max(0, plain - Self.automaticFloor)
            requested = plain
            isSystemAnswer = false
        }
    }

    /// An unreadable volume holds nothing back: the write itself reports a full disk.
    static func read(at url: URL) -> Self {
        #if DEBUG
        let forced = UserDefaults.standard.integer(forKey: "dulcet-debug-free-space-mb")
        if forced > 0 { return Self(opportunistic: nil, important: nil, plain: Int64(forced) * 1_048_576) }
        #endif
        var folder = url
        while !FileManager.default.fileExists(atPath: folder.path), folder.pathComponents.count > 1 {
            folder.deleteLastPathComponent()
        }
        folder.removeAllCachedResourceValues()
        #if os(tvOS)
        let values = try? folder.resourceValues(forKeys: [.volumeAvailableCapacityKey])
        let opportunistic: Int64? = nil, important: Int64? = nil
        #else
        let values = try? folder.resourceValues(forKeys: [.volumeAvailableCapacityKey,
            .volumeAvailableCapacityForOpportunisticUsageKey, .volumeAvailableCapacityForImportantUsageKey])
        let opportunistic = values?.volumeAvailableCapacityForOpportunisticUsage
        let important = values?.volumeAvailableCapacityForImportantUsage
        #endif
        return Self(opportunistic: opportunistic, important: important,
                    plain: values?.volumeAvailableCapacity.map(Int64.init) ?? .max)
    }
}

extension Int64 {
    func addingClamped(_ other: Int64) -> Int64 {
        let (sum, overflow) = addingReportingOverflow(other)
        return overflow ? .max : sum
    }
}
