import SwiftUI
import WatchKit

@main
struct DulcetWatchApp: App {
    @StateObject private var sync = WatchSync.shared
    @StateObject private var player = WatchPlayer.shared
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            Downloads()
                .environmentObject(sync)
                .environmentObject(player)
                .onChange(of: phase) { _, phase in
                    if phase == .active { sync.refresh() } else { sync.save() }
                }
        }
        .backgroundTask(.watchConnectivity) { await WatchSync.shared.finishBackgroundDelivery() }
    }
}

private struct Downloads: View {
    @EnvironmentObject var sync: WatchSync
    @EnvironmentObject var player: WatchPlayer

    var body: some View {
        NavigationStack {
            List {
                if let queue = sync.library.queue {
                    Button {
                        player.resume()
                        player.showControls = true
                    } label: {
                        Label(queue.current.title, systemImage: "play.fill")
                    }
                    .accessibilityHint(WatchWords.resume)
                }
                ForEach(sync.library.manifest.lists) { list in
                    NavigationLink {
                        Songs(id: list.id)
                    } label: {
                        HStack {
                            if let id = sync.library.playable(list).first?.id,
                               let image = UIImage(contentsOfFile: sync.cover(id).path) {
                                Image(uiImage: image).resizable().scaledToFit().containerRelativeFrame(.horizontal) { length, _ in length / 4 }
                            } else { Image(systemName: "music.note.list") }
                            VStack(alignment: .leading) {
                                Text(list.title)
                                let count = list.count(in: sync.library.files)
                                Text(!list.resolved ? WatchWords.downloading : count == list.songs.count
                                     ? WatchWords.ready + " · " + WatchWords.songs(count)
                                     : WatchWords.progress(count, of: list.songs.count))
                                    .font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
                if sync.failed { Button(WatchWords.retry) { sync.refresh() } }
            }
            .overlay {
                if sync.library.manifest.lists.isEmpty && sync.library.queue == nil && !sync.failed {
                    ContentUnavailableView(WatchWords.empty, systemImage: "arrow.down.circle")
                }
            }
            .navigationTitle(WatchWords.downloads)
            .sheet(isPresented: $player.showControls) {
                if let queue = sync.library.queue {
                    VStack {
                        NowPlayingView()
                        Button(queue.current.heart ? WatchWords.unfavorite : WatchWords.favorite,
                               systemImage: queue.current.heart ? "heart.fill" : "heart") { player.heart() }
                            .labelStyle(.iconOnly)
                        if player.failed { Button(WatchWords.retry) { player.resume() } }
                    }
                }
            }
            .onChange(of: sync.library.queue == nil) { _, ended in if ended { player.showControls = false } }
        }
    }
}

private struct Songs: View {
    @EnvironmentObject var sync: WatchSync
    @EnvironmentObject var player: WatchPlayer
    let id: UUID

    var body: some View {
        if let list = sync.library.manifest.lists.first(where: { $0.id == id }) {
            let songs = sync.library.playable(list)
            List {
                if sync.library.queue?.listID == id {
                    Button(WatchWords.resume, systemImage: "play.circle") { player.resume(); player.showControls = true }
                }
                Group {
                    Button(WatchWords.shuffle, systemImage: "shuffle") { player.start(list, shuffled: true); player.showControls = true }
                    Button(WatchWords.play, systemImage: "play.fill") { player.start(list); player.showControls = true }
                }.disabled(songs.isEmpty)
                if !list.resolved || list.count(in: sync.library.files) < list.songs.count {
                    Button(WatchWords.retry) { sync.refresh() }
                }
                ForEach(songs.indices, id: \.self) { index in
                    Button {
                        player.start(list, at: index)
                        player.showControls = true
                    } label: {
                        VStack(alignment: .leading) {
                            Text(songs[index].title)
                            Text(songs[index].artist).font(.caption).foregroundStyle(.secondary)
                        }
                    }
                }
            }.navigationTitle(list.title)
        }
    }
}
