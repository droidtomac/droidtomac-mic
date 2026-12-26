import Combine
import DroidToMacMacOS
import Foundation

// MARK: - Domain Models

enum ReceiverState: UInt32, Equatable, Sendable {
    case idle = 0
    case listening = 1
    case connected = 2
    case error = 3

    init(rawState: UInt32) {
        self = ReceiverState(rawValue: rawState) ?? .error
    }
}

struct OutputDevice: Identifiable, Equatable, Hashable, Sendable {
    let name: String
    let isBlackHole: Bool
    let isDefault: Bool

    var id: String { name }
}

struct TelemetrySnapshot: Equatable, Sendable {
    var state: ReceiverState = .idle
    var boundPort: UInt16 = 0
    var muted: Bool = false
    var gain: Float = 1.0
    var rms: Float = 0.0
    var peak: Float = 0.0
    var rmsDbfs: Float = -96.0
    var peakDbfs: Float = -96.0
    var packetsReceived: UInt64 = 0
    var packetsLost: UInt64 = 0
    var packetsReordered: UInt64 = 0
    var audioUnderruns: UInt64 = 0
    var jitterMs: Float = 0.0
    var bufferMs: Float = 0.0
    var targetBufferMs: Float = 0.0
    var driftPpm: Int32 = 0
    var outputSampleRate: UInt32 = 0
    var outputChannels: UInt16 = 0
    var activeDevice: String = ""
    var peerAddr: String = ""
    var lastError: String = ""

    static let empty = TelemetrySnapshot()

    init() {}

    init(cStats: DroidToMacStats) {
        self.state = ReceiverState(rawState: cStats.state)
        self.boundPort = cStats.bound_port
        self.muted = cStats.muted != 0
        self.gain = cStats.gain
        self.rms = cStats.rms
        self.peak = cStats.peak
        self.rmsDbfs = cStats.rms_dbfs
        self.peakDbfs = cStats.peak_dbfs
        self.packetsReceived = cStats.packets_received
        self.packetsLost = cStats.packets_lost
        self.packetsReordered = cStats.packets_reordered
        self.audioUnderruns = cStats.audio_underruns
        self.jitterMs = cStats.jitter_ms
        self.bufferMs = cStats.buffer_ms
        self.targetBufferMs = cStats.target_buffer_ms
        self.driftPpm = cStats.drift_ppm
        self.outputSampleRate = cStats.output_sample_rate
        self.outputChannels = cStats.output_channels
        self.activeDevice = Self.decodeCString(cStats.active_device)
        self.peerAddr = Self.decodeCString(cStats.peer_addr)
        self.lastError = Self.decodeCString(cStats.last_error)
    }

    static func decodeCString<T>(_ tuple: T) -> String {
        withUnsafeBytes(of: tuple) { rawBuffer in
            let bytes = rawBuffer.bindMemory(to: UInt8.self)
            let length = bytes.firstIndex(of: 0) ?? bytes.count
            return String(decoding: bytes.prefix(length), as: UTF8.self)
        }
    }
}

enum DroidToMacBridgeError: LocalizedError, Equatable, Sendable {
    case nullPointer
    case invalidArgument
    case alreadyRunning
    case noBlackHole
    case deviceNotFound
    case audioInitFailed
    case networkError
    case internalError
    case unknown(Int32)

    init?(statusCode: Int32) {
        switch statusCode {
        case DROIDTOMAC_OK:
            return nil
        case DROIDTOMAC_ERR_NULL_PTR:
            self = .nullPointer
        case DROIDTOMAC_ERR_INVALID_ARG:
            self = .invalidArgument
        case DROIDTOMAC_ERR_ALREADY_RUNNING:
            self = .alreadyRunning
        case DROIDTOMAC_ERR_NO_BLACKHOLE:
            self = .noBlackHole
        case DROIDTOMAC_ERR_DEVICE_NOT_FOUND:
            self = .deviceNotFound
        case DROIDTOMAC_ERR_AUDIO_INIT:
            self = .audioInitFailed
        case DROIDTOMAC_ERR_NETWORK:
            self = .networkError
        case DROIDTOMAC_ERR_INTERNAL:
            self = .internalError
        default:
            self = .unknown(statusCode)
        }
    }

    var errorDescription: String? {
        switch self {
        case .nullPointer:
            return "Receiver engine is not initialized."
        case .invalidArgument:
            return "Invalid configuration parameter."
        case .alreadyRunning:
            return "Receiver is already listening."
        case .noBlackHole:
            return "BlackHole 2ch virtual audio driver was not found. Install or enable BlackHole 2ch to route DroidToMac Mic as a Mac microphone."
        case .deviceNotFound:
            return "Selected audio output device is no longer available."
        case .audioInitFailed:
            return "Could not open the CoreAudio output stream."
        case .networkError:
            return "Could not bind the local UDP listener socket."
        case .internalError:
            return "An internal receiver engine error occurred."
        case .unknown(let code):
            return "Unexpected receiver error (code \(code))."
        }
    }

    @MainActor
    var localizedMessage: String {
        switch self {
        case .nullPointer:
            return L10n.string("error.null_pointer")
        case .invalidArgument:
            return L10n.string("error.invalid_argument")
        case .alreadyRunning:
            return L10n.string("error.already_running")
        case .noBlackHole:
            return L10n.string("error.no_blackhole")
        case .deviceNotFound:
            return L10n.string("error.device_not_found")
        case .audioInitFailed:
            return L10n.string("error.audio_init_failed")
        case .networkError:
            return L10n.string("error.network_error")
        case .internalError:
            return L10n.string("error.internal_error")
        case .unknown(let code):
            return L10n.format("error.unknown_fmt", code)
        }
    }
}

// MARK: - RAII Handle Box

/// Owns the opaque Rust `DroidToMacHandle*` and guarantees `droidtomac_destroy` on deallocation.
private final class RawEngineHandle {
    let pointer: OpaquePointer

    init?() {
        guard let ptr = droidtomac_create() else {
            return nil
        }
        self.pointer = ptr
    }

    deinit {
        droidtomac_destroy(pointer)
    }
}

// MARK: - MainActor Observable Bridge

@MainActor
final class DroidToMacBridge: ObservableObject {
    static let blackHoleDefaultSelection = ""

    private enum BridgeErrorState: Equatable {
        case bridgeError(DroidToMacBridgeError)
        case engineInitFailed
        case engineUnavailable
        case raw(String)

        @MainActor
        var localizedMessage: String {
            switch self {
            case .bridgeError(let err):
                return err.localizedMessage
            case .engineInitFailed:
                return L10n.string("error.engine_init_failed")
            case .engineUnavailable:
                return L10n.string("error.engine_unavailable")
            case .raw(let message):
                return message
            }
        }
    }

    @Published private(set) var stats: TelemetrySnapshot = .empty
    @Published private(set) var outputDevices: [OutputDevice] = []
    @Published var selectedDeviceName: String = DroidToMacBridge.blackHoleDefaultSelection
    @Published private(set) var isBlackHoleMissing: Bool = false
    @Published private var errorState: BridgeErrorState?
    @Published private(set) var isMuted: Bool = false
    @Published private(set) var gain: Double = 1.0
    @Published private(set) var localIPAddress: String = "127.0.0.1"
    @Published private(set) var bonjourPublished: Bool = false
    @Published private(set) var bonjourServiceName: String = ""
    @Published private(set) var bonjourError: String?

    /// Smoothed meter values for responsive 25 Hz UI animation.
    @Published private(set) var smoothedRms: Float = 0.0
    @Published private(set) var heldPeak: Float = 0.0
    @Published private(set) var meterPhase: Double = 0.0
    @Published private(set) var sessionElapsedSeconds: Int = 0

    private let engine: RawEngineHandle?
    private let bonjour = BonjourAdvertiser()
    private var pollTimer: Timer?
    private var isPopoverOpen: Bool = false
    private var peakHoldFrames: Int = 0
    private var connectedSince: Date?

    var isRunning: Bool {
        stats.state == .listening || stats.state == .connected
    }

    var isConnected: Bool {
        stats.state == .connected
    }

    var selectedDevice: OutputDevice? {
        outputDevices.first { $0.name == selectedDeviceName }
    }

    var hasBlackHoleDevice: Bool {
        outputDevices.contains { $0.isBlackHole }
    }

    /// True when the user explicitly chose a non-BlackHole output device (e.g. speakers).
    var isNonBlackHoleSelected: Bool {
        guard !selectedDeviceName.isEmpty else { return false }
        if let dev = selectedDevice {
            return !dev.isBlackHole
        }
        return !selectedDeviceName.lowercased().contains("blackhole")
    }

    var errorMessage: String? {
        errorState?.localizedMessage
    }

    var listeningEndpoint: String {
        guard stats.boundPort > 0 else { return L10n.string("connection.not_listening") }
        return "\(localIPAddress):\(stats.boundPort)"
    }

    var formattedSessionDuration: String {
        let mins = sessionElapsedSeconds / 60
        let secs = sessionElapsedSeconds % 60
        return String(format: "%02d:%02d", mins, secs)
    }

    var activeDeviceDisplayName: String {
        if !stats.activeDevice.isEmpty {
            return stats.activeDevice
        }
        if !selectedDeviceName.isEmpty {
            return selectedDeviceName
        }
        return "BlackHole 2ch"
    }

    /// Clean peer identifier for consumer-facing UI (strips ephemeral UDP source port when present).
    var connectedPeerDisplay: String {
        let raw = stats.peerAddr.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !raw.isEmpty else { return "" }
        if raw.hasPrefix("["), let endBracket = raw.firstIndex(of: "]") {
            return String(raw[raw.index(after: raw.startIndex)..<endBracket])
        }
        if let lastColon = raw.lastIndex(of: ":"), raw.firstIndex(of: ":") == lastColon {
            return String(raw[..<lastColon])
        }
        return raw
    }

    var statusLabel: String {
        if isBlackHoleMissing {
            return L10n.string("status.blackhole_missing")
        }
        if isRunning && isMuted {
            return L10n.string("status.muted")
        }
        switch stats.state {
        case .idle:
            return L10n.string("status.stopped")
        case .listening:
            return L10n.string("status.listening")
        case .connected:
            return L10n.string("status.connected")
        case .error:
            return L10n.string("status.error")
        }
    }

    init() {
        self.engine = RawEngineHandle()
        if self.engine == nil {
            self.errorState = .engineInitFailed
        }

        self.bonjour.onStateChange = { [weak self] published, name, error in
            guard let self else { return }
            self.bonjourPublished = published
            self.bonjourServiceName = name
            self.bonjourError = error
        }

        refreshNetworkInfo()
        refreshOutputDevices(preserveExplicitSelection: false)
        pollStatsOnce()
    }

    deinit {
        pollTimer?.invalidate()
    }

    // MARK: - Lifecycle

    func startListening(port: UInt16 = 0) {
        guard let engine else {
            errorState = .engineUnavailable
            return
        }

        refreshNetworkInfo()
        refreshOutputDevices(preserveExplicitSelection: true)

        // Strict BlackHole default: pass NULL unless the user explicitly selected a device
        let rc: Int32
        if selectedDeviceName.isEmpty {
            rc = droidtomac_start(engine.pointer, port, nil)
        } else {
            rc = selectedDeviceName.withCString { cStr in
                droidtomac_start(engine.pointer, port, cStr)
            }
        }

        if let err = DroidToMacBridgeError(statusCode: rc) {
            if err == .alreadyRunning {
                pollStatsOnce()
                return
            }
            handleBridgeError(err)
            bonjour.stop()
            pollStatsOnce()
            updatePollingSchedule()
            return
        }

        isBlackHoleMissing = false
        errorState = nil

        // Sync mute/gain state into engine
        _ = droidtomac_set_mute(engine.pointer, isMuted)
        _ = droidtomac_set_gain(engine.pointer, Float(gain))

        let boundPort = droidtomac_get_bound_port(engine.pointer)
        if boundPort > 0 {
            bonjour.start(port: boundPort)
        }

        pollStatsOnce()
        updatePollingSchedule()
    }

    func stopListening() {
        bonjour.stop()
        if let engine {
            _ = droidtomac_stop(engine.pointer)
        }
        smoothedRms = 0
        heldPeak = 0
        peakHoldFrames = 0
        connectedSince = nil
        if sessionElapsedSeconds != 0 {
            sessionElapsedSeconds = 0
        }
        if !isBlackHoleMissing {
            errorState = nil
        }
        pollStatsOnce()
        updatePollingSchedule()
    }

    func toggleListening() {
        if isRunning {
            stopListening()
        } else {
            startListening()
        }
    }

    /// Re-scans CoreAudio devices, resets to BlackHole 2ch if available, and starts listening.
    func retryBlackHoleAndStart() {
        refreshOutputDevices(preserveExplicitSelection: false)
        if !hasBlackHoleDevice {
            selectedDeviceName = Self.blackHoleDefaultSelection
        }
        isBlackHoleMissing = false
        errorState = nil
        startListening()
    }

    // MARK: - Real-Time Controls

    func setMuted(_ muted: Bool) {
        isMuted = muted
        guard let engine else { return }
        let rc = droidtomac_set_mute(engine.pointer, muted)
        if let err = DroidToMacBridgeError(statusCode: rc) {
            errorState = .bridgeError(err)
        }
        pollStatsOnce()
    }

    func toggleMute() {
        setMuted(!isMuted)
    }

    func setGain(_ newGain: Double) {
        let clamped = min(max(newGain, 0.0), 2.0)
        gain = clamped
        guard let engine else { return }
        let rc = droidtomac_set_gain(engine.pointer, Float(clamped))
        if let err = DroidToMacBridgeError(statusCode: rc) {
            errorState = .bridgeError(err)
        }
    }

    func selectOutputDevice(_ deviceName: String) {
        let previous = selectedDeviceName
        selectedDeviceName = deviceName

        guard let engine else { return }
        let rc: Int32
        if deviceName.isEmpty {
            rc = droidtomac_set_output_device(engine.pointer, nil)
        } else {
            rc = deviceName.withCString { cStr in
                droidtomac_set_output_device(engine.pointer, cStr)
            }
        }

        if let err = DroidToMacBridgeError(statusCode: rc) {
            handleBridgeError(err)
            if err != .noBlackHole {
                selectedDeviceName = previous
            }
        } else {
            if !deviceName.isEmpty || hasBlackHoleDevice {
                isBlackHoleMissing = false
                errorState = nil
            }
        }
        pollStatsOnce()
    }

    // MARK: - Device & Network Discovery

    func refreshOutputDevices(preserveExplicitSelection: Bool = true) {
        var cList = DroidToMacDeviceList(devices: nil, count: 0)
        let rc = droidtomac_list_output_devices(&cList)
        defer { droidtomac_free_device_list(&cList) }

        guard rc == DROIDTOMAC_OK else {
            if let err = DroidToMacBridgeError(statusCode: rc) {
                errorState = .bridgeError(err)
            }
            return
        }

        var parsed: [OutputDevice] = []
        if let base = cList.devices, cList.count > 0 {
            let buffer = UnsafeBufferPointer(start: base, count: cList.count)
            parsed.reserveCapacity(buffer.count)
            for item in buffer {
                let name = TelemetrySnapshot.decodeCString(item.name)
                if !name.isEmpty {
                    parsed.append(
                        OutputDevice(
                            name: name,
                            isBlackHole: item.is_blackhole,
                            isDefault: item.is_default
                        )
                    )
                }
            }
        }

        // Put BlackHole devices first for quick access while preserving order otherwise
        let sortedDevices = parsed.sorted { lhs, rhs in
            if lhs.isBlackHole != rhs.isBlackHole {
                return lhs.isBlackHole
            }
            return lhs.name.localizedCaseInsensitiveCompare(rhs.name) == .orderedAscending
        }
        if sortedDevices != outputDevices {
            outputDevices = sortedDevices
        }

        let preferredBlackHole = preferredBlackHoleDevice(in: sortedDevices)

        if preserveExplicitSelection,
           !selectedDeviceName.isEmpty,
           sortedDevices.contains(where: { $0.name == selectedDeviceName }) {
            // Keep the user's still-valid explicit choice without churning @Published state
            return
        }

        // Strictly default to BlackHole 2ch (never auto-select built-in speakers)
        if let bh = preferredBlackHole {
            if selectedDeviceName != bh.name {
                selectedDeviceName = bh.name
            }
            if isBlackHoleMissing {
                isBlackHoleMissing = false
            }
        } else if selectedDeviceName != Self.blackHoleDefaultSelection {
            selectedDeviceName = Self.blackHoleDefaultSelection
        }
    }

    func refreshNetworkInfo() {
        let nextIP = NetworkUtils.localIPv4Address() ?? "127.0.0.1"
        if localIPAddress != nextIP {
            localIPAddress = nextIP
        }
    }

    // MARK: - Polling

    func setPopoverOpen(_ open: Bool) {
        isPopoverOpen = open
        if open {
            refreshNetworkInfo()
            refreshOutputDevices(preserveExplicitSelection: true)
            pollStatsOnce()
        }
        updatePollingSchedule()
    }

    func pollStatsOnce() {
        guard let engine else { return }
        var raw = DroidToMacStats()
        let rc = droidtomac_get_stats(engine.pointer, &raw)
        guard rc == DROIDTOMAC_OK else { return }

        let snapshot = TelemetrySnapshot(cStats: raw)
        if stats != snapshot {
            stats = snapshot
        }
        if isMuted != snapshot.muted {
            isMuted = snapshot.muted
        }

        if snapshot.state == .connected {
            let start = connectedSince ?? Date()
            if connectedSince == nil {
                connectedSince = start
            }
            let elapsed = max(0, Int(Date().timeIntervalSince(start)))
            if elapsed != sessionElapsedSeconds {
                sessionElapsedSeconds = elapsed
            }
            if isPopoverOpen && !snapshot.muted {
                meterPhase += 0.04
            }
        } else {
            if connectedSince != nil {
                connectedSince = nil
            }
            if sessionElapsedSeconds != 0 {
                sessionElapsedSeconds = 0
            }
        }

        // Smooth RMS & peak-hold for crisp meter rendering
        let targetRms: Float = (snapshot.state == .connected && !snapshot.muted) ? snapshot.rms : 0.0
        let targetPeak: Float = (snapshot.state == .connected && !snapshot.muted) ? snapshot.peak : 0.0

        var nextRms = smoothedRms
        if targetRms >= nextRms {
            nextRms = nextRms * 0.35 + targetRms * 0.65
        } else {
            nextRms = nextRms * 0.78 + targetRms * 0.22
            if nextRms < 0.001 { nextRms = 0 }
        }
        if nextRms != smoothedRms {
            smoothedRms = nextRms
        }

        var nextPeak = heldPeak
        if targetPeak >= nextPeak {
            nextPeak = targetPeak
            peakHoldFrames = 14 // ~560 ms hold at 25 Hz
        } else if peakHoldFrames > 0 {
            peakHoldFrames -= 1
        } else {
            nextPeak = max(targetPeak, nextPeak * 0.88 - 0.005)
            if nextPeak < 0.001 { nextPeak = 0 }
        }
        if nextPeak != heldPeak {
            heldPeak = nextPeak
        }

        if snapshot.state == .error && !snapshot.lastError.isEmpty {
            if snapshot.lastError.localizedCaseInsensitiveContains("blackhole") {
                isBlackHoleMissing = true
            }
            if errorState == nil {
                errorState = .raw(snapshot.lastError)
            }
        }
    }

    private func updatePollingSchedule() {
        pollTimer?.invalidate()
        pollTimer = nil

        let interval: TimeInterval?
        if isPopoverOpen {
            interval = 0.04 // 25 Hz while popover is open for smooth level meter
        } else if isRunning {
            interval = 0.50 // 2 Hz in background to keep status bar icon accurate
        } else {
            interval = nil
        }

        guard let interval else { return }

        let timer = Timer(timeInterval: interval, repeats: true) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.pollStatsOnce()
            }
        }
        RunLoop.main.add(timer, forMode: .common)
        pollTimer = timer
    }

    private func preferredBlackHoleDevice(in devices: [OutputDevice]) -> OutputDevice? {
        if let exact = devices.first(where: { $0.name.caseInsensitiveCompare("BlackHole 2ch") == .orderedSame }) {
            return exact
        }
        return devices.first(where: { $0.isBlackHole })
    }

    private func handleBridgeError(_ err: DroidToMacBridgeError) {
        if err == .noBlackHole {
            isBlackHoleMissing = true
        }
        errorState = .bridgeError(err)
    }
}
