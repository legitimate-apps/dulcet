import CryptoKit
import Foundation
import Testing
@testable import DulcetKit

/// The exchange behind the six digits and the QR, held against values from its draft standard, from RFC 9380 and from an independent
/// calculation. The Android apps' tests check the same file.
@Test(arguments: try JoinPorts.cases())
func theJoiningExchangeGivesTheSharedValues(_ name: String) throws {
    let vector = try #require(JoinPorts.document()["cases"] as? [JoinPorts.Object]).first { $0["id"] as? String == name }
    let got = try JoinPorts.run(#require(vector?["operation"] as? String), #require(vector))
    #expect((got as? NSObject) == (vector?["expected"] as? NSObject), "\(name)")
}

private final class JoinExchangeBundleToken: NSObject {}

enum JoinPorts {
    typealias Object = [String: Any]

    static func document() throws -> Object {
        #if SWIFT_PACKAGE
        let file = Bundle.module.url(forResource: "join-exchange", withExtension: "json", subdirectory: "Fixtures")
        #else
        // Xcode's test bundles have the file at their root; Bundle.module is DulcetKit's own there.
        let file = Bundle(for: JoinExchangeBundleToken.self).url(forResource: "join-exchange", withExtension: "json")
        #endif
        // Not #require: the cases are listed before the test runs, and an issue recorded then goes round between Swift Testing
        // and XCTest until the process crashes.
        guard let file else { throw CocoaError(.fileNoSuchFile) }
        return try #require(JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? Object)
    }
    static func cases() throws -> [String] { try #require(document()["cases"] as? [Object]).compactMap { $0["id"] as? String } }

    static func run(_ op: String, _ vector: Object) throws -> Any {
        let i = try #require(vector["input"] as? Object)
        func bytes(_ key: String) throws -> Data { try Data(hex: #require(i[key] as? String)) }
        switch op {
        case "map": return try Curve25519Map.point(bytes("bytes")).hex
        case "map-many":
            let seed = try bytes("seed"), count = try #require(i["count"] as? Int)
            var all = SHA256()
            for n in 0..<count { all.update(data: Curve25519Map.point(Data(SHA256.hash(data: seed + withUnsafeBytes(of: UInt32(n).bigEndian) { Data($0) })))) }
            return Data(all.finalize()).hex
        case "generator":
            let (secret, ci, sid) = try (bytes("secret"), bytes("ci"), bytes("sid"))
            return ["string": JoinExchange.generatorString(prs: secret, ci: ci, sid: sid).hex, "point": JoinExchange.generator(prs: secret, ci: ci, sid: sid).hex]
        case "multiply": return try outcome { try JoinExchange.multiply(bytes("scalar"), bytes("point")).hex }
        case "isk": return try JoinExchange.isk(sid: bytes("sid"), k: bytes("k"), ya: bytes("ya"), ada: bytes("ada"), yb: bytes("yb"), adb: bytes("adb")).hex
        case "exchange":
            let joiner = try side(.joiner, i), helper = try side(.helper, i)
            let ja = try joiner.finish(peerShare: helper.share), ha = try helper.finish(peerShare: joiner.share)
            var jl = try ja.confirm(peerTag: ha.tag), hl = try ha.confirm(peerTag: ja.tag)
            let messages = try #require(i["frames"] as? [String]).map { Data($0.utf8) }
            let up = try messages.map { try jl.seal($0) }, down = try messages.map { try hl.seal($0) }
            for (n, message) in messages.enumerated() {
                #expect(try hl.open(up[n]) == message)
                #expect(throws: (any Error).self, "A repeated frame") { try hl.open(up[n]) }
                #expect(throws: (any Error).self, "A frame sent back") { try jl.open(up[n]) }
                #expect(try jl.open(down[n]) == message)
            }
            return ["joinerShare": joiner.share.hex, "helperShare": helper.share.hex, "joinerTag": ja.tag.hex, "helperTag": ha.tag.hex,
                    "joinerFrames": up.map(\.hex), "helperFrames": down.map(\.hex)] as Object
        case "refused":
            let seen = try i.merging(#require(i["helperSees"] as? Object)) { $1 }
            let joiner = try side(.joiner, i), helper = try side(.helper, seen)
            let ja = try joiner.finish(peerShare: helper.share), ha = try helper.finish(peerShare: joiner.share)
            let first = try outcome { _ = try ja.confirm(peerTag: ha.tag); return "accepted" }, second = try outcome { _ = try ha.confirm(peerTag: ja.tag); return "accepted" }
            return first == second ? first : "\(first) \(second)"
        case "reflected":
            let joiner = try side(.joiner, i)
            return try outcome { _ = try joiner.finish(peerShare: joiner.share); return "accepted" }
        case "name": return JoinSession.clean(i["name"] as? String)
        default: throw NSError(domain: "Unknown join operation \(op)", code: 1)
        }
    }

    private static func outcome(_ work: () throws -> String) throws -> String {
        do { return try work() } catch let failure as JoinExchange.Failure { return "\(failure)" }
    }

    private static func side(_ role: JoinExchange.Role, _ i: Object) throws -> JoinExchange.Side {
        func text(_ key: String) throws -> String { try #require(i[key] as? String) }
        return try .init(role: role, secret: Data(hex: text("secret")), kind: #require(.init(rawValue: text("kind"))), app: text("app"), shownBy: #require(.init(rawValue: text("shownBy"))),
                         joinerNonce: Data(hex: text("joinerNonce")), helperNonce: Data(hex: text("helperNonce")),
                         joinerHello: Data(text("joinerHello").utf8), helperHello: Data(text("helperHello").utf8), scalar: Data(hex: text("\(role.rawValue)Scalar")))
    }
}

private extension Data {
    var hex: String { map { String(format: "%02x", $0) }.joined() }
    init(hex: String) throws {
        let digits = Array(hex)
        guard digits.count.isMultiple(of: 2) else { throw NSError(domain: "Odd hex", code: 1) }
        self = try Data(stride(from: 0, to: digits.count, by: 2).map { try #require(UInt8(String(digits[$0...$0 + 1]), radix: 16)) })
    }
}
