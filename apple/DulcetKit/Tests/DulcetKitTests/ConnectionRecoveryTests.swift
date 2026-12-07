import Testing
@testable import DulcetKit

@Test func httpAdoptedAccountVerifiesThroughItsAdmittedHTTPSInsteadOfItsFrozenAnchor() {
    let owner = DulcetConnectionOwnership(accountID: "fixture", anchorURL: "http://legacy.example.test/music",
        username: "listener", serverIdentity: "lineage")
    let home = DulcetConnectionRow(id: "home", address: "https://home.example.test/music", label: nil,
        verifiedAtEnrollment: true, removed: false, selected: true)
    let remote = DulcetConnectionRow(id: "remote", address: "https://remote.example.test/music", label: nil,
        verifiedAtEnrollment: true, removed: false, selected: false)
    let adopted = DulcetConnectionsState(ownership: owner, routes: [remote, home], enrolled: true, canUpgrade: true)
    #expect(adopted.verificationAddress == home.address)
    #expect(adopted.ownership == owner)
    let removedHome = DulcetConnectionRow(id: home.id, address: home.address, label: nil,
        verifiedAtEnrollment: false, removed: true, selected: false)
    let offline = DulcetConnectionsState(ownership: owner, routes: [removedHome, remote], enrolled: true, canUpgrade: true)
    #expect(offline.verificationAddress == remote.address)
    #expect(!offline.routes.contains { $0.selected })
    #expect(offline.ownership == owner)
    let removedAll = DulcetConnectionsState(ownership: owner, routes: [removedHome], enrolled: true, canUpgrade: true)
    #expect(removedAll.verificationAddress == nil)
}

@Test func unverifiedOrRemovedAndHTTPAddressesCannotBecomeAppleVerificationSources() {
    let owner = DulcetConnectionOwnership(accountID: "fixture", anchorURL: "http://legacy.example.test/music",
        username: "listener", serverIdentity: "lineage")
    let routes = [
        DulcetConnectionRow(id: "bad", address: "https://unverified.example.test", label: nil, verifiedAtEnrollment: false, removed: false, selected: true),
        DulcetConnectionRow(id: "removed", address: "https://removed.example.test", label: nil, verifiedAtEnrollment: true, removed: true, selected: false),
        DulcetConnectionRow(id: "http", address: owner.anchorURL, label: nil, verifiedAtEnrollment: true, removed: false, selected: false),
    ]
    #expect(DulcetConnectionsState(ownership: owner, routes: routes, enrolled: true, canUpgrade: true).verificationAddress == nil)
}


@Test func actualConnectionCheckOverridesHistoricEnrollmentWithoutChangingItsAddress() {
    let unavailable = DulcetConnectionRow(id: "home", address: "https://home.example.test/music", label: "Home",
        verifiedAtEnrollment: true, removed: false, selected: false, checkResult: "Unavailable")
    let foreign = DulcetConnectionRow(id: "remote", address: "https://remote.example.test/music", label: "Remote",
        verifiedAtEnrollment: true, removed: false, selected: false, checkResult: "DifferentServer")
    let ready = DulcetConnectionRow(id: "tunnel", address: "https://tunnel.example.test/music", label: "Tunnel",
        verifiedAtEnrollment: true, removed: false, selected: true, checkResult: "Ready")
    #expect(unavailable.statusText == DulcetStrings.connectionUnavailable)
    #expect(foreign.statusText == DulcetStrings.connectionDifferentServer)
    #expect(ready.statusText == DulcetStrings.connectionCurrentHTTPS)
    #expect(unavailable.address == "https://home.example.test/music")
    #expect(unavailable.checkedAt == nil, "An unrecorded check cannot invent a wall time")
}

@Test func runtimeAdmissionCanVerifyThroughAnInitiallyUnreachableDirectoryRouteWithoutInventingEnrollmentHistory() {
    let owner = DulcetConnectionOwnership(accountID: "fixture", anchorURL: "http://legacy.example.test/music",
        username: "listener", serverIdentity: "lineage")
    let admitted = DulcetConnectionRow(id: "private", address: "https://private.example.test/music", label: nil,
        verifiedAtEnrollment: false, removed: false, selected: true, checkResult: "Ready")
    let state = DulcetConnectionsState(ownership: owner, routes: [admitted], enrolled: true, canUpgrade: true)
    #expect(state.verificationAddress == admitted.address)
    #expect(admitted.statusText == DulcetStrings.connectionCurrentHTTPS)
    #expect(!admitted.verifiedAtEnrollment)
    #expect(admitted.checkedAt == nil, "Runtime selection cannot invent an enrollment timestamp")
    let observed = DulcetConnectionRow(id: "private", address: admitted.address, label: nil,
        verifiedAtEnrollment: false, removed: false, selected: false, checkResult: "Ready")
    #expect(observed.statusText == DulcetStrings.connectionVerifiedHTTPS)
    #expect(state.ownership == owner)
}

@Test func manualHomeAwayRowStatusDescribesLocalHttpSpecificCausesAndTailscale() {
    let localCurrent = DulcetConnectionRow(
        id: "home", address: "http://192.168.1.50:4533", label: "Home",
        verifiedAtEnrollment: true, removed: false, selected: true, checkResult: "Ready"
    )
    let localReady = DulcetConnectionRow(
        id: "home", address: "http://192.168.1.50:4533", label: "Home",
        verifiedAtEnrollment: true, removed: false, selected: false, checkResult: "Ready"
    )
    let timedOut = DulcetConnectionRow(
        id: "home", address: "https://home.example.test", label: "Home",
        verifiedAtEnrollment: false, removed: false, selected: false,
        checkResult: "Unavailable", checkErrorKind: "timeout"
    )
    let badTls = DulcetConnectionRow(
        id: "away", address: "https://away.example.test", label: "Away",
        verifiedAtEnrollment: false, removed: false, selected: false,
        checkResult: "Unavailable", checkErrorKind: "tlsUntrusted"
    )
    let proxyPage = DulcetConnectionRow(
        id: "away", address: "https://music.my-tailnet.ts.net", label: "Away",
        verifiedAtEnrollment: false, removed: false, selected: false,
        checkResult: "Unavailable", checkErrorKind: "notSubsonic"
    )
    #expect(localCurrent.statusText == DulcetStrings.connectionCurrentLocal)
    #expect(localReady.statusText == DulcetStrings.connectionVerifiedLocal)
    #expect(timedOut.statusText == DulcetStrings.connectionFailureTimeout)
    #expect(badTls.statusText == DulcetStrings.connectionFailureTls)
    #expect(proxyPage.statusText == DulcetStrings.connectionFailureNotSubsonic)
    #expect(proxyPage.isTailscaleAddress)
    #expect(!badTls.isTailscaleAddress)

    let owner = DulcetConnectionOwnership(
        accountID: "navidrome-1",
        anchorURL: "https://home.example.test",
        username: "listener",
        serverIdentity: #"["navidrome",""]"#
    )
    #expect(!owner.hasDulcetLineage)
    let dulcetOwner = DulcetConnectionOwnership(
        accountID: "dulcet-1",
        anchorURL: "https://home.example.test",
        username: "listener",
        serverIdentity: #"["dulcet","instance-uuid-123"]"#
    )
    #expect(dulcetOwner.hasDulcetLineage)

    let manualState = DulcetConnectionsState(
        ownership: owner,
        routes: [localReady, DulcetConnectionRow(id: "away", address: "https://away.example.test", label: "Away", verifiedAtEnrollment: true, removed: false, selected: true, checkResult: "Ready")],
        enrolled: true,
        canUpgrade: false,
        isManual: true
    )
    #expect(manualState.isManual)
    #expect(!manualState.isServerDirectory)
    #expect(manualState.activeRouteDisplayName == "Away")
    #expect(manualState.verificationAddress == "https://away.example.test")
}

@Test func networkPathStateSeparatesCellularFromWiFiLowDataModeAndUnsatisfiedHandoffs() {
    let cellular = DulcetNetworkPathState(
        isReachable: true, isExpensive: true, isConstrained: false,
        usesWiFi: false, usesCellular: true, usesWired: false, generation: 1
    )
    let hotspot = DulcetNetworkPathState(
        isReachable: true, isExpensive: true, isConstrained: false,
        usesWiFi: true, usesCellular: false, usesWired: false, generation: 2
    )
    let wifiLowDataMode = DulcetNetworkPathState(
        isReachable: true, isExpensive: false, isConstrained: true,
        usesWiFi: true, usesCellular: false, usesWired: false, generation: 3
    )
    let normalWiFi = DulcetNetworkPathState(
        isReachable: true, isExpensive: false, isConstrained: false,
        usesWiFi: true, usesCellular: false, usesWired: false, generation: 4
    )
    let transientUnsatisfied = DulcetNetworkPathState(
        isReachable: false, isExpensive: true, isConstrained: true,
        usesWiFi: false, usesCellular: true, usesWired: false, generation: 5
    )

    #expect(cellular.isMeteredForDownloads, "Cellular must hold automatic downloads for Wi-Fi")
    #expect(hotspot.isMeteredForDownloads, "Personal Hotspot (expensive Wi-Fi) must hold automatic downloads")
    #expect(!wifiLowDataMode.isMeteredForDownloads, "Wi-Fi with Low Data Mode must never trap downloads as Waiting for Wi-Fi")
    #expect(!normalWiFi.isMeteredForDownloads)
    #expect(!transientUnsatisfied.isMeteredForDownloads, "Transient unsatisfied paths must not misclassify network cost")
}

@Test func tracksToDownloadIncludesWaitingForWiFiSoDownloadNowPromotesThem() {
    func track(_ id: String) -> DulcetTrack {
        DulcetTrack(
            id: DulcetProviderItemID(providerInstanceID: "srv", rawID: id),
            title: "Track \(id)",
            credits: [],
            albumTitle: "Album",
            duration: nil,
            mediaSourceID: nil,
            artwork: .init(seed: id, palette: .indigoCoral)
        )
    }
    let waiting = track("t1")
    let downloaded = track("t2")
    let queued = track("t3")
    let states: [String: DulcetDownloadState] = [
        "t1": .waitingForWiFi,
        "t2": .downloaded,
        "t3": .queued,
    ]
    let candidates = DulcetPresentationStore.tracksToDownload([waiting, downloaded, queued]) {
        states[$0.id.rawID] ?? .notDownloaded
    }
    #expect(candidates.map(\.id.rawID) == ["t1"])
}
