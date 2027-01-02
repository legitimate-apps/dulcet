import Foundation
import Network
import Testing
@testable import DulcetKit

/// A song's pieces over one connection. Nobody would hear a wrong byte's cause, so the ways a kept
/// connection can go wrong are played through here.
@Suite(.serialized)
struct StrictMediaConnectionTests {
    enum Fault: CaseIterable { case none, cancelled, closesUnsaid, saysClose, strayBytes, otherPiece, refusal, wholeFile, silence }

    @Test(arguments: Fault.allCases)
    func everyPieceIsRightWhateverAKeptConnectionDoes(fault: Fault) async throws {
        let server = try PieceServer(fault: fault)
        defer { server.stop() }
        let configuration = URLSessionConfiguration.ephemeral
        DulcetMediaTransport.requireCompleteHTTPBodies(in: configuration)
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel() }
        for first in [0, 1000, 2000] {
            var request = URLRequest(url: server.url)
            request.setValue("bytes=\(first)-\(first + 999)", forHTTPHeaderField: "Range")
            if fault == .cancelled {
                let given = session.dataTask(with: request)
                given.resume()
                try await Task.sleep(for: .milliseconds(50))
                given.cancel()
            }
            let (data, response) = try await session.data(for: request)
            #expect((response as? HTTPURLResponse)?.statusCode == 206)
            #expect(data == PieceServer.song[first..<(first + 1000)])
            // The server's word that it closed needs a moment to arrive, as between two pieces of a song.
            try await Task.sleep(for: .milliseconds(50))
        }
        // Half an answer that was given up ends its connection, whichever it came on.
        #expect(server.connections == (fault == .none ? 1 : fault == .cancelled ? 4 : 3))
    }

    @Test
    func refusedConnectionFailsAtOnceWithoutWaitingForTimeout() async throws {
        let server = try PieceServer(fault: .none)
        let closedURL = server.url
        server.stop()
        let configuration = URLSessionConfiguration.ephemeral
        DulcetMediaTransport.requireCompleteHTTPBodies(in: configuration)
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel() }
        var request = URLRequest(url: closedURL)
        request.timeoutInterval = 30
        let started = ContinuousClock.now
        do {
            _ = try await session.data(for: request)
            Issue.record("A closed port must fail")
        } catch let error as URLError {
            #expect(error.code == .cannotConnectToHost)
            #expect(started.duration(to: .now) < .seconds(5))
        }
        for status: OSStatus in [-9807, -9808, -9812, -9813, -9814, -9815, -9843] {
            #expect(DulcetStrictMediaURLProtocol.mediaError(for: .tls(status)).code == .secureConnectionFailed)
        }
        #expect(DulcetStrictMediaURLProtocol.mediaError(for: .tls(-9806)).code == .networkConnectionLost)
        #expect(DulcetStrictMediaURLProtocol.mediaError(for: .tls(-9805)).code == .networkConnectionLost)
        #expect(DulcetStrictMediaURLProtocol.mediaError(for: .posix(.ECONNREFUSED)).code == .cannotConnectToHost)
    }
}

/// Answers the first question of every connection properly. The [fault] shows in or after that answer, or in the second one.
private final class PieceServer: @unchecked Sendable {
    static let song = Data((0..<3000).map { UInt8(truncatingIfNeeded: $0 &* 31 &+ $0 >> 8) })
    private let fault: StrictMediaConnectionTests.Fault
    private let listener: NWListener
    private let queue = DispatchQueue(label: "com.legitimateapps.dulcet.tests.pieces")
    private var opened = 0
    private var asked = 0
    var connections: Int { queue.sync { opened } }
    var url: URL { URL(string: "http://127.0.0.1:\(listener.port!.rawValue)/rest/stream.view")! }

    init(fault: StrictMediaConnectionTests.Fault) throws {
        self.fault = fault
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        listener = try NWListener(using: parameters)
        let ready = DispatchSemaphore(value: 0)
        listener.stateUpdateHandler = { if case .ready = $0 { ready.signal() } }
        listener.newConnectionHandler = { [weak self] connection in
            guard let self else { return }
            opened += 1
            connection.start(queue: queue)
            answer(connection, isFirst: true)
        }
        listener.start(queue: queue)
        guard ready.wait(timeout: .now() + 5) == .success else { throw URLError(.cannotConnectToHost) }
    }
    func stop() { listener.cancel() }

    private func answer(_ connection: NWConnection, isFirst: Bool) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { [weak self] data, _, _, _ in
            guard let self, let data, let first = String(decoding: data, as: UTF8.self)
                .firstMatch(of: /bytes=(\d+)-/).flatMap({ Int($0.1) }) else { return }
            var reply = piece(first)
            switch fault {
            case .none: break
            case .cancelled:
                asked += 1
                if asked % 2 == 1 { connection.send(content: reply.prefix(300), completion: .idempotent); return }
            case .closesUnsaid: connection.send(content: reply, contentContext: .finalMessage, isComplete: true, completion: .idempotent); return
            case .saysClose: reply = piece(first, extra: "Connection: close\r\n")
            case .strayBytes: reply += piece(0)
            case .otherPiece: if !isFirst { reply = piece(0) }
            // Not 429: a busy server's word counts on any connection.
            case .refusal: if !isFirst { reply = Data("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".utf8) }
            case .wholeFile: if !isFirst { reply = Data("HTTP/1.1 200 OK\r\nContent-Length: 3000\r\n\r\n".utf8) + Self.song }
            case .silence: if !isFirst { return }
            }
            connection.send(content: reply, completion: .idempotent)
            answer(connection, isFirst: false)
        }
    }

    private func piece(_ first: Int, extra: String = "") -> Data {
        Data("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes \(first)-\(first + 999)/3000\r\nContent-Length: 1000\r\n\(extra)\r\n".utf8)
            + Self.song[first..<(first + 1000)]
    }
}
