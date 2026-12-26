import Foundation

/// Publishes the `_droidtomac._udp.` Bonjour service matching `docs/PROTOCOL.md`.
@MainActor
final class BonjourAdvertiser: NSObject {
    static let serviceType = "_droidtomac._udp."
    static let serviceDomain = "local."

    private var service: NetService?
    private(set) var isPublished: Bool = false
    private(set) var publishedName: String = ""
    private(set) var lastError: String?

    var onStateChange: ((Bool, String, String?) -> Void)?

    /// Builds the protocol v1 TXT record dictionary per `docs/PROTOCOL.md`.
    static func makeTXTRecordDictionary(
        displayName: String,
        macIdHex: String,
        sampleRate: Int = 48_000,
        channels: Int = 1,
        frameSamples: Int = 480
    ) -> [String: Data] {
        let normalizedMacId = macIdHex.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        var entries: [String: String] = [
            "v": "1",
            "sr": "\(sampleRate)",
            "ch": "\(channels)",
            "frame": "\(frameSamples)",
            "proto": "pcm16le",
            "name": displayName,
        ]
        if !normalizedMacId.isEmpty {
            entries["id"] = normalizedMacId
        }
        var dict: [String: Data] = [:]
        for (key, value) in entries {
            dict[key] = Data(value.utf8)
        }
        return dict
    }

    static func encodeTXTRecord(
        displayName: String,
        macIdHex: String,
        sampleRate: Int = 48_000,
        channels: Int = 1,
        frameSamples: Int = 480
    ) -> Data {
        let dict = makeTXTRecordDictionary(
            displayName: displayName,
            macIdHex: macIdHex,
            sampleRate: sampleRate,
            channels: channels,
            frameSamples: frameSamples
        )
        return NetService.data(fromTXTRecord: dict)
    }

    func start(port: UInt16, macIdHex: String, displayName: String? = nil) {
        stop()

        guard port > 0 else {
            lastError = "Cannot advertise Bonjour on port 0."
            onStateChange?(false, "", lastError)
            return
        }

        let resolvedName = (displayName?.trimmingCharacters(in: .whitespacesAndNewlines))
            .flatMap { $0.isEmpty ? nil : $0 } ?? NetworkUtils.computerDisplayName()

        let netService = NetService(
            domain: Self.serviceDomain,
            type: Self.serviceType,
            name: resolvedName,
            port: Int32(port)
        )
        netService.delegate = self

        let txtData = Self.encodeTXTRecord(displayName: resolvedName, macIdHex: macIdHex)
        netService.setTXTRecord(txtData)
        netService.schedule(in: .main, forMode: .common)
        netService.publish()

        self.service = netService
        self.publishedName = resolvedName
        self.lastError = nil
    }

    func stop() {
        if let existing = service {
            existing.delegate = nil
            existing.stop()
            existing.remove(from: .main, forMode: .common)
            service = nil
        }
        if isPublished || !publishedName.isEmpty || lastError != nil {
            isPublished = false
            publishedName = ""
            lastError = nil
            onStateChange?(false, "", nil)
        }
    }

    deinit {
        if let existing = service {
            existing.delegate = nil
            existing.stop()
        }
    }
}

extension BonjourAdvertiser: NetServiceDelegate {
    nonisolated func netServiceDidPublish(_ sender: NetService) {
        let name = sender.name
        Task { @MainActor [weak self] in
            guard let self else { return }
            self.isPublished = true
            self.publishedName = name
            self.lastError = nil
            self.onStateChange?(true, name, nil)
        }
    }

    nonisolated func netService(_ sender: NetService, didNotPublish errorDict: [String: NSNumber]) {
        let code = errorDict[NetService.errorCode]?.intValue ?? -1
        Task { @MainActor [weak self] in
            guard let self else { return }
            self.isPublished = false
            self.lastError = "Bonjour publish failed (code \(code))"
            self.onStateChange?(false, self.publishedName, self.lastError)
        }
    }

    nonisolated func netServiceDidStop(_ sender: NetService) {
        Task { @MainActor [weak self] in
            guard let self else { return }
            self.isPublished = false
            self.onStateChange?(false, "", self.lastError)
        }
    }
}
