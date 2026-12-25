import CryptoKit
import Foundation

/// How a new device proves a short code, or a QR's long secret, to a device that is already signed in.
///
/// CPace (draft-irtf-cfrg-cpace-21, CPACE-X25519-SHA512, initiator/responder) with explicit key confirmation. Somebody
/// on the same network gets one guess per try and nothing to try later from a recording. The Kotlin twin is
/// `JoinExchange.kt` in the Android apps' shared module; the tests of both read the same cases, `join-exchange.json`.
public enum JoinExchange {
    public enum Failure: Error, Equatable { case badPeerKey, wrongCode, brokenLine }

    /// The associated data and the order of the shares follow the role, whoever speaks first.
    public enum Role: String, Sendable { case joiner, helper }
    public enum Secret: String, Sendable { case code, qr }

    static let dsi = Data("CPace255".utf8)
    static let nonceLength = 16

    /// LEB128 length, then the bytes.
    static func lv(_ parts: Data...) -> Data {
        var out = Data()
        for part in parts {
            var n = part.count
            repeat { out.append(UInt8(n & 0x7f) | (n > 0x7f ? 0x80 : 0)); n >>= 7 } while n > 0
            out.append(part)
        }
        return out
    }

    static func generatorString(prs: Data, ci: Data, sid: Data) -> Data {
        let block = 128 // SHA-512 input block
        let padding = max(0, block - lv(prs).count - lv(dsi).count - 1)
        return lv(dsi, prs, Data(count: padding), ci, sid)
    }

    static func generator(prs: Data, ci: Data, sid: Data) -> Data {
        Curve25519Map.point(Data(SHA512.hash(data: generatorString(prs: prs, ci: ci, sid: sid)).prefix(32)))
    }

    /// X25519 with any u-coordinate. Refuses the neutral element, as CPace requires.
    static func multiply(_ scalar: Data, _ point: Data) throws -> Data {
        do {
            let key = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: scalar)
            let shared = try key.sharedSecretFromKeyAgreement(with: .init(rawRepresentation: point))
            let bytes = shared.withUnsafeBytes { Data($0) }
            guard bytes.count == 32, bytes.contains(where: { $0 != 0 }) else { throw Failure.badPeerKey }
            return bytes
        } catch { throw Failure.badPeerKey }
    }

    static func isk(sid: Data, k: Data, ya: Data, ada: Data, yb: Data, adb: Data) -> Data {
        Data(SHA512.hash(data: lv(dsi + Data("_ISK".utf8), sid, k) + lv(ya, ada) + lv(yb, adb)))
    }

    /// One try by one side. A second try is a new exchange: new hellos, new nonces, a new `Side`. The scalar is never used twice.
    public struct Side: Sendable {
        public let role: Role
        /// What goes to the other side.
        public let share: Data
        private let scalar: Data
        private let sid: Data
        private let hello: (joiner: Data, helper: Data)

        /// - Parameters:
        ///   - joinerHello, helperHello: the exact bytes of both first messages.
        ///   - joinerNonce, helperNonce: 16 random bytes each, from those messages.
        public init(role: Role, secret: Data, kind: Secret, app: String, shownBy: Role, joinerNonce: Data, helperNonce: Data, joinerHello: Data, helperHello: Data) throws {
            try self.init(role: role, secret: secret, kind: kind, app: app, shownBy: shownBy, joinerNonce: joinerNonce, helperNonce: helperNonce,
                          joinerHello: joinerHello, helperHello: helperHello, scalar: Curve25519.KeyAgreement.PrivateKey().rawRepresentation)
        }

        init(role: Role, secret: Data, kind: Secret, app: String, shownBy: Role, joinerNonce: Data, helperNonce: Data, joinerHello: Data, helperHello: Data, scalar: Data) throws {
            guard joinerNonce.count == nonceLength, helperNonce.count == nonceLength, joinerNonce != helperNonce, joinerHello != helperHello else { throw Failure.badPeerKey }
            self.role = role
            self.scalar = scalar
            sid = joinerNonce + helperNonce
            hello = (joinerHello, helperHello)
            let ci = lv(Data("EasyJoin 1".utf8), Data(app.utf8), Data(kind.rawValue.utf8), Data("\(shownBy.rawValue) shows".utf8))
            share = try multiply(scalar, generator(prs: secret, ci: ci, sid: sid))
        }

        /// Both sides reach the same result only with the same secret, hellos and nonces.
        public func finish(peerShare: Data) throws -> Agreement {
            guard peerShare.count == 32, peerShare != share else { throw Failure.badPeerKey }
            let k = try multiply(scalar, peerShare)
            let (ya, yb) = role == .joiner ? (share, peerShare) : (peerShare, share)
            return Agreement(role: role, sid: sid, isk: isk(sid: sid, k: k, ya: ya, ada: hello.joiner, yb: yb, adb: hello.helper),
                             joinerSaid: lv(ya, hello.joiner), helperSaid: lv(yb, hello.helper))
        }
    }

    /// The outcome of one try. Nothing may be trusted before `confirm` has accepted the other side's tag.
    public struct Agreement: Sendable {
        /// Proves this side's secret to the other one.
        public let tag: Data
        private let expected: (key: SymmetricKey, said: Data)
        private let role: Role
        private let sid: Data
        private let isk: Data

        fileprivate init(role: Role, sid: Data, isk: Data, joinerSaid: Data, helperSaid: Data) {
            self.role = role; self.sid = sid; self.isk = isk
            let key = SymmetricKey(data: Data(SHA512.hash(data: Data("CPaceMac".utf8) + sid + isk)))
            tag = Data(HMAC<SHA512>.authenticationCode(for: role == .joiner ? joinerSaid : helperSaid, using: key))
            expected = (key, role == .joiner ? helperSaid : joinerSaid)
        }

        public func confirm(peerTag: Data) throws -> JoinLine {
            guard HMAC<SHA512>.isValidAuthenticationCode(peerTag, authenticating: expected.said, using: expected.key) else { throw Failure.wrongCode }
            func key(_ way: String) -> SymmetricKey {
                HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: isk), salt: sid, info: Data("EasyJoin 1 \(way)".utf8), outputByteCount: 32)
            }
            let up = key("joiner to helper"), down = key("helper to joiner")
            return role == .joiner ? JoinLine(sending: up, receiving: down) : JoinLine(sending: down, receiving: up)
        }
    }

    /// Six digits from the system's secure source, "004913" included.
    public static func newCode() -> String { String(format: "%06d", Int.random(in: 0..<1_000_000)) }
    public static func newBytes(_ count: Int = 16) -> Data { SymmetricKey(size: .init(bitCount: count * 8)).withUnsafeBytes { Data($0) } }
}

/// The encrypted line after the exchange: AES-256-GCM, a key per direction, frames numbered from 0 without gaps.
public struct JoinLine: Sendable {
    private let sending: SymmetricKey, receiving: SymmetricKey
    private var sent: UInt64 = 0, received: UInt64 = 0

    init(sending: SymmetricKey, receiving: SymmetricKey) { self.sending = sending; self.receiving = receiving }

    private static func nonce(_ n: UInt64) throws -> AES.GCM.Nonce { try .init(data: Data(count: 4) + withUnsafeBytes(of: n.bigEndian) { Data($0) }) }

    public mutating func seal(_ message: Data) throws -> Data {
        let box = try AES.GCM.seal(message, using: sending, nonce: Self.nonce(sent))
        sent += 1
        return box.ciphertext + box.tag
    }

    /// A repeated, missing, reordered or changed frame ends the line.
    public mutating func open(_ frame: Data) throws -> Data {
        guard frame.count >= 16 else { throw JoinExchange.Failure.brokenLine }
        do {
            let box = try AES.GCM.SealedBox(nonce: Self.nonce(received), ciphertext: frame.dropLast(16), tag: frame.suffix(16))
            let message = try AES.GCM.open(box, using: receiving)
            received += 1
            return message
        } catch { throw JoinExchange.Failure.brokenLine }
    }
}

/// Elligator 2 for Curve25519 (RFC 9380, section 6.7.1): 32 bytes to the u-coordinate of a curve point. The only
/// arithmetic of our own. Values are eight 32-bit limbs below 2^256, brought below p only when compared or written out.
enum Curve25519Map {
    private typealias F = [UInt64]
    private static let mask: UInt64 = 0xffff_ffff
    private static let a: F = [486_662, 0, 0, 0, 0, 0, 0, 0]
    private static let one: F = [1, 0, 0, 0, 0, 0, 0, 0]
    private static let zero = F(repeating: 0, count: 8)

    static func point(_ bytes: Data) -> Data {
        precondition(bytes.count == 32)
        var r = zero
        for (i, byte) in bytes.enumerated() { r[i / 4] |= UInt64(byte) << UInt64(8 * (i % 4)) }
        r[7] &= 0x7fff_ffff // decodeUCoordinate: 255 bits
        // x1 = -A / (1 + 2r^2); 1 + 2r^2 is never 0, since -1/2 is not a square.
        let x1 = multiply(subtract(zero, a), power(add(one, add(square(r), square(r))), .inverse))
        // g(x) = x^3 + A x^2 + x. Its Euler power is 1 or 0 for a square, p - 1 otherwise.
        let g = multiply(x1, add(multiply(x1, add(x1, a)), one))
        let other = subtract(subtract(zero, x1), a)
        let nonSquare = zip(canonical(power(g, .euler)), canonical(subtract(zero, one))).reduce(0) { $0 | ($1.0 ^ $1.1) } == 0
        let x = canonical(select(nonSquare, other, x1))
        var out = Data(capacity: 32)
        for limb in x { withUnsafeBytes(of: UInt32(limb).littleEndian) { out.append(contentsOf: $0) } }
        return out
    }

    private static func select(_ condition: Bool, _ yes: F, _ no: F) -> F {
        let m: UInt64 = condition ? .max : 0
        return (0..<8).map { (yes[$0] & m) | (no[$0] & ~m) }
    }

    /// 2^256 is 38 mod p. Always two rounds, since the time must not depend on the code: the first leaves at most 1 to carry, and then
    /// the rest is so small that the second leaves nothing.
    private static func fold(_ value: F, carry: UInt64) -> F {
        var r = value, carry = carry
        for _ in 0..<2 {
            carry *= 38
            for i in 0..<8 { let t = r[i] + (carry & mask); r[i] = t & mask; carry = (carry >> 32) + (t >> 32) }
        }
        return r
    }
    private static func add(_ x: F, _ y: F) -> F {
        var r = zero, carry: UInt64 = 0
        for i in 0..<8 { let t = x[i] + y[i] + carry; r[i] = t & mask; carry = t >> 32 }
        return fold(r, carry: carry)
    }
    private static func subtract(_ x: F, _ y: F) -> F {
        // x + (2^256 - 38 - y'), with y' below p so that the bracket stays positive.
        let y = canonical(y), top: F = [mask - 37] + F(repeating: mask, count: 7)
        var r = zero, borrow: UInt64 = 0
        for i in 0..<8 { let t = top[i] &- y[i] &- borrow; r[i] = t & mask; borrow = (t >> 32) & 1 }
        return add(x, r)
    }
    private static func multiply(_ x: F, _ y: F) -> F {
        var wide = F(repeating: 0, count: 16)
        for i in 0..<8 {
            var carry: UInt64 = 0
            for j in 0..<8 { let t = wide[i + j] + x[i] * y[j] + carry; wide[i + j] = t & mask; carry = t >> 32 }
            wide[i + 8] = carry
        }
        var r = zero, carry: UInt64 = 0
        for i in 0..<8 { let t = wide[i] + 38 * wide[i + 8] + carry; r[i] = t & mask; carry = t >> 32 }
        return fold(r, carry: carry)
    }
    private static func square(_ x: F) -> F { multiply(x, x) }

    private enum Exponent { case inverse, euler }
    /// p - 2 = 2^255 - 21 and (p - 1) / 2 = 2^254 - 10, bit by bit from the top.
    private static func power(_ x: F, _ exponent: Exponent) -> F {
        var bits = [Bool](repeating: true, count: exponent == .inverse ? 255 : 254)
        let clear = exponent == .inverse ? [2, 4] : [0, 3] // ...11101011 and ...11110110
        clear.forEach { bits[$0] = false }
        var r = one
        for bit in bits.reversed() { r = square(r); if bit { r = multiply(r, x) } }
        return r
    }
    private static func canonical(_ x: F) -> F {
        var r = x
        for _ in 0..<2 {
            let top = r[7] >> 31
            r[7] &= 0x7fff_ffff
            var carry = top * 19
            for i in 0..<8 { let t = r[i] + carry; r[i] = t & mask; carry = t >> 32 }
        }
        // r is below 2^255 now; subtract p once if r + 19 reaches 2^255.
        var t = r, carry: UInt64 = 19
        for i in 0..<8 { let s = t[i] + carry; t[i] = s & mask; carry = s >> 32 }
        let reached = t[7] >> 31 == 1
        t[7] &= 0x7fff_ffff
        return select(reached, t, r)
    }
}
