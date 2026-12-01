import AVFoundation
import LayaKit
import UIKit
import WebKit

/// Proxy UI stays native; the same transport core configures Ktor's NSURLSessions and downloads.
final class CustomizationNative: NSObject, IosCustomizationNative {
    private let launchProxySettings = UserDefaults.standard.dictionary(forKey: "LayaWireGuard") ?? [:]
    private var symbolPNGs: [String: String] = [:]

    func outputSymbol() -> String {
        let name = AVAudioSession.sharedInstance().currentRoute.outputs.first?.portName.lowercased() ?? ""
        var symbol = "headphones"
        if name.contains("airpods") || name.contains("에어팟") {
            if name.contains("max") || name.contains("맥스") { symbol = "airpods.max" }
            else if name.contains("pro") || name.contains("프로") { symbol = "airpods.pro" }
            else if name.contains("4") { symbol = "airpods.gen4" }
            else if name.contains("3") { symbol = "airpods.gen3" }
            else { symbol = "airpods" }
        }
        return UIImage(systemName: symbol) == nil ? "headphones" : symbol
    }
    func outputSymbolPng() -> String? {
        let symbol = outputSymbol()
        if let cached = symbolPNGs[symbol] { return cached }
        let configuration = UIImage.SymbolConfiguration(pointSize: 26, weight: .medium)
        guard let glyph = UIImage(systemName: symbol, withConfiguration: configuration)?
            .withTintColor(.white, renderingMode: .alwaysOriginal) else { return nil }
        let format = UIGraphicsImageRendererFormat()
        format.scale = 3
        format.opaque = false
        let image = UIGraphicsImageRenderer(size: glyph.size, format: format).image { _ in
            glyph.draw(at: .zero)
        }
        guard let encoded = image.pngData()?.base64EncodedString() else { return nil }
        symbolPNGs[symbol] = encoded
        return encoded
    }

    func proxyConfiguredReady() -> Bool { YTMUWGSettingEnabled() && proxyReady() }
    func savedProxyMode() -> IosAppProxyMode {
        guard YTMUWGSettingEnabled() else { return .off }
        return YTMUWGSettingCatalogOnly() ? .listsonly : .alltraffic
    }

    func proxyRoutingDiagnostics() -> String {
        let stored = YTMUWGSettingEnabled() ? (YTMUWGSettingCatalogOnly() ? "lists-only" : "all") : "off"
        let effective = YTMUWGActiveThisLaunch() ? (YTMUWGCatalogOnlyThisLaunch() ? "lists-only" : "all") : "off"
        let state = YTMUWGStateDescription(YTMUWGCurrentState())
        return "App proxy: saved=\(stored) launch=\(effective) state=\(state)"
    }
    func regularYouTubeLibraryDirect() -> Bool {
        !YTMUWGActiveThisLaunch() || YTMUWGCatalogOnlyThisLaunch()
    }

    func nowPlayingDiagnostics() -> String { LayaNowPlayingDiagnostics() }

    private func proxySettingsMatchLaunch() -> Bool {
        let enabled = YTMUWGSettingEnabled()
        guard enabled == YTMUWGActiveThisLaunch() else { return false }
        if !enabled { return true }
        guard YTMUWGSettingCatalogOnly() == YTMUWGCatalogOnlyThisLaunch() else { return false }
        let connectionKeys: (String) -> Bool = { $0 != "enabled" && $0 != "catalogOnly" }
        let current = (UserDefaults.standard.dictionary(forKey: "LayaWireGuard") ?? [:]).filter { connectionKeys($0.key) }
        return NSDictionary(dictionary: current).isEqual(to: launchProxySettings.filter { connectionKeys($0.key) })
    }

    func proxyReady() -> Bool {
        guard proxySettingsMatchLaunch() else { return false }
        if !YTMUWGSettingEnabled() { return true }
        let state = YTMUWGCurrentState()
        return state.rawValue == 4 || state.rawValue == 6
    }
    func setYouTubeProxyMode(mode: IosAppProxyMode) -> IosCatalogProxyChange {
        let enabled = mode != .off
        let savedConnection = YTMUWGSettingKind() == YTMUWGKindWireGuard
            ? YTMUWGHasProfile()
            : !(YTMUWGSettingExternalProxy()["host"] as? String ?? "").isEmpty
        let needsSetup = enabled && (!YTMUWGIsSupportedOS() || !savedConnection)
        // Off keeps the saved scope as it was, so turning the proxy back on returns to it.
        YTMUWGSetCatalogProxyMode(enabled && !needsSetup, enabled ? mode == .listsonly : YTMUWGSettingCatalogOnly())
        if needsSetup { return .needssetup }
        return proxySettingsMatchLaunch() ? .unchanged : .restartrequired
    }
    func proxyRestartPending() -> Bool { !proxySettingsMatchLaunch() }
    func quitApp() { exit(0) }
    func showProxy() {
        DispatchQueue.main.async {
            let controller = YTMUWGSettingsController()
            // Opened like one of the app's own pages: full screen, a back arrow at the top left and a large title,
            // over the same black page, instead of a sheet with a Done check.
            controller.navigationItem.largeTitleDisplayMode = .always
            controller.navigationItem.leftBarButtonItem = UIBarButtonItem(
                image: UIImage(systemName: "arrow.left"),
                primaryAction: UIAction { [weak controller] _ in
                    controller?.dismiss(animated: true) {
                        NotificationCenter.default.post(name: Notification.Name("LayaProxySettingsClosed"), object: nil)
                    }
                })
            let navigation = UINavigationController(rootViewController: controller)
            navigation.modalPresentationStyle = .fullScreen
            navigation.navigationBar.prefersLargeTitles = true
            navigation.navigationBar.tintColor = .label
            let bar = UINavigationBarAppearance()
            bar.configureWithOpaqueBackground()
            bar.backgroundColor = UIColor { $0.userInterfaceStyle == .dark ? .black : .white }
            bar.shadowColor = .clear
            bar.largeTitleTextAttributes = [.font: UIFont.systemFont(ofSize: 34, weight: .heavy), .foregroundColor: UIColor.label]
            bar.titleTextAttributes = [.font: UIFont.systemFont(ofSize: 17, weight: .semibold), .foregroundColor: UIColor.label]
            navigation.navigationBar.standardAppearance = bar
            navigation.navigationBar.scrollEdgeAppearance = bar
            var presenter = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
                .flatMap(\.windows).first(where: \.isKeyWindow)?.rootViewController
            while let next = presenter?.presentedViewController { presenter = next }
            presenter?.present(navigation, animated: true)
        }
    }

    func configureBrowser(store: WKWebsiteDataStore) -> Bool { YTMUWGConfigureBrowserDataStore(store) }

    func applyLanguage(language: String) {
        guard ["ko", "en"].contains(language) else { return }
        UserDefaults.standard.set(language, forKey: "app_language_override")
        UserDefaults.standard.set([language], forKey: "AppleLanguages")
    }

    func setCarScreenOn(enabled: Bool) {
        CarScreenAwake.shared.enabled = enabled
        CarScreenAwake.shared.update()
    }
}

/// Car audio routes and a connected car screen cover CarPlay without a CarPlay browsing scene.
final class CarScreenAwake {
    static let shared = CarScreenAwake()
    var enabled = false
    private var observers: [NSObjectProtocol] = []
    private init() {
        for name in [AVAudioSession.routeChangeNotification, UIScreen.didConnectNotification,
                     UIScreen.didDisconnectNotification, UIApplication.didBecomeActiveNotification,
                     UIApplication.willResignActiveNotification, UIApplication.didEnterBackgroundNotification] {
            observers.append(NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in self?.update() })
        }
    }
    func update() {
        let car = AVAudioSession.sharedInstance().currentRoute.outputs.contains { $0.portType == .carAudio }
            || UIScreen.screens.contains { $0.traitCollection.userInterfaceIdiom == .carPlay }
        IosScreenAwake.shared.car(keep: enabled && car && UIApplication.shared.applicationState == .active)
    }
}
