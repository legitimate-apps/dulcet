#if os(iOS) || os(macOS) || os(tvOS)
import SwiftUI
#if os(iOS)
import SafariServices
#endif

#if !os(tvOS)
/// Account > Streaming Services: what Radio plays new songs from.
struct DulcetStreamingServicesPage: View {
    @Bindable var services: DulcetStreamingServices
    /// Opened over the player, with nothing to go back to.
    var isSheet = false
    @Environment(\.openURL) private var openURL
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    /// Asked about before it goes: the menu opens where Connect stood a moment ago.
    @State private var leaving: DulcetStreamingConnection?

    @State private var query = ""

    private var searchable: Bool { services.connections.count + services.offered.count + services.offeredBelow.count > 8 }

    private var list: some View {
        let text = searchable ? query.trimmingCharacters(in: .whitespacesAndNewlines) : ""
        let matches = { (id: String) in text.isEmpty || services.name(of: id).localizedStandardContains(text) }
        let connections = services.connections.filter { matches($0.service) }
        let isOpen = { (id: String) in matches(id) && !services.connections.contains { $0.isOwn && $0.service == id } }
        let offers = services.offered.filter(isOpen)
        let more = services.offeredBelow.filter(isOpen)
        return Form {
            if !connections.isEmpty {
                Section {
                    ForEach(connections) { connected($0) }
                        .onMove { services.move(from: $0, to: $1) }
                        .moveDisabled(!text.isEmpty || connections.count < 2)
                }
            }
            if !offers.isEmpty {
                Section { ForEach(offers, id: \.self) { offered($0) } }
            }
            if !more.isEmpty {
                Section(DulcetStrings.streamingMore) { ForEach(more, id: \.self) { offered($0) } }
            }
            if !text.isEmpty, connections.isEmpty, offers.isEmpty, more.isEmpty {
                ContentUnavailableView.search(text: text)
            }
        }
        .formStyle(.grouped)
    }

    var body: some View {
        Group {
            if searchable { list.searchable(text: $query, prompt: Text(DulcetStrings.searchPrompt)) }
            else { list }
        }
#if os(macOS)
        // A sheet writes its own title over the list.
        .dulcetNavigationTitle(isSheet ? "" : DulcetStrings.streamingServices)
#else
        .dulcetNavigationTitle(DulcetStrings.streamingServices)
#endif
        .accessibilityIdentifier("dulcet.settings.streaming")
        .modifier(DulcetAccountSheetClose(pushed: !isSheet))
        .task { await services.refresh() }
        .refreshable { await services.refresh() }
        .sheet(item: Binding(get: { services.step }, set: { if $0 == nil, services.step != nil { services.cancel() } })) { _ in
            DulcetStreamingStepSheet(services: services)
        }
        .alert(DulcetStrings.streamingNotConnected, isPresented: Binding(get: { services.problem != nil }, set: { if !$0 { services.problem = nil } })) {
            Button(DulcetStrings.close, role: .cancel) {}
        } message: { if let problem = services.problem { Text(problem) } }
        .alert(
            DulcetStrings.streamingDisconnectAsk(leaving.map { services.name(of: $0.service) } ?? DulcetStrings.streamingServices),
            isPresented: Binding(get: { leaving != nil }, set: { if !$0 { leaving = nil } }), presenting: leaving
        ) { connection in
            Button(DulcetStrings.streamingDisconnect, role: .destructive) { Task { await services.disconnect(connection) } }
            Button(DulcetStrings.cancel, role: .cancel) {}
        }
    }

    @ViewBuilder
    private func row(_ service: String, account: String? = nil, @ViewBuilder trailing: () -> some View) -> some View {
        let kind = services.kinds[service]
        let words = VStack(alignment: .leading, spacing: 0) {
            Text(services.name(of: service)).dulcetForeground(.primaryTextOnWindow)
            if let account { Text(account).font(.subheadline).dulcetForeground(.secondaryTextOnWindow) }
        }
        if dynamicTypeSize >= .xxxLarge {
            // Large text: the name has the whole width, and what can be done stands under it.
            VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                HStack(spacing: DulcetSpacing.md) {
                    DulcetStreamingServiceIcon(service: service, kind: kind)
                    words
                }
                trailing()
            }
        } else {
            HStack(spacing: DulcetSpacing.md) {
                DulcetStreamingServiceIcon(service: service, kind: kind)
                // A spacer beside it would take half the room.
                words.frame(maxWidth: .infinity, alignment: .leading)
                trailing().fixedSize()
            }
        }
    }

    private func connected(_ connection: DulcetStreamingConnection) -> some View {
        let needsOwner = !connection.isOwn && !connection.isWorking
        return row(connection.service, account: connection.detail) {
            if needsOwner {
                Text(DulcetStrings.streamingNotWorking).dulcetForeground(.dangerIconOnWindow)
            } else if !connection.isOwn {
                isConnected
            } else if connection.isWorking {
                Menu { disconnect(connection) } label: {
                    HStack(spacing: DulcetSpacing.xs) {
                        isConnected
                        Image(systemName: "chevron.up.chevron.down").imageScale(.small).dulcetForeground(.secondaryTextOnWindow)
                    }
                }
                .buttonStyle(.plain).menuIndicator(.hidden).fixedSize()
            } else {
                Button(DulcetStrings.streamingSignInAgain) { services.connect(connection.service) }
                    .buttonStyle(.bordered).buttonBorderShape(.capsule)
            }
        }
        .contentShape(.rect)
        .contextMenu { if connection.isOwn { disconnect(connection) } }
        .swipeActions(edge: .trailing, allowsFullSwipe: false) { if connection.isOwn { disconnect(connection) } }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("dulcet.streaming.connected.\(connection.service)")
    }

    private var isConnected: some View {
        Label {
            Text(DulcetStrings.lidarrConnected).dulcetForeground(.secondaryTextOnWindow)
        } icon: {
            Image(systemName: "checkmark").dulcetForeground(.onlineIconOnWindow)
        }
        .labelStyle(.titleAndIcon)
    }

    private func disconnect(_ connection: DulcetStreamingConnection) -> some View {
        Button(DulcetStrings.streamingDisconnect, systemImage: "xmark.circle", role: .destructive) { leaving = connection }
    }

    /// What the service asks of a person, and whether anybody has heard it play here.
    private func needs(_ service: String) -> String? {
        // It stands above already, shared by somebody else.
        if services.connections.contains(where: { $0.service == service }) { return DulcetStrings.streamingOwnAccount }
        guard let kind = services.kinds[service] else { return nil }
        let words = [kind.needs, kind.isTried ? nil : DulcetStrings.streamingUntested].compactMap { $0 }
        return words.isEmpty ? nil : words.joined(separator: "\u{00A0}· ")
    }

    private func offered(_ service: String) -> some View {
        row(service, account: needs(service)) {
            if services.connecting == service {
                ProgressView().controlSize(.small)
            } else {
                Button(DulcetStrings.connect) { services.connect(service) }
                    .fontWeight(.semibold)
                    .buttonStyle(.bordered).buttonBorderShape(.capsule)
                    .disabled(services.connecting != nil)
                    .accessibilityLabel(DulcetStrings.streamingConnect(services.name(of: service)))
                    .accessibilityIdentifier("dulcet.streaming.connect.\(service)")
            }
        }
    }
}
#endif

struct DulcetStreamingServiceIcon: View {
    let service: String
    var kind: DulcetStreamingKind?
    var isLarge = false
    @Environment(DulcetPresentationStore.self) private var store
    @State private var symbol: Image?
    @State private var requested: DulcetArtworkReference?
    private var reference: DulcetArtworkReference? {
        guard let id = kind?.symbolID, !id.isEmpty, let server = store.librarySession?.account?.providerInstanceID else { return nil }
        return DulcetArtworkReference(serverID: server, artworkKey: id)
    }
    @ScaledMetric(relativeTo: .body) private var size: CGFloat = 32 // design-token: allow the size of an app icon in Settings

    var body: some View {
#if os(tvOS)
        let size = DulcetMetrics.rowArtworkSize
#else
        let size = isLarge ? size * 2 : size
#endif
        RoundedRectangle(cornerRadius: size * 0.22, style: .continuous)
            .fill(color)
            .frame(width: size, height: size)
            .overlay {
                Group {
                    if let symbol, requested == reference {
                        symbol.resizable().scaledToFit().padding(size * 0.2)
                    } else {
                        Text((kind?.name ?? DulcetStreamedSong.name(of: service)).prefix(1)).font(.system(size: size * 0.5, weight: .semibold))
                    }
                }
                .foregroundStyle(.white) // dulcet-contrast-waiver: decorative-artwork-overlay
            }
            .task(id: reference) { load() }
            .accessibilityHidden(true)
    }

    private func load() {
        requested = reference
#if os(macOS)
        let own = Bundle.module.image(forResource: "service-\(service)") != nil
#else
        let own = UIImage(named: "service-\(service)", in: .module, with: nil) != nil
#endif
        symbol = own ? Image("service-\(service)", bundle: .module).renderingMode(.template) : nil
        guard let reference else { return }
        store.loadArtwork(reference, sizeBucket: .pixels96) { outcome in
            guard requested == reference, let picture = store.cachedArtwork(reference, loadedAs: outcome, requested: .pixels96) else { return }
            symbol = Image(decorative: picture, scale: 1).renderingMode(.template)
        }
    }

    // The services' own colours.
    private var color: Color {
        if let (red, green, blue) = kind?.rgb { return Color(red: red, green: green, blue: blue) }
        return switch service {
        case "apple_music": Color(red: 0.98, green: 0.18, blue: 0.29)
        case "spotify": Color(red: 0.12, green: 0.84, blue: 0.38)
        case "ytmusic": Color(red: 1, green: 0, blue: 0)
        case "deezer": Color(red: 0.64, green: 0.22, blue: 1)
        case "soundcloud": Color(red: 1, green: 0.33, blue: 0)
        default: .black
        }
    }
}
#if !os(tvOS)

/// What a service asks before it is connected: a form, its page, or a moment's wait.
private struct DulcetStreamingStepSheet: View {
    @Bindable var services: DulcetStreamingServices
    @State private var typed: [String: String] = [:]
    /// The service's page shown over this one.
    private struct Page: Identifiable { let id: URL }
    @State private var opened: Page?
    @State private var back = DulcetServiceSignInBack()
    @FocusState private var focused: String?
    @Environment(\.openURL) private var openURL

    var body: some View {
        NavigationStack {
            Group {
                switch services.step?.kind {
                case .form where services.step?.isSignIn == true: signIn
                case .form: form
                case .open: page
                default:
                    ProgressView { if let progress = services.step?.progress { Text(progress).font(.body).multilineTextAlignment(.center).padding(.top, DulcetSpacing.md) } }
                        .padding(.horizontal, DulcetSpacing.xl).frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }
            .dulcetNavigationTitle(services.name(of: services.step?.service ?? ""))
            .toolbarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(DulcetStrings.cancel) { services.cancel() } }
                if services.step?.isSignIn == true, !services.isSending, back.isPossible {
                    ToolbarItem(placement: .primaryAction) {
                        Button(DulcetStrings.menuBack, systemImage: "chevron.backward") { back.go() }.accessibilityIdentifier("dulcet.streaming.back")
                    }
                }
                if services.step?.kind == .form, services.step?.isSignIn != true {
                    ToolbarItem(placement: .confirmationAction) {
                        if services.isSending { ProgressView().controlSize(.small) } else {
                            Button(asksNothing ? DulcetStrings.streamingContinue : DulcetStrings.connect, action: send).disabled(!isComplete).accessibilityIdentifier("dulcet.streaming.send")
                        }
                    }
                }
            }
        }
#if os(macOS)
        // A service shows a Mac its page for a desktop, SoundCloud's at least 1040 wide.
        .frame(width: services.step?.isSignIn == true ? 1060 : 460, height: services.step?.isSignIn == true ? 700 : macHeight) // design-token: allow a Mac sheet has a size of its own
#endif
        .interactiveDismissDisabled(!typed.isEmpty)
        .onChange(of: services.step?.url, initial: true) { _, url in if services.step?.kind == .open { show(url) } }
        .onChange(of: services.step?.fields) { typed = [:] }
#if os(iOS)
        .sheet(item: $opened) { DulcetWebPage(url: $0.id).ignoresSafeArea() }
#endif
    }

#if os(macOS)
    /// As tall as what is asked, up to the height where the form scrolls.
    private var macHeight: CGFloat {
        guard let step = services.step, step.kind == .form, !asksNothing else { return 420 }
        let rows = step.fields.filter { !$0.isExtra }.reduce(CGFloat(0)) { sum, field in
            sum + 36 + (field.help == nil ? 0 : 32) + (field.error == nil ? 0 : 20) + (field.link == nil ? 0 : 24)
        }
        let words = [step.text, step.error].compactMap(\.self).reduce(CGFloat(0)) { $0 + 18 * CGFloat(1 + $1.count / 55) }
        return min(420, 134 + rows + words + (step.fields.contains(where: \.isExtra) ? 56 : 0))
    }

#endif
    private func show(_ url: URL?) {
#if os(iOS)
        opened = url.map(Page.init)
#else
        if let url { openURL(url) }
#endif
    }

    private var page: some View {
        VStack(spacing: DulcetSpacing.lg) {
            if let service = services.step?.service {
                DulcetStreamingServiceIcon(service: service, kind: services.kinds[service], isLarge: true)
            }
            if let code = services.step?.code {
                Text(code).font(.largeTitle.monospaced().weight(.semibold)).dulcetSelectableText()
            } else if let title = services.step?.title {
                Text(title).font(.title2.weight(.semibold)).multilineTextAlignment(.center)
            }
            if let text = services.step?.text {
                Text(text).multilineTextAlignment(.center).dulcetForeground(.secondaryTextOnWindow)
            }
            Button(DulcetStrings.signIn) { show(services.step?.url) }
                .buttonStyle(.dulcetProminent).buttonBorderShape(.capsule).controlSize(.large)
        }
        .padding(.horizontal, DulcetSpacing.xl)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    /// The service's page itself. What was wrong with the last answer stands above it.
    @ViewBuilder
    private var signIn: some View {
        if let step = services.step, let url = step.url {
            VStack(spacing: 0) {
                if let error = step.error ?? step.fields.lazy.compactMap(\.error).first {
                    Text(error).font(.footnote).dulcetForeground(.dangerIconOnWindow).padding(DulcetSpacing.md)
                }
                if services.isSending {
                    ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
                } else {
                    DulcetServiceSignIn(url: url, cookies: Dictionary(uniqueKeysWithValues: step.fields.compactMap { field in field.cookie.map { (field.id, (name: $0, isRequired: field.isRequired, isWhole: field.isWhole)) } }), back: back) { found in
                        services.answer(found.map { .init(key: $0.key, value: $0.value, isSwitch: false) })
                    }
                    .ignoresSafeArea(edges: .bottom)
                    // Seen until the page is there, and again once it is done.
                    .background { if !back.hasFailed { ProgressView() } }
                    .overlay {
                        if back.hasFailed {
                            ContentUnavailableView {
                                Label(DulcetStrings.serverUnreachableTitle(services.name(of: step.service)), systemImage: "wifi.exclamationmark")
                            } actions: {
                                Button(DulcetStrings.tryAgain) { back.tryAgain() }.buttonStyle(.bordered).buttonBorderShape(.capsule)
                            }
                        }
                    }
                }
            }
        }
    }

    private var form: some View {
        let fields = services.step?.fields ?? []
        let options = fields.filter(\.isExtra)
        return Form {
            if asksNothing, let text = services.step?.text {
                Section { Text(text) } header: { if let title = services.step?.title { Text(title).textCase(nil) } }
            }
            Section {
                ForEach(fields.filter { !$0.isExtra }) { field($0) }
            } header: {
                if !asksNothing, let title = services.step?.title { Text(title).textCase(nil) }
            } footer: {
                VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                    if let error = services.step?.error { Text(error).dulcetForeground(.dangerIconOnWindow) }
                    if !asksNothing, let text = services.step?.text { Text(text) }
                }
            }
            if !options.isEmpty {
                Section {
                    DisclosureGroup(DulcetStrings.streamingMoreOptions) {
                        ForEach(options) { field($0) }
                    }
                    .id(fields)
                }
            }
        }
        .formStyle(.grouped)
        .disabled(services.isSending)
        .onSubmit { if let next = typedFields.drop(while: { $0.id != focused }).dropFirst().first { focused = next.id } else if isComplete { send() } }
        .task(id: fields) { focused = typedFields.first?.id }
    }

    private var typedFields: [DulcetStreamingStep.Field] { (services.step?.fields ?? []).filter { !$0.isExtra && ($0.kind == .text || $0.kind == .secret) } }

    @ViewBuilder
    private func field(_ field: DulcetStreamingStep.Field) -> some View {
        let value = Binding(get: { typed[field.id] ?? field.value ?? "" }, set: { typed[field.id] = $0 })
        VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
            switch field.kind {
            case .note: if let label = field.label { Text(label).font(.footnote).dulcetForeground(.secondaryTextOnWindow) }
            case .switch: Toggle(field.label ?? field.id, isOn: Binding(get: { value.wrappedValue == "true" }, set: { value.wrappedValue = $0 ? "true" : "false" }))
            case .choice:
                Picker(field.label ?? field.id, selection: value) { ForEach(field.options, id: \.self) { Text($0.title).tag($0.value) } }
            case .secret:
                SecureField(field.label ?? field.id, text: value)
                    .textContentType(.password).focused($focused, equals: field.id).submitLabel(typedFields.last == field ? .go : .next)
            case .text:
                TextField(field.label ?? field.id, text: value).autocorrectionDisabled()
                    .textContentType(field.id == "username" ? .username : nil).focused($focused, equals: field.id).submitLabel(typedFields.last == field ? .go : .next)
#if os(iOS)
                    .textInputAutocapitalization(.never).keyboardType(field.id == "username" ? .emailAddress : .default)
#endif
            }
            if let help = field.help, !help.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                Text(help).font(.footnote).dulcetForeground(.secondaryTextOnWindow).lineLimit(2)
            }
            if let error = field.error { Text(error).font(.footnote).dulcetForeground(.dangerIconOnWindow) }
            if let link = field.link { Button(field.linkTitle ?? DulcetStrings.streamingHelp) { show(link) }.buttonStyle(.borderless).font(field.linkTitle == nil ? .footnote : .body) }
        }
        .accessibilityIdentifier("dulcet.streaming.field.\(field.id)")
    }

    /// A page to read and agree to.
    private var asksNothing: Bool { services.step?.fields.allSatisfy { $0.kind == .note } == true }

    private var isComplete: Bool {
        (services.step?.fields ?? []).allSatisfy { !$0.isRequired || $0.kind == .note || !(typed[$0.id] ?? $0.value ?? "").trimmingCharacters(in: .whitespaces).isEmpty }
    }

    private func send() {
        services.answer((services.step?.fields ?? []).filter { $0.kind != .note }.compactMap { field in
            (typed[field.id] ?? field.value).map { .init(key: field.id, value: field.kind == .text ? $0.trimmingCharacters(in: .whitespacesAndNewlines) : field.kind == .secret ? $0.trimmingCharacters(in: .newlines) : $0, isSwitch: field.kind == .switch) }
        })
    }
}

#if os(iOS)

private struct DulcetWebPage: UIViewControllerRepresentable {
    let url: URL
    func makeUIViewController(context: Context) -> SFSafariViewController { SFSafariViewController(url: url) }
    func updateUIViewController(_ controller: SFSafariViewController, context: Context) {}
}
#endif
#endif
#endif
