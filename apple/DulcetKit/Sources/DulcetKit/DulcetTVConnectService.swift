#if os(tvOS)
import SwiftUI

struct DulcetTVConnectService: View {
    @Environment(DulcetPresentationStore.self) private var store

    var body: some View {
        if let services = store.librarySession?.streamingServices {
            TVServices(services: services)
                .id(ObjectIdentifier(services))
                .staysOn()
                .background(Color.dulcetWindow, ignoresSafeAreaEdges: .all)
                .dulcetForeground(.primaryTextOnWindow)
        }
    }
}

private struct TVServices: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dismiss) private var dismiss
    let services: DulcetStreamingServices
    private enum Row: Hashable { case service(String), phone }
    @FocusState private var focused: Row?
    @State private var last: Row?
    @State private var phone = false
    @State private var covers: [DulcetStationFinds.Song] = []

    private func cancel() {
        phone = false
        services.problem = nil
        services.cancel()
    }

    private var cancelButton: some View {
        Button(DulcetStrings.cancel, action: cancel).buttonStyle(DulcetTVActionButtonStyle())
    }

    var body: some View {
        ZStack {
            if phone {
                square(DulcetServicesLink.text(for: store), label: DulcetStrings.streamingSquare) {
                    if let line = DulcetStrings.serviceNames(services.available, most: 3, kinds: services.kinds) {
                        Text(line).font(.headline).dulcetForeground(.secondaryTextOnWindow)
                    }
                    cancelButton
                }
                .task {
                    while !Task.isCancelled {
                        await services.refresh()
                        try? await Task.sleep(for: .seconds(4))
                    }
                }
            } else if let problem = services.problem, case let .service(service) = last {
                VStack(spacing: DulcetSpacing.lg) {
                    heading(service)
                    Text(problem).font(.body).multilineTextAlignment(.center)
                    Button(DulcetStrings.tryAgain) { services.connect(service) }
                        .buttonStyle(DulcetTVActionButtonStyle())
                }
            } else if let service = services.connecting {
                setup(service)
            } else {
                choices
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .onExitCommand {
            if phone || services.connecting != nil || services.problem != nil {
                cancel()
            } else {
                dismiss()
            }
        }
        .task {
            covers = store.serviceHint.songs
            if covers.isEmpty { covers = await services.finds("discovery")?.songs ?? [] }
        }
        .onChange(of: services.arrivals) { _, _ in phone = false; last = nil }
        .onDisappear { services.cancel(); services.problem = nil }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.services.square")
    }

    private var choices: some View {
        let repair = services.connections.first { $0.isOwn && !$0.isWorking }
        let first = repair?.service ?? services.offered.first ?? services.offeredBelow.first
        return columns {
            DulcetServiceHintCovers(songs: Array(covers.prefix(3)), size: 160, overlap: 44)
            Text(DulcetStrings.serviceHintStations).font(.title2.bold()).accessibilityAddTraits(.isHeader)
            Button(DulcetStrings.streamingUsePhone) { last = .phone; phone = true }
                .buttonStyle(DulcetTVActionButtonStyle())
                .focused($focused, equals: .phone)
        } right: {
            ScrollViewReader { list in
                ScrollView {
                    VStack(alignment: .leading, spacing: DulcetSpacing.lg) {
                        Text(DulcetStrings.streamingServices).font(.title2.bold()).accessibilityAddTraits(.isHeader)
                        DulcetTVFormSection {
                            ForEach(services.connections) { connection in
                                if connection.isOwn && !connection.isWorking {
                                    connectRow(connection.service, repair: connection)
                                } else {
                                    serviceLabel(connection.service, detail: connection.detail,
                                                 status: connection.isWorking ? DulcetStrings.lidarrConnected : DulcetStrings.streamingNotWorking)
                                }
                            }
                            ForEach(services.offered, id: \.self) { connectRow($0) }
                        }
                        if !services.offeredBelow.isEmpty {
                            DulcetTVFormSection(title: DulcetStrings.streamingMore) {
                                ForEach(services.offeredBelow, id: \.self) { connectRow($0) }
                            }
                        }
                    }
                    .padding(DulcetTVDetailMetrics.liftRoom)
                }
                .onAppear {
                    if case let .service(service) = last { list.scrollTo(service, anchor: .center) }
                }
            }
            .focusSection()
        }
        .defaultFocus($focused, last ?? first.map(Row.service) ?? .phone, priority: .userInitiated)
        .onChange(of: first) { _, service in
            if last == nil, let service { focused = .service(service) }
        }
        .task { if !services.isOffered { await services.refresh() } }
    }

    private func connectRow(_ service: String, repair: DulcetStreamingConnection? = nil) -> some View {
        let kind = services.kinds[service]
        let isShared = services.connections.contains { $0.service == service }
        return Button {
            last = .service(service)
            services.connect(service)
        } label: {
            serviceLabel(service, detail: repair?.detail ?? (isShared ? DulcetStrings.streamingOwnAccount : kind?.needs), needsApp: kind?.needsApp == true,
                         status: repair == nil ? nil : DulcetStrings.streamingSignInAgain)
        }
        .focused($focused, equals: .service(service))
        .id(service)
    }

    private func serviceLabel(_ service: String, detail: String?, needsApp: Bool = false, status: String?) -> some View {
        HStack(spacing: DulcetSpacing.md) {
            DulcetStreamingServiceIcon(service: service, kind: services.kinds[service])
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                Text(services.name(of: service)).font(.callout).dulcetForeground(.primaryTextOnWindow)
                if needsApp { Text(DulcetStrings.streamingNeedsApp).font(.caption.weight(.semibold)) }
                if let detail { Text(detail).font(.caption).dulcetForeground(.secondaryTextOnWindow) }
            }
            Spacer()
            if let status {
                Text(status).font(.caption.weight(.semibold))
            } else {
                Image(systemName: "chevron.forward").font(.caption).accessibilityHidden(true)
            }
        }
        .padding(.vertical, DulcetSpacing.xs)
    }

    private func heading(_ service: String) -> some View {
        HStack(spacing: DulcetSpacing.md) {
            DulcetStreamingServiceIcon(service: service, kind: services.kinds[service])
            Text(services.name(of: service)).font(.title2.bold()).accessibilityAddTraits(.isHeader)
        }
    }

    @ViewBuilder private func setup(_ service: String) -> some View {
        let step = services.step
        let cookies = step?.fields.contains { $0.cookie != nil } == true
        if let step, let url = step.shortURL, !url.absoluteString.isEmpty {
            let title = (step.personName ?? services.personName).map { DulcetStrings.streamingFor(services.name(of: service), $0) }
            square(url.absoluteString, label: DulcetStrings.streamingScan, title: title, code: step.code, homeOnly: step.homeOnly) {
                if step.kind == .form && !cookies {
                    form(step)
                } else {
                    heading(service)
                    if let text = step.text { Text(text).font(.callout) }
                    cancelButton
                }
            }
        } else if step?.kind == .open || cookies {
            // A camera can't return the cookies of a sign-in page to the television.
            ProgressView().task { phone = true; services.cancel() }
        } else if let step, step.kind == .form {
            form(step)
        } else {
            VStack(spacing: DulcetSpacing.lg) {
                heading(service)
                ProgressView()
                if let words = step?.progress ?? step?.text ?? step?.title { Text(words).font(.body) }
                cancelButton
            }
        }
    }

    private func form(_ step: DulcetStreamingStep) -> some View {
        TVServiceForm(services: services, step: step, name: services.name(of: step.service)).id(step.fields)
    }

    private func columns(@ViewBuilder left: () -> some View, @ViewBuilder right: () -> some View) -> some View {
        HStack(spacing: DulcetSpacing.xxl) {
            VStack(alignment: .leading, spacing: DulcetSpacing.lg) {
                left()
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            right().frame(maxWidth: .infinity)
        }
        .padding(.horizontal, DulcetSpacing.xxl)
    }

    private func square(_ link: String, label: String, title: String? = nil, code: String? = nil, homeOnly: Bool = false,
                        @ViewBuilder left: () -> some View) -> some View {
        columns(left: left) {
            VStack(spacing: DulcetSpacing.sm) {
                if let title { Text(title).font(.headline) }
                ViewThatFits(in: .vertical) {
                    DulcetJoinQR(text: link, side: DulcetMetrics.servicesSquareSize, label: label)
                    DulcetJoinQR(text: link, side: DulcetMetrics.joinSquareSize, label: label)
                }
                Text(phone ? DulcetStrings.streamingUsePhone : DulcetStrings.streamingScan).font(.headline)
                if homeOnly { Text(DulcetStrings.streamingHomeOnly).font(.callout).dulcetForeground(.secondaryTextOnWindow) }
                if let code { Text(code).font(.largeTitle.monospaced().bold()) }
                if phone { Text(DulcetStrings.streamingOnPhone).font(.callout).dulcetForeground(.secondaryTextOnWindow) }
            }
            .multilineTextAlignment(.center)
        }
    }
}

private struct TVServiceForm: View {
    typealias Field = DulcetStreamingStep.Field
    let services: DulcetStreamingServices
    let step: DulcetStreamingStep
    let name: String
    @State private var typed: [String: String] = [:]
    @Namespace private var scope

    private func value(_ field: Field) -> String? {
        typed[field.id] ?? field.value
    }

    /// Settings hardly anybody needs stay as they are; the phone's page has them.
    private var fields: [Field] { step.fields.filter { !$0.isExtra } }

    private var complete: Bool {
        fields.allSatisfy { !$0.isRequired || $0.kind == .note || !(value($0) ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
    }

    private func send() {
        services.answer(step.fields.filter { $0.kind != .note }.compactMap { field in
            guard let text = value(field) else { return nil }
            let answer = field.kind == .text ? text.trimmingCharacters(in: .whitespacesAndNewlines)
                : field.kind == .secret ? text.trimmingCharacters(in: .newlines) : text
            return .init(key: field.id, value: answer, isSwitch: field.kind == .switch)
        })
    }

    var body: some View {
        let first = fields.first { $0.kind != .note }?.id
        DulcetTVFormPage {
            Text(step.title ?? name).font(.title2.bold()).accessibilityAddTraits(.isHeader)
            if let text = step.text { Text(text).font(.callout) }
            if let error = step.error { Text(error).dulcetForeground(.dangerIconOnWindow) }
            ForEach(fields) { field in
                VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                    input(field)
                    if let help = field.help { Text(help).font(.caption).lineLimit(2).dulcetForeground(.secondaryTextOnWindow) }
                    if let error = field.error { Text(error).font(.callout).dulcetForeground(.dangerIconOnWindow) }
                }
                .prefersDefaultFocus(first == field.id, in: scope)
            }
            Button(DulcetStrings.streamingContinue, action: send)
                .buttonStyle(DulcetTVActionButtonStyle())
                .disabled(!complete)
                .prefersDefaultFocus(first == nil, in: scope)
            if services.isSending { ProgressView() }
        }
        .disabled(services.isSending)
        .focusScope(scope)
    }

    @ViewBuilder private func input(_ field: Field) -> some View {
        let label = field.label ?? field.id
        let text = Binding(get: { value(field) ?? "" }, set: { typed[field.id] = $0 })
        switch field.kind {
        case .note:
            Text(label).font(.callout)
        case .switch:
            Toggle(label, isOn: Binding(get: { text.wrappedValue == "true" }, set: { text.wrappedValue = String($0) }))
        case .choice:
            DulcetTVFormSection(title: label) {
                ForEach(field.options, id: \.self) { option in
                    Button { text.wrappedValue = option.value } label: {
                        DulcetTVFormRowLabel(title: option.title, trailing: option.value == text.wrappedValue ? .checkmark : .none)
                    }
                }
            }
        case .secret, .text:
            Text(label).font(.subheadline)
            if field.kind == .secret {
                SecureField(String(), text: text).font(.callout).dulcetTVFieldPlate().accessibilityLabel(label)
            } else {
                DulcetTVTextField(label: label, text: text).autocorrectionDisabled().textInputAutocapitalization(.never)
            }
        }
    }
}

/// The hint on the cover of a television's player. It has no way to close it: it goes with the next song, and rests for the day.
struct DulcetTVServiceHint: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    private var hint: DulcetServiceHint { store.serviceHint }

    var body: some View {
        ZStack {
            if hint.isShown {
                VStack(spacing: DulcetSpacing.md) {
                    HStack(spacing: DulcetSpacing.md) {
                        DulcetServiceHintCovers(songs: Array(hint.songs.prefix(3)), size: 92, overlap: 28)
                        Text(DulcetStrings.serviceHintStation)
                            .font(.callout.weight(.semibold))
                            .dulcetForeground(.primaryTextOnArtworkTint)
                            .fixedSize(horizontal: false, vertical: true)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    Button { hint.connect() } label: {
                        Text(DulcetStrings.serviceHintConnect).frame(maxWidth: .infinity)
                    }
                    .buttonStyle(DulcetTVActionButtonStyle())
                    .accessibilityIdentifier("dulcet.service-hint.connect")
                }
                .padding(DulcetSpacing.md)
                .background {
                    let shape = RoundedRectangle(cornerRadius: DulcetMetrics.serviceHintCornerRadius, style: .continuous)
                    shape.fill(.ultraThinMaterial).overlay { shape.fill(Color.black.opacity(0.6)) }
                }
                .padding(DulcetSpacing.sm)
                .environment(\.colorScheme, .dark)
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("dulcet.service-hint")
            }
        }
        .animation(reduceMotion ? .easeInOut(duration: 0.2) : .snappy, value: hint.isShown)
    }
}
#endif
