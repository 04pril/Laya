import Foundation

@main
enum ConnectCryptoTests {
    static func main() {
        testKeyAgreement()
        testFraming()
        testLanCheck()
        print("Connect crypto and LAN tests passed")
    }

    private static func testKeyAgreement() {
        let first = ConnectCryptoCore.KeyPair()
        let second = ConnectCryptoCore.KeyPair()
        let spki = Data(base64Encoded: first.publicSpkiBase64)
        check(spki?.count == 91 && spki?.prefix(2) == Data([0x30, 0x59]), "P-256 X.509 SPKI DER")
        let left = first.agreeBase64(peerPublicBase64: second.publicSpkiBase64)
        let right = second.agreeBase64(peerPublicBase64: first.publicSpkiBase64)
        check(left.flatMap { Data(base64Encoded: $0) }?.count == 32 && left == right, "32-byte ECDH agreement")
        check(first.agreeBase64(peerPublicBase64: "MAA=") == nil, "reject invalid public-key DER")
    }

    private static func testFraming() {
        let key = Data(0..<32).base64EncodedString()
        let replyKey = Data(32..<64).base64EncodedString()
        let ping = Data(#"{"t":"ping"}"#.utf8).base64EncodedString()
        let pong = Data(#"{"t":"pong"}"#.utf8).base64EncodedString()
        func client() -> ConnectCryptoCore.Cipher {
            ConnectCryptoCore.Cipher(sendKeyBase64: key, receiveKeyBase64: replyKey, isClient: true)!
        }
        func server() -> ConnectCryptoCore.Cipher {
            ConnectCryptoCore.Cipher(sendKeyBase64: replyKey, receiveKeyBase64: key, isClient: false)!
        }
        let sender = client()
        let receiver = server()
        var outbound: [Data] = []
        for index in 0..<3 {
            let frame = sender.sealBase64(plainBase64: ping)!
            let reply = receiver.sealBase64(plainBase64: pong)!
            check(receiver.openBase64(sealedBase64: frame) == ping, "client to server, counter \(index)")
            check(sender.openBase64(sealedBase64: reply) == pong, "server to client, counter \(index)")
            outbound.append(Data(base64Encoded: frame)!)
        }
        let hex = outbound[0].map { String(format: "%02x", $0) }.joined()
        check(hex == "41dda96b8fe496e926a6e5319c865211d0f3070a50e789296576d537", "AES-256-GCM JVM wire vector")
        check(Set(outbound).count == 3, "different ciphertext for each counter")
        check(server().openBase64(sealedBase64: outbound[1].base64EncodedString()) == nil, "reject out-of-order frame")
        for (offset, region) in [(0, "ciphertext"), (outbound[0].count - 1, "tag")] {
            var changed = outbound[0]
            changed[offset] ^= 1
            check(server().openBase64(sealedBase64: changed.base64EncodedString()) == nil, "reject tampered \(region)")
        }
        check(server().openBase64(sealedBase64: "AA==") == nil, "reject a truncated tag")
    }

    private static func testLanCheck() {
        let lan = [
            "127.0.0.1", "10.0.0.2", "172.16.0.1", "172.31.255.255", "192.168.1.5",
            "100.64.0.1", "100.127.255.255", "169.254.0.1", "::1", "fe80::1", "fe80::1%en0",
            "febf::1", "fd00::1", "fc00::1", "::ffff:192.168.1.5",
        ]
        let notLan = [
            "8.8.8.8", "100.63.255.255", "100.128.0.1", "172.15.255.255", "172.32.0.1",
            "300.1.2.3", "example.com", "localhost", "192.168.1.5%en0", "10.0.0.1\0example.com",
            "::", "fec0::1", "::ffff:8.8.8.8", "2001:4860:4860::8888", "",
        ]
        for host in lan { check(ConnectLanCheck.isLanHost(host), "accept \(host)") }
        for host in notLan { check(!ConnectLanCheck.isLanHost(host), "reject \(host)") }
    }

    private static func check(_ condition: @autoclosure () -> Bool, _ message: String) {
        guard condition() else {
            print("FAIL: \(message)")
            exit(1)
        }
    }
}
