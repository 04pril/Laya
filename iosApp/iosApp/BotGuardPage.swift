import LayaKit
import WebKit

/// The hidden page BotGuard runs in for web PoTokens (#45): IosPoTokenMinter drives it, this only hosts it. Never
/// shown, nothing stored: a non-persistent data store, and the page's calls passed on as string arrays.
final class BotGuardPage: NSObject, IosBotGuardPage {
    private var webView: WKWebView?
    private var onMessage: (([String]) -> Void)?

    func load(html: String, onMessage: @escaping ([String]) -> Void) {
        self.onMessage = onMessage
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .nonPersistent()
        configuration.userContentController.add(MessageRelay(self), name: "layaBotGuard")
        let view = WKWebView(frame: CGRect(x: 0, y: 0, width: 1, height: 1), configuration: configuration)
        view.customUserAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.3"
        webView = view
        view.loadHTMLString(html, baseURL: URL(string: "https://www.youtube.com"))
    }

    func evaluate(script: String) {
        webView?.evaluateJavaScript(script, completionHandler: nil)
    }

    func close() {
        webView?.configuration.userContentController.removeScriptMessageHandler(forName: "layaBotGuard")
        webView?.stopLoading()
        webView = nil
        onMessage = nil
    }

    fileprivate func receive(_ body: Any) {
        guard let args = body as? [Any] else { return }
        onMessage?(args.map { "\($0)" })
    }

    /// WKUserContentController keeps its handlers strongly: this weak hop lets the page go when it is closed.
    private final class MessageRelay: NSObject, WKScriptMessageHandler {
        weak var page: BotGuardPage?
        init(_ page: BotGuardPage) { self.page = page }
        func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
            page?.receive(message.body)
        }
    }
}
