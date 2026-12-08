import Foundation

/// The part of a network path report the library depends on (§16.14): the route Dulcet sends
/// over, not every interface the system happens to list.
///
/// `NWPath` reports a path on every interface event, and a phone with Wi-Fi up and a cellular
/// interface that cannot carry data still reports several updates each time that interface
/// blinks — all with the same route. Comparing whole paths made each blink a topology change and
/// a handoff, so the reader reconnected and rebuilt its snapshot for a network that never
/// changed. This value compares only what the route is: its status, the interface kinds and
/// names the path uses (an interface merely available beside it is not used), whether it is
/// constrained or expensive, and its gateways. A real Wi-Fi to other-Wi-Fi move (another
/// gateway, another interface) and Wi-Fi to cellular still differ, so mid-track recovery keeps
/// seeing the change it depends on.
public struct DulcetRouteKey: Equatable, Sendable {
    public enum Status: Sendable, Hashable {
        case satisfied
        case unsatisfied
        case requiresConnection
        case unknown
    }

    public struct Interface: Hashable, Sendable {
        public enum Kind: String, Sendable, Hashable, CaseIterable {
            case wifi
            case wiredEthernet
            case cellular
            case loopback
            case other
        }

        public let kind: Kind
        public let name: String

        public init(kind: Kind, name: String) {
            self.kind = kind
            self.name = name
        }
    }

    public let status: Status
    /// The kinds of interface the path may send over.
    public let usedInterfaceKinds: Set<Interface.Kind>
    /// The names of the listed interfaces the path uses, deduplicated and sorted: the system can
    /// list one interface twice, and lists them in order of preference, neither of which is a
    /// change of route.
    public let usedInterfaceNames: [String]
    public let isConstrained: Bool
    public let isExpensive: Bool
    /// The gateways, sorted, so the same set in another order is the same route.
    public let gateways: [String]

    /// Builds the key from what a path says about itself. `usesInterfaceKind` is the path's own
    /// answer (`usesInterfaceType(_:)` on Apple); `availableInterfaces` is every interface it
    /// lists, used or not.
    public init(
        status: Status,
        availableInterfaces: [Interface],
        usesInterfaceKind: (Interface.Kind) -> Bool,
        isConstrained: Bool,
        isExpensive: Bool,
        gateways: [String]
    ) {
        self.status = status
        let usedKinds = Set(Interface.Kind.allCases.filter(usesInterfaceKind))
        usedInterfaceKinds = usedKinds
        usedInterfaceNames = Set(availableInterfaces.filter { usedKinds.contains($0.kind) }.map(\.name)).sorted()
        self.isConstrained = isConstrained
        self.isExpensive = isExpensive
        self.gateways = gateways.sorted()
    }
}
