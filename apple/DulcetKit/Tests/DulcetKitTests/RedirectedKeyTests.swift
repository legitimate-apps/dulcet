import Foundation
import Testing
import DulcetKit

@Test func aDevicesKeyFollowsARedirectOnlyOnItsOwnServer() throws {
    func after(_ from: String, _ to: String) throws -> String? {
        var original = URLRequest(url: try #require(URL(string: from)))
        original.setValue("Bearer key", forHTTPHeaderField: "Authorization")
        var next = URLRequest(url: try #require(URL(string: to)))
        #expect(next.keepingAuthorization(of: original).value(forHTTPHeaderField: "Range") == nil)
        // Whoever built the request may have copied the header along.
        next.setValue("Bearer key", forHTTPHeaderField: "Authorization")
        return next.keepingAuthorization(of: original).value(forHTTPHeaderField: "Authorization")
    }
    #expect(try after("https://a.example/rest/stream", "https://A.example:443/other") == "Bearer key")
    #expect(try after("http://a.example/rest/stream", "https://a.example/rest/stream") == "Bearer key")
    #expect(try after("https://a.example/x", "http://a.example/x") == nil)
    #expect(try after("https://a.example/x", "https://b.example/x") == nil)
    #expect(try after("https://a.example/x", "https://a.example:8443/x") == nil)
    #expect(try after("https://a.example/x", "https://a.example.evil.example/x") == nil)
}
