#if os(iOS)
import SwiftUI

struct DulcetWatchMenuItem: View {
    @Environment(DulcetPresentationStore.self) private var store
    let kind: WatchList.Kind
    let raw: String
    let title: String

    var body: some View {
        if let watch = store.watch, watch.installed, store.downloadsEnabled,
           let provider = store.librarySession?.account?.providerInstanceID {
            let chosen = watch.manifest.lists.contains {
                $0.account.provider == provider && $0.kind == kind && $0.raw == raw
            }
            Button(chosen ? DulcetStrings.onWatch : DulcetStrings.downloadToWatch,
                   systemImage: chosen ? "checkmark" : "applewatch") {
                watch.choose(kind, raw: raw, title: title)
            }.disabled(chosen)
        }
    }
}

struct DulcetWatchSettings: View {
    let watch: DulcetWatchCompanion

    var body: some View {
        Form {
            Section {
                Toggle(DulcetStrings.watchOriginals, isOn: Binding(
                    get: { watch.manifest.originals }, set: watch.setOriginals))
            }
            Section {
                if watch.manifest.lists.isEmpty { Text(WatchWords.empty).foregroundStyle(.secondary) }
                ForEach(watch.manifest.lists) { list in
                    let count = list.songs.filter { watch.sizes[$0.id] != nil }.count
                    let size = Set(list.songs.map(\.id)).reduce(Int64.zero) { $0 + (watch.sizes[$1] ?? 0) }
                    VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                        Text(list.title)
                        let label = list.songs.isEmpty ? DulcetStrings.downloading
                            : count == list.songs.count ? WatchWords.ready : WatchWords.progress(count, of: list.songs.count)
                        Text(label + " · " + ByteCountFormatter.string(fromByteCount: size, countStyle: .file))
                            .font(.subheadline).foregroundStyle(.secondary)
                        Button(DulcetStrings.remove, role: .destructive) { watch.remove(list.id) }
                            .buttonStyle(.borderless)
                    }
                }
            }
            if watch.failed || watch.manifest.lists.contains(where: {
                $0.songs.isEmpty || $0.songs.contains { watch.sizes[$0.id] == nil }
            }) {
                Button(DulcetStrings.retryDownload) { watch.retry() }
            }
        }
        .navigationTitle(DulcetStrings.appleWatch)
    }
}
#endif
