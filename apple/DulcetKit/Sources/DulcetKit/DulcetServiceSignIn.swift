#if os(iOS) || os(macOS)
import SwiftUI
import WebKit

/// A service's own sign-in page. It ends by itself once the cookies that [cookies] names are there: they
/// are what the person's server needs. Nothing of the page stays on this device.
struct DulcetServiceSignIn {
    let url: URL
    /// By field: the cookie that holds its value, and whether it can do without.
    let cookies: [String: (name: String, isRequired: Bool)]
    let finished: @MainActor ([String: String]) -> Void

    @MainActor
    final class Coordinator: NSObject, WKUIDelegate, WKHTTPCookieStoreObserver {
        private let page: DulcetServiceSignIn
        private var ending: Task<Void, Never>?
        private var popups: [WKWebView] = []
        private weak var view: WKWebView?

        init(_ page: DulcetServiceSignIn) { self.page = page }

        func makeView() -> WKWebView {
            let configuration = WKWebViewConfiguration()
            configuration.websiteDataStore = .nonPersistent()
            configuration.websiteDataStore.httpCookieStore.add(self)
            configuration.preferences.javaScriptCanOpenWindowsAutomatically = true
            let view = WKWebView(frame: .zero, configuration: configuration)
            view.uiDelegate = self
            self.view = view
            view.load(URLRequest(url: page.url))
            return view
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
            let site = (page.url.host() ?? "").split(separator: ".").suffix(2).joined(separator: ".")
            let all = await store.allCookies().filter { cookie in
                let domain = cookie.domain.hasPrefix(".") ? String(cookie.domain.dropFirst()) : cookie.domain
                return !cookie.value.isEmpty && (domain == site || domain.hasSuffix("." + site))
            }
            return page.cookies.compactMapValues { wanted in all.first { $0.name == wanted.name }.map { $0.value.removingPercentEncoding ?? $0.value } }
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
            return popup
        }

        func webViewDidClose(_ webView: WKWebView) {
            webView.removeFromSuperview()
            popups.removeAll { $0 === webView }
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
