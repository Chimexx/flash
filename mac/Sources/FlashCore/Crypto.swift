import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

public struct Problem: Error, CustomStringConvertible {
    public let description: String
    public init(_ s: String) { description = s }
}
public struct Cancelled: Error { public init() {} }

public func hex(_ d: Data) -> String { d.map { String(format: "%02x", $0) }.joined() }
public func unhex(_ s: String) -> Data? {
    guard s.utf8.count % 2 == 0 else { return nil }
    var d = Data(); var i = s.startIndex
    while i < s.endIndex { let j = s.index(i, offsetBy: 2); guard let b = UInt8(s[i..<j], radix: 16) else { return nil }; d.append(b); i = j }
    return d
}

/// See protocol/README.md. Checked against protocol/vectors.json.
public enum FlashCrypto {
    public static func random(_ n: Int) -> Data { var g = SystemRandomNumberGenerator(); return Data((0..<n).map { _ in UInt8.random(in: 0...255, using: &g) }) }
    public static func hash(_ p: Data...) -> Data { var h = SHA256(); p.forEach { h.update(data: $0) }; return Data(h.finalize()) }
    public static func hmac(_ key: Data, _ p: Data...) -> Data {
        var h = HMAC<SHA256>(key: SymmetricKey(data: key)); p.forEach { h.update(data: $0) }; return Data(h.finalize())
    }
    public static func hkdf(_ key: Data, _ salt: Data, _ info: String) -> Data { hmac(hmac(salt, key), Data(info.utf8), Data([1])) }
    /// Compares without leaking where the difference is.
    public static func same(_ a: Data, _ b: Data) -> Bool { a.count == b.count && zip(a, b).reduce(UInt8(0)) { $0 | ($1.0 ^ $1.1) } == 0 }
    public static func commit(_ pk: Data, _ nonce: Data) -> Data { hash(pk, nonce) }
    public static func code(pkP: Data, pkM: Data, nP: Data, nM: Data) -> String {
        let h = hash(Data("flash code".utf8), pkP, pkM, nP, nM)
        let v = h.prefix(4).reduce(UInt32(0)) { $0 << 8 | UInt32($1) } & 0x7fff_ffff
        return String(format: "%06d", Int(v % 1_000_000))
    }
    public static func pairId(_ secret: Data) -> String { hex(hash(Data("flash id".utf8), secret).prefix(8)) }
}

public struct PairKeys {
    private let key: P256.KeyAgreement.PrivateKey
    public init() { key = P256.KeyAgreement.PrivateKey() }
    public init(raw: Data) throws { key = try P256.KeyAgreement.PrivateKey(rawRepresentation: raw) }
    public var publicKey: Data { key.publicKey.x963Representation }
    public func secret(with other: Data, nP: Data, nM: Data) throws -> Data {
        guard other.count == 65, other.first == 4 else { throw Problem("bad key") }
        let s = try key.sharedSecretFromKeyAgreement(with: P256.KeyAgreement.PublicKey(x963Representation: other))
        return FlashCrypto.hkdf(s.withUnsafeBytes { Data($0) }, nP + nM, "flash pair v1")
    }
}

public struct Session {
    let secret: Data, nP: Data, nM: Data
    public init(secret: Data, nP: Data, nM: Data) { self.secret = secret; self.nP = nP; self.nM = nM }
    public func proof(_ side: String) -> Data { FlashCrypto.hmac(secret, Data(side.utf8), nP, nM) }
    public func key(_ info: String) -> Data { FlashCrypto.hkdf(secret, nP + nM, info) }
}

/// AES-256-GCM with a counter that only moves forward.
public final class Sealer {
    private let key: SymmetricKey
    public private(set) var counter: UInt64 = 0
    public init(_ k: Data) { key = SymmetricKey(data: k) }
    private func nonce() throws -> AES.GCM.Nonce {
        var n = Data(count: 4); withUnsafeBytes(of: counter.bigEndian) { n.append(contentsOf: $0) }
        counter += 1
        return try AES.GCM.Nonce(data: n)
    }
    public func seal(_ d: Data) throws -> Data { let b = try AES.GCM.seal(d, using: key, nonce: nonce()); return b.ciphertext + b.tag }
    public func open(_ d: Data) throws -> Data {
        guard d.count >= 16 else { throw Problem("message too short") }
        let n = try nonce()
        do { return try AES.GCM.open(AES.GCM.SealedBox(nonce: n, ciphertext: d.dropLast(16), tag: d.suffix(16)), using: key) }
        catch { throw Problem("message could not be verified") }
    }
}
