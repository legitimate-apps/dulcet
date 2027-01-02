import Testing
@testable import DulcetKit

// The route the library depends on (§16.14): a path report that differs only in an interface the
// path does not use is the same route, so a cellular interface blinking beside working Wi-Fi does
// not count as a change, and the library is not reconnected for it.

@Test
func aRouteKeyIgnoresInterfacesThePathDoesNotUse() {
    func key(
        status: DulcetRouteKey.Status = .satisfied,
        available: [(type: String, name: String)] = [("wifi", "en0")],
        uses: Set<String> = ["wifi"],
        constrained: Bool = false,
        expensive: Bool = false,
        gateways: [String] = ["10.0.0.1:0"]
    ) -> DulcetRouteKey {
        DulcetRouteKey(
            status: status,
            availableInterfaces: available.map {
                DulcetRouteKey.Interface(kind: DulcetRouteKey.Interface.Kind(rawValue: $0.type)!, name: $0.name)
            },
            usesInterfaceKind: { uses.contains($0.rawValue) },
            isConstrained: constrained,
            isExpensive: expensive,
            gateways: gateways)
    }
    let wifi = key()
    #expect(wifi == key(available: [("wifi", "en0"), ("cellular", "pdp_ip0")]),
            "an available-but-unused cellular interface is not a different route")
    #expect(wifi == key(available: [("wifi", "en0"), ("wifi", "en0")]),
            "the system listing one interface twice is not a different route")
    #expect(wifi != key(gateways: ["10.0.0.2:0"]), "another gateway is another route")
    #expect(wifi != key(available: [("wifi", "en1")]), "another interface of the same kind is another route")
    #expect(wifi != key(available: [("cellular", "pdp_ip0")], uses: ["cellular"]),
            "Wi-Fi to cellular is another route")
    #expect(wifi != key(status: .unsatisfied), "the route's status is part of it")
    #expect(wifi != key(constrained: true), "Low Data Mode is part of it")
    #expect(wifi != key(expensive: true), "a metered path is part of it")
    #expect(wifi.isSameNetwork(as: key(gateways: ["10.0.0.1:0", "fe80::1:0"])), "its IPv6 router speaking up is the same network")
    #expect(!wifi.isSameNetwork(as: key(gateways: ["10.0.0.2:0"])), "what another Wi-Fi carried says nothing")
    #expect(!wifi.isSameNetwork(as: key(available: [("cellular", "pdp_ip0")], uses: ["cellular"], gateways: [])))
}
