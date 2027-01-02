#if os(iOS) || os(macOS)
import SwiftUI
import WebKit

/// What the sheet around a sign-in page knows of it: whether it came, and the way back from where a link on it led, its terms for one.
@MainActor
@Observable
final class DulcetServiceSignInBack {
    fileprivate(set) var isPossible = false
    fileprivate(set) var hasFailed = false
    @ObservationIgnored fileprivate var action: () -> Void = {}
    @ObservationIgnored fileprivate var load: () -> Void = {}
    func go() { action() }
    func tryAgain() { hasFailed = false; load() }
}

/// A service's own sign-in page. It ends by itself once the cookies that [cookies] names are there: they
/// are what the person's server needs. Nothing of the page stays on this device.
struct DulcetServiceSignIn {
    let url: URL
    /// By field: the cookie that holds its value, whether it can do without, and whether it wants all of the site's once that one is there.
    let cookies: [String: (name: String, isRequired: Bool, isWhole: Bool)]
    let back: DulcetServiceSignInBack
    let finished: @MainActor ([String: String]) -> Void

    @MainActor
    final class Coordinator: NSObject, WKUIDelegate, WKNavigationDelegate, WKHTTPCookieStoreObserver {
#if os(iOS)
        private static let browser = "Mobile/15E148 Safari/604.1"
#else
        private static let browser = "Safari/605.1.15"
#endif
        private let page: DulcetServiceSignIn
        private var ending: Task<Void, Never>?
        private var covering: Task<Void, Never>?
        private var showing: Task<Void, Never>?
        private var popups: [WKWebView] = []
        private weak var view: WKWebView?
        private var watching: [NSKeyValueObservation] = []

        init(_ page: DulcetServiceSignIn) { self.page = page }

        func makeView() -> WKWebView {
            let configuration = WKWebViewConfiguration()
            configuration.websiteDataStore = .nonPersistent()
            // Google turns away a page that doesn't say which browser shows it.
            configuration.applicationNameForUserAgent = "Version/\(ProcessInfo.processInfo.operatingSystemVersion.majorVersion).0 " + Self.browser
            configuration.websiteDataStore.httpCookieStore.add(self)
            configuration.preferences.javaScriptCanOpenWindowsAutomatically = true
            let view = WKWebView(frame: .zero, configuration: configuration)
            view.uiDelegate = self
            view.navigationDelegate = self
            // Nothing to see before its first page has come, but that it is on its way.
            fade(view, to: 0)
            self.view = view
            watch(view)
            page.back.action = { [weak self] in self?.goBack() }
            page.back.load = { [weak self] in self?.load() }
            load()
            return view
        }

        private func load() { view?.load(URLRequest(url: page.url, timeoutInterval: 30)) }

        private func watch(_ view: WKWebView) {
            watching.append(view.observe(\.canGoBack) { [weak self] _, _ in MainActor.assumeIsolated { self?.placeChanged() } })
            guard view === self.view else { return }
            watching.append(view.observe(\.url) { [weak self] _, _ in MainActor.assumeIsolated { self?.coverHome() } })
        }

        /// From its sign-in page a service goes to its home page, seconds before the cookies are there: that is covered like the
        /// rest. Whoever got there another way, by its logo for one, has the page back after a while.
        private func coverHome() {
            guard ending == nil, covering == nil, let view, let now = view.url, isHome(now), !isHome(page.url) else { return }
            // Not hidden: a page nobody can see may stop before it has set them.
            fade(view, to: 0)
            covering = Task { [weak view] in
                try? await Task.sleep(for: .seconds(8))
                if let view, !Task.isCancelled { fade(view, to: 1) }
            }
        }

        private func fade(_ view: WKWebView, to opacity: CGFloat) {
#if os(macOS)
            view.alphaValue = opacity
#else
            view.alpha = opacity
#endif
        }

        private func isHome(_ url: URL) -> Bool {
            guard let host = url.host(), host == site || host.hasSuffix("." + site) else { return false }
            return ["", "discover", "home", "feed", "stream"].contains(url.path().trimmingCharacters(in: ["/"]))
        }

        private var site: String { (page.url.host() ?? "").split(separator: ".").suffix(2).joined(separator: ".") }

        func webView(_ view: WKWebView, didCommit navigation: WKNavigation!) {
            guard view === self.view, covering == nil, showing == nil else { return }
            // These pages write themselves with a script, and are white until then.
            showing = Task { [weak self, weak view] in
                let start = ContinuousClock.now
                while !Task.isCancelled, let view, ContinuousClock.now - start < .seconds(8) {
                    let words = try? await view.evaluateJavaScript("document.body ? document.body.innerText.trim().length : 0") as? Int
                    if let words, words > 0 { break }
                    try? await Task.sleep(for: .milliseconds(150))
                }
                guard !Task.isCancelled, let self, let view, self.covering == nil else { return }
                self.fade(view, to: 1)
            }
        }

        func webView(_ view: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: any Error) { failed(view, error) }

        func webViewWebContentProcessDidTerminate(_ view: WKWebView) { failed(view, nil) }

        /// Only while there is no page yet: a link that leads nowhere leaves the page where it was.
        private func failed(_ view: WKWebView, _ error: (any Error)?) {
            guard view === self.view, ending == nil, error == nil || view.url == nil || showing == nil else { return }
            if let error = error as? URLError, error.code == .cancelled { return }
            showing?.cancel(); showing = nil
            fade(view, to: 0)
            page.back.hasFailed = true
        }

        private func placeChanged() { page.back.isPossible = !popups.isEmpty || view?.canGoBack == true }

        private func goBack() {
            guard let popup = popups.last else { view?.goBack(); return }
            if popup.canGoBack { popup.goBack() } else { webViewDidClose(popup) }
        }

        func cookiesDidChange(in store: WKHTTPCookieStore) {
            guard ending == nil else { return }
            Task {
                guard ending == nil, isWhole(await values(in: store)) else { return }
                // Signed in: what the service shows next, its home page or an advertisement, is nothing anybody came for.
                view?.isHidden = true
                ending = Task {
                    // The ones it can do without come with the next answer, if at all.
                    try? await Task.sleep(for: .seconds(1.5))
                    let found = await values(in: store)
                    guard !Task.isCancelled, isWhole(found) else { ending = nil; view?.isHidden = false; return }
                    store.remove(self)
                    page.finished(found)
                }
            }
        }

        private func isWhole(_ found: [String: String]) -> Bool { page.cookies.allSatisfy { !$0.value.isRequired || found[$0.key] != nil } }

        private func values(in store: WKHTTPCookieStore) async -> [String: String] {
            let site = site
            let all = await store.allCookies().filter { cookie in
                let domain = cookie.domain.hasPrefix(".") ? String(cookie.domain.dropFirst()) : cookie.domain
                return !cookie.value.isEmpty && (domain == site || domain.hasSuffix("." + site))
            }
            return page.cookies.compactMapValues { wanted in
                all.first { $0.name == wanted.name }.map { cookie in
                    wanted.isWhole ? all.map { "\($0.name)=\($0.value)" }.joined(separator: "; ") : cookie.value.removingPercentEncoding ?? cookie.value
                }
            }
        }

        // Signing in with Apple or another account opens a window of its own.
        func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration, for action: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
            let popup = WKWebView(frame: webView.bounds, configuration: configuration)
            popup.uiDelegate = self
#if os(macOS)
            popup.autoresizingMask = [.width, .height]
#else
            popup.autoresizingMask = [.flexibleWidth, .flexibleHeight]
#endif
            webView.addSubview(popup)
            popups.append(popup)
            watch(popup)
            placeChanged()
            return popup
        }

        func webViewDidClose(_ webView: WKWebView) {
            webView.removeFromSuperview()
            popups.removeAll { $0 === webView }
            placeChanged()
        }
    }

    @MainActor func makeCoordinator() -> Coordinator { Coordinator(self) }
}

#if os(macOS)
extension DulcetServiceSignIn: NSViewRepresentable {
    func makeNSView(context: Context) -> WKWebView { context.coordinator.makeView() }
    func updateNSView(_ view: WKWebView, context: Context) {}
}
#else
extension DulcetServiceSignIn: UIViewRepresentable {
    func makeUIView(context: Context) -> WKWebView { context.coordinator.makeView() }
    func updateUIView(_ view: WKWebView, context: Context) {}
}
#endif
#endif
