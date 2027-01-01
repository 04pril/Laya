import CryptoKit
import Darwin
import Foundation
import Security

enum ConnectCryptoCore {
    static func randomBytesBase64(count: Int32) -> String {
        guard count > 0 else { return "" }
        var bytes = Data(count: Int(count))
        let status = bytes.withUnsafeMutableBytes { buffer in
            SecRandomCopyBytes(kSecRandomDefault, buffer.count, buffer.baseAddress!)
        }
        precondition(status == errSecSuccess, "Secure random bytes unavailable")
        return bytes.base64EncodedString()
    }

    final class KeyPair: NSObject {
        private let key = P256.KeyAgreement.PrivateKey()

        var publicSpkiBase64: String { key.publicKey.derRepresentation.base64EncodedString() }

        func agreeBase64(peerPublicBase64: String) -> String? {
            guard let data = Data(base64Encoded: peerPublicBase64),
                  let peer = try? P256.KeyAgreement.PublicKey(derRepresentation: data),
                  let secret = try? key.sharedSecretFromKeyAgreement(with: peer) else { return nil }
            return secret.withUnsafeBytes { Data($0).base64EncodedString() }
        }
    }

    final class Cipher: NSObject {
        private let sendKey: SymmetricKey
        private let receiveKey: SymmetricKey
        private let sendTag: UInt32
        private let receiveTag: UInt32
        private let lock = NSLock()
        private var sent: UInt64 = 0
        private var received: UInt64 = 0

        init?(sendKeyBase64: String, receiveKeyBase64: String, isClient: Bool) {
            guard let send = Data(base64Encoded: sendKeyBase64), send.count == 32,
                  let receive = Data(base64Encoded: receiveKeyBase64), receive.count == 32 else { return nil }
            sendKey = SymmetricKey(data: send)
            receiveKey = SymmetricKey(data: receive)
            sendTag = isClient ? 0x4c43_0001 : 0x4c43_0002
            receiveTag = isClient ? 0x4c43_0002 : 0x4c43_0001
        }

        func sealBase64(plainBase64: String) -> String? {
            guard let plain = Data(base64Encoded: plainBase64) else { return nil }
            lock.lock()
            defer { lock.unlock() }
            guard let nonce = Self.nextNonce(tag: sendTag, counter: &sent),
                  let sealed = try? AES.GCM.seal(plain, using: sendKey, nonce: nonce) else { return nil }
            return (sealed.ciphertext + sealed.tag).base64EncodedString()
        }

        func openBase64(sealedBase64: String) -> String? {
            guard let sealed = Data(base64Encoded: sealedBase64), sealed.count >= 16 else { return nil }
            lock.lock()
            defer { lock.unlock() }
            guard let nonce = Self.nextNonce(tag: receiveTag, counter: &received),
                  let box = try? AES.GCM.SealedBox(nonce: nonce, ciphertext: sealed.dropLast(16), tag: sealed.suffix(16)),
                  let plain = try? AES.GCM.open(box, using: receiveKey) else { return nil }
            return plain.base64EncodedString()
        }

        private static func nextNonce(tag: UInt32, counter: inout UInt64) -> AES.GCM.Nonce? {
            guard counter < .max else { return nil }
            var prefix = tag.bigEndian
            var suffix = counter.bigEndian
            counter += 1
            let bytes = withUnsafeBytes(of: &prefix) { Data($0) } + withUnsafeBytes(of: &suffix) { Data($0) }
            return try? AES.GCM.Nonce(data: bytes)
        }
    }
}

enum ConnectLanCheck {
    static func isLanHost(_ host: String) -> Bool {
        guard !host.utf8.contains(0) else { return false }
        var ipv4 = in_addr()
        if inet_pton(AF_INET, host, &ipv4) == 1 {
            return withUnsafeBytes(of: &ipv4) { isLanIpv4($0) }
        }
        let parts = host.split(separator: "%", omittingEmptySubsequences: false)
        guard parts.count <= 2, parts.count == 1 || !parts[1].isEmpty else { return false }
        var ipv6 = in6_addr()
        guard inet_pton(AF_INET6, String(parts[0]), &ipv6) == 1 else { return false }
        return withUnsafeBytes(of: &ipv6) { bytes in
            if bytes.prefix(15).allSatisfy({ $0 == 0 }) && bytes[15] == 1 { return true }
            if (bytes[0] & 0xfe) == 0xfc || (bytes[0] == 0xfe && (bytes[1] & 0xc0) == 0x80) { return true }
            if bytes.prefix(10).allSatisfy({ $0 == 0 }) && bytes[10] == 0xff && bytes[11] == 0xff {
                return isLanIpv4(bytes.suffix(4))
            }
            return false
        }
    }

    private static func isLanIpv4(_ bytes: some Collection<UInt8>) -> Bool {
        let a = bytes[bytes.startIndex]
        let b = bytes[bytes.index(after: bytes.startIndex)]
        return a == 127 || a == 10
            || (a == 169 && b == 254)
            || (a == 172 && (b & 0xf0) == 16)
            || (a == 192 && b == 168)
            || (a == 100 && (b & 0xc0) == 64)
    }
}

#if !CONNECT_CRYPTO_TEST_ONLY
import LayaKit
import Network

extension ConnectCryptoCore.KeyPair: IosConnectKeyPair {}
extension ConnectCryptoCore.Cipher: IosConnectCipher {}

final class ConnectNativeImpl: NSObject, IosConnectNativeHost {
    func randomBytesBase64(count: Int32) -> String { ConnectCryptoCore.randomBytesBase64(count: count) }
    func randomUuid() -> String { UUID().uuidString.lowercased() }
    func doNewKeyPair() -> IosConnectKeyPair { ConnectCryptoCore.KeyPair() }

    func agreeBase64(pair: IosConnectKeyPair, peerPublicBase64: String) -> String? {
        (pair as? ConnectCryptoCore.KeyPair)?.agreeBase64(peerPublicBase64: peerPublicBase64)
    }

    func createCipher(sendKeyBase64: String, receiveKeyBase64: String, isClient: Bool) -> IosConnectCipher? {
        ConnectCryptoCore.Cipher(sendKeyBase64: sendKeyBase64, receiveKeyBase64: receiveKeyBase64, isClient: isClient)
    }

    func isLanHost(host: String) -> Bool { ConnectLanCheck.isLanHost(host) }

    func listen(preferredPort: Int32, listener: IosConnectAcceptListener) -> IosConnectServer? {
        if let port = Self.tcpPort(preferredPort), let server = Self.bind(port: port, listener: listener) {
            return server
        }
        return Self.bind(port: .any, listener: listener)
    }

    func connect(host: String, port: Int32, timeoutMs: Int32, callback: IosConnectConnectCallback) {
        guard ConnectLanCheck.isLanHost(host), let address = Self.literalAddress(host),
              let port = Self.tcpPort(port) else {
            callback.onError(message: "Invalid LAN endpoint")
            return
        }
        ConnectDial(
            connection: NWConnection(host: address, port: port, using: Self.tcpParameters()),
            remoteHost: host, callback: callback
        ).start(timeoutMs: timeoutMs)
    }

    func startDiscovery(serviceName: String, port: Int32, txtId: String, txtVersion: String, txtPlatform: String,
                        listener: IosConnectDiscoveryListener) -> IosConnectDiscoveryHandle? {
        guard Self.tcpPort(port) != nil else { return nil }
        let discovery = ConnectBonjour(listener: listener)
        discovery.start(name: serviceName, port: port, txt: ["id": txtId, "v": txtVersion, "p": txtPlatform])
        return discovery
    }

    private static func tcpPort(_ value: Int32) -> NWEndpoint.Port? {
        guard let rawValue = UInt16(exactly: value), rawValue > 0 else { return nil }
        return NWEndpoint.Port(rawValue: rawValue)
    }

    private static func literalAddress(_ host: String) -> NWEndpoint.Host? {
        if let address = IPv4Address(host) { return .ipv4(address) }
        if let address = IPv6Address(host) { return .ipv6(address) }
        return nil
    }

    private static func tcpParameters() -> NWParameters {
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        tcp.enableKeepalive = true
        let parameters = NWParameters(tls: nil, tcp: tcp)
        parameters.allowLocalEndpointReuse = true
        return parameters
    }

    private static func bind(port: NWEndpoint.Port, listener: IosConnectAcceptListener) -> ConnectServer? {
        guard let server = try? NWListener(using: tcpParameters(), on: port) else { return nil }
        let started = DispatchSemaphore(value: 0)
        server.stateUpdateHandler = { state in
            switch state {
            case .ready, .failed, .cancelled: started.signal()
            default: break
            }
        }
        server.newConnectionHandler = { connection in
            let remoteHost: String
            switch connection.endpoint {
            case .hostPort(.ipv4(let address), _): remoteHost = address.debugDescription
            case .hostPort(.ipv6(let address), _): remoteHost = address.debugDescription
            default:
                connection.cancel()
                return
            }
            guard ConnectLanCheck.isLanHost(remoteHost) else {
                connection.cancel()
                return
            }
            let socket = ConnectSocket(connection: connection, remoteHost: remoteHost,
                                       queue: DispatchQueue(label: "laya.connect.socket"))
            socket.start()
            listener.onAccept(socket: socket)
        }
        server.start(queue: DispatchQueue(label: "laya.connect.listener"))
        guard started.wait(timeout: .now() + .seconds(3)) == .success,
              let localPort = server.port, localPort.rawValue != 0 else {
            server.cancel()
            return nil
        }
        return ConnectServer(listener: server, localPort: Int32(localPort.rawValue))
    }
}

private final class ConnectServer: NSObject, IosConnectServer {
    let localPort: Int32
    private let listener: NWListener

    init(listener: NWListener, localPort: Int32) {
        self.listener = listener
        self.localPort = localPort
    }

    func close() { listener.cancel() }
    deinit { listener.cancel() }
}

private final class ConnectDial {
    private let connection: NWConnection
    private let remoteHost: String
    private let queue = DispatchQueue(label: "laya.connect.socket")
    private var callback: IosConnectConnectCallback?
    private var timeout: DispatchWorkItem?

    init(connection: NWConnection, remoteHost: String, callback: IosConnectConnectCallback) {
        self.connection = connection
        self.remoteHost = remoteHost
        self.callback = callback
    }

    func start(timeoutMs: Int32) {
        let timeout = DispatchWorkItem { [weak self] in self?.finish(error: "Connection timed out") }
        self.timeout = timeout
        connection.stateUpdateHandler = { [self] state in
            switch state {
            case .ready: finish(error: nil)
            case .failed(let error): finish(error: error.localizedDescription)
            case .cancelled: finish(error: "Connection closed")
            default: break
            }
        }
        connection.start(queue: queue)
        queue.asyncAfter(deadline: .now() + .milliseconds(max(0, Int(timeoutMs))), execute: timeout)
    }

    private func finish(error: String?) {
        guard let callback else { return }
        self.callback = nil
        timeout?.cancel()
        timeout = nil
        connection.stateUpdateHandler = nil
        if let error {
            connection.cancel()
            callback.onError(message: error)
        } else {
            let socket = ConnectSocket(connection: connection, remoteHost: remoteHost, queue: queue)
            socket.observeState()
            callback.onConnected(socket: socket)
        }
    }
}

private final class ConnectSocket: NSObject, IosConnectSocket {
    private static let maxFrame = 1_048_576
    let remoteHost: String
    private let connection: NWConnection
    private let queue: DispatchQueue
    private let stateLock = NSLock()
    private var closed = false
    private var timeoutMs: Int32 = 0
    private var pendingRead: IosConnectReadCallback?
    private var readTimer: DispatchWorkItem?
    private var pendingWrites: [UUID: IosConnectWriteCallback] = [:]

    init(connection: NWConnection, remoteHost: String, queue: DispatchQueue) {
        self.connection = connection
        self.remoteHost = remoteHost
        self.queue = queue
    }

    func start() {
        observeState()
        connection.start(queue: queue)
    }

    func observeState() {
        connection.stateUpdateHandler = { [weak self] state in
            switch state {
            case .failed(let error): self?.terminate(error.localizedDescription)
            case .cancelled: self?.terminate("Connection closed")
            default: break
            }
        }
    }

    var isClosed: Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return closed
    }

    func setReadTimeout(ms: Int32) {
        stateLock.lock()
        timeoutMs = ms
        stateLock.unlock()
    }

    func readFrameBase64(callback: IosConnectReadCallback) {
        stateLock.lock()
        let timeout = timeoutMs
        stateLock.unlock()
        queue.async { [self] in
            guard !self.isClosed else { return callback.onError(message: "Connection closed") }
            guard self.pendingRead == nil else { return callback.onError(message: "Read already pending") }
            self.pendingRead = callback
            if timeout > 0 {
                let timer = DispatchWorkItem { [weak self] in self?.terminate("Read timed out") }
                self.readTimer = timer
                self.queue.asyncAfter(deadline: .now() + .milliseconds(Int(timeout)), execute: timer)
            }
            self.receiveExactly(4) { header in
                let length = header.reduce(0) { ($0 << 8) | Int($1) }
                guard (1...Self.maxFrame).contains(length) else { return self.terminate("Invalid frame length") }
                self.receiveExactly(length) { frame in
                    let callback = self.pendingRead
                    self.pendingRead = nil
                    self.readTimer?.cancel()
                    self.readTimer = nil
                    callback?.onFrame(frameBase64: frame.base64EncodedString())
                }
            }
        }
    }

    private func receiveExactly(_ count: Int, completion: @escaping (Data) -> Void) {
        connection.receive(minimumIncompleteLength: count, maximumLength: count) { data, _, _, error in
            guard !self.isClosed else { return }
            guard error == nil, let data, data.count == count else {
                self.terminate(error?.localizedDescription ?? "Connection closed during frame")
                return
            }
            completion(data)
        }
    }

    func writeFrameBase64(frameBase64: String, callback: IosConnectWriteCallback) {
        queue.async {
            guard !self.isClosed else { return callback.onError(message: "Connection closed") }
            guard let frame = Data(base64Encoded: frameBase64), (1...Self.maxFrame).contains(frame.count) else {
                return callback.onError(message: "Invalid frame")
            }
            var length = UInt32(frame.count).bigEndian
            let data = withUnsafeBytes(of: &length) { Data($0) } + frame
            let id = UUID()
            self.pendingWrites[id] = callback
            self.connection.send(content: data, completion: .contentProcessed { error in
                guard !self.isClosed else { return }
                if let error {
                    self.terminate(error.localizedDescription)
                } else {
                    self.pendingWrites.removeValue(forKey: id)?.onSuccess()
                }
            })
        }
    }

    func close() {
        guard markClosed() else { return }
        queue.async { self.cancelPending("Connection closed") }
    }

    private func terminate(_ message: String) {
        guard markClosed() else { return }
        cancelPending(message)
    }

    private func markClosed() -> Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        guard !closed else { return false }
        closed = true
        return true
    }

    private func cancelPending(_ message: String) {
        connection.stateUpdateHandler = nil
        connection.cancel()
        readTimer?.cancel()
        readTimer = nil
        let read = pendingRead
        pendingRead = nil
        let writes = pendingWrites
        pendingWrites.removeAll()
        read?.onError(message: message)
        for callback in writes.values { callback.onError(message: message) }
    }

    deinit { connection.cancel() }
}

private final class ConnectBonjour: NSObject, IosConnectDiscoveryHandle, NetServiceBrowserDelegate, NetServiceDelegate {
    private struct ServiceKey: Hashable {
        let domain: String
        let type: String
        let name: String

        init(_ service: NetService) {
            domain = service.domain
            type = service.type
            name = service.name
        }
    }

    private struct Endpoint {
        let peerId: String
        let name: String
        let host: String
        let port: Int32
        let platformWire: String
        let version: Int32
    }

    private struct BrowserService {
        enum State {
            case resolving(isRetry: Bool)
            case retryScheduled(DispatchWorkItem)
            case resolved(Endpoint)
        }

        let service: NetService
        var state: State

        func stop() {
            if case .retryScheduled(let retry) = state { retry.cancel() }
            service.delegate = nil
            service.stop()
        }
    }

    private static let domain = "local."
    private static let type = "_laya-connect._tcp."
    private var listener: IosConnectDiscoveryListener?
    private var publisher: NetService?
    private var browser: NetServiceBrowser?
    private var services: [ServiceKey: BrowserService] = [:]
    private var ownId: String?
    private var expectedVersion: Int32?

    init(listener: IosConnectDiscoveryListener) { self.listener = listener }

    func start(name: String, port: Int32, txt: [String: String]) {
        onMain {
            guard self.listener != nil else { return }
            self.ownId = txt["id"]
            self.expectedVersion = txt["v"].flatMap { Int32($0) }
            let publisher = NetService(domain: Self.domain, type: Self.type, name: name, port: port)
            publisher.setTXTRecord(NetService.data(fromTXTRecord: txt.mapValues { Data($0.utf8) }))
            publisher.delegate = self
            self.publisher = publisher

            let browser = NetServiceBrowser()
            self.browser = browser
            browser.delegate = self
            publisher.publish()
            if self.browser === browser {
                browser.searchForServices(ofType: Self.type, inDomain: Self.domain)
            }
        }
    }

    func stop() {
        onMain {
            self.listener = nil
            self.browser?.delegate = nil
            self.browser?.stop()
            self.browser = nil
            self.publisher?.delegate = nil
            self.publisher?.stop()
            self.publisher = nil
            for service in self.services.values { service.stop() }
            self.services.removeAll()
            self.expectedVersion = nil
        }
    }

    private func onMain(_ operation: @escaping () -> Void) {
        if Thread.isMainThread { operation() } else { DispatchQueue.main.async(execute: operation) }
    }

    func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
        let key = ServiceKey(service)
        guard self.browser === browser, services[key] == nil else { return }
        resolve(service, key: key, isRetry: false)
    }

    private func resolve(_ service: NetService, key: ServiceKey, isRetry: Bool) {
        services[key] = BrowserService(service: service, state: .resolving(isRetry: isRetry))
        service.delegate = self
        service.resolve(withTimeout: 5)
    }

    func netService(_ sender: NetService, didNotResolve errorDict: [String: NSNumber]) {
        let key = ServiceKey(sender)
        guard let entry = services[key], entry.service === sender,
              case .resolving(let isRetry) = entry.state else { return }
        services.removeValue(forKey: key)
        entry.stop()
        guard !isRetry else { return }

        let retry = DispatchWorkItem { [weak self, weak sender] in
            guard let self, let sender, let current = self.services[key], current.service === sender,
                  case .retryScheduled = current.state else { return }
            self.resolve(sender, key: key, isRetry: true)
        }
        services[key] = BrowserService(service: sender, state: .retryScheduled(retry))
        DispatchQueue.main.asyncAfter(deadline: .now() + .seconds(2), execute: retry)
    }

    func netServiceBrowser(_ browser: NetServiceBrowser, didRemove service: NetService, moreComing: Bool) {
        let key = ServiceKey(service)
        guard self.browser === browser, let retained = services.removeValue(forKey: key) else { return }
        retained.stop()
        guard case .resolved(let removed) = retained.state else { return }
        for survivor in services.values {
            if case .resolved(let endpoint) = survivor.state, endpoint.peerId == removed.peerId {
                reportFound(endpoint)
                return
            }
        }
        listener?.onLost(peerId: removed.peerId)
    }

    func netService(_ sender: NetService, didNotPublish errorDict: [String: NSNumber]) {
        guard publisher === sender else { return }
        reportError("publish", errorDict)
    }

    func netServiceBrowser(_ browser: NetServiceBrowser, didNotSearch errorDict: [String: NSNumber]) {
        guard self.browser === browser else { return }
        reportError("browse", errorDict)
    }

    private func reportError(_ operation: String, _ details: [String: NSNumber]) {
        let code = details[NetService.errorCode]?.stringValue ?? "unknown"
        let domain = details[NetService.errorDomain]?.stringValue ?? "unknown"
        listener?.onError(message: "Bonjour \(operation) failed (code \(code), domain \(domain))")
    }

    func netServiceDidResolveAddress(_ sender: NetService) {
        let key = ServiceKey(sender)
        guard var entry = services[key], entry.service === sender,
              let data = sender.txtRecordData(),
              let port = Int32(exactly: sender.port), (1...65535).contains(port) else { return }
        if case .retryScheduled = entry.state { return }
        let txt = NetService.dictionary(fromTXTRecord: data)
        func text(_ field: String) -> String? { txt[field].flatMap { String(data: $0, encoding: .utf8) } }
        guard let id = text("id"), !id.isEmpty, id != ownId,
              let version = text("v").flatMap({ Int32($0) }),
              expectedVersion == nil || version == expectedVersion,
              let platform = text("p"),
              let host = Self.lanAddress(sender.addresses ?? []) else { return }
        let endpoint = Endpoint(peerId: id, name: sender.name, host: host, port: port,
                                platformWire: platform, version: version)
        entry.state = .resolved(endpoint)
        services[key] = entry
        reportFound(endpoint)
    }

    private func reportFound(_ endpoint: Endpoint) {
        listener?.onFound(peerId: endpoint.peerId, name: endpoint.name, host: endpoint.host, port: endpoint.port,
                          platformWire: endpoint.platformWire, version: endpoint.version)
    }

    private static func lanAddress(_ addresses: [Data]) -> String? {
        var ipv6: String?
        for data in addresses {
            guard data.count >= MemoryLayout<sockaddr>.size,
                  data.count <= MemoryLayout<sockaddr_storage>.size else { continue }
            var address = sockaddr_storage()
            _ = withUnsafeMutableBytes(of: &address) { data.copyBytes(to: $0) }
            let family = Int32(address.ss_family)
            let length: Int
            switch family {
            case AF_INET: length = MemoryLayout<sockaddr_in>.size
            case AF_INET6: length = MemoryLayout<sockaddr_in6>.size
            default: continue
            }
            guard data.count >= length else { continue }
            var buffer = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            let result = withUnsafePointer(to: &address) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    getnameinfo($0, socklen_t(length), &buffer, socklen_t(buffer.count), nil, 0, NI_NUMERICHOST)
                }
            }
            guard result == 0 else { continue }
            let host = String(cString: buffer)
            guard ConnectLanCheck.isLanHost(host) else { continue }
            if family == AF_INET { return host }
            if ipv6 == nil { ipv6 = host }
        }
        return ipv6
    }
}
#endif
