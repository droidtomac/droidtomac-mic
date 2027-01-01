import Combine
import CoreAudio
import Foundation

/// Observes the macOS default audio input device and BlackHole 2ch availability in real time,
/// and provides a safe one-click switch for `kAudioHardwarePropertyDefaultInputDevice` ONLY
/// (never mutating the user's default output/speaker device).
@MainActor
final class SystemAudioInputMonitor: ObservableObject {
    @Published private(set) var currentDefaultInputName: String = ""
    @Published private(set) var isDefaultInputBlackHole: Bool = false
    @Published private(set) var blackHoleInputDeviceID: AudioDeviceID?
    private(set) var previousDefaultInputDeviceID: AudioDeviceID?

    private final class ListenerRegistration {
        private let queue = DispatchQueue(label: "com.droidtomac.mic.coreaudio-input-monitor")
        private var defaultInputAddress = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultInputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        private var devicesAddress = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDevices,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        private var defaultInputBlock: AudioObjectPropertyListenerBlock?
        private var devicesBlock: AudioObjectPropertyListenerBlock?

        init(onChange: @escaping @Sendable () -> Void) {
            let systemObject = AudioObjectID(kAudioObjectSystemObject)

            let defaultBlock: AudioObjectPropertyListenerBlock = { _, _ in
                onChange()
            }
            if AudioObjectAddPropertyListenerBlock(systemObject, &defaultInputAddress, queue, defaultBlock) == noErr {
                defaultInputBlock = defaultBlock
            }

            let listBlock: AudioObjectPropertyListenerBlock = { _, _ in
                onChange()
            }
            if AudioObjectAddPropertyListenerBlock(systemObject, &devicesAddress, queue, listBlock) == noErr {
                devicesBlock = listBlock
            }
        }

        deinit {
            let systemObject = AudioObjectID(kAudioObjectSystemObject)
            if let block = defaultInputBlock {
                AudioObjectRemovePropertyListenerBlock(systemObject, &defaultInputAddress, queue, block)
            }
            if let block = devicesBlock {
                AudioObjectRemovePropertyListenerBlock(systemObject, &devicesAddress, queue, block)
            }
        }
    }

    private var listenerRegistration: ListenerRegistration?

    init() {
        refresh()
        self.listenerRegistration = ListenerRegistration { [weak self] in
            Task { @MainActor [weak self] in
                self?.refresh()
            }
        }
    }

    /// Queries CoreAudio for the current default input device and BlackHole input availability.
    func refresh() {
        let allDevices = Self.allAudioDeviceIDs()
        let inputDevices: [(id: AudioDeviceID, name: String)] = allDevices.compactMap { deviceID in
            guard Self.hasInputStreams(deviceID: deviceID),
                  let name = Self.deviceName(deviceID: deviceID),
                  !name.isEmpty else {
                return nil
            }
            return (deviceID, name)
        }

        let foundBlackHoleID = Self.preferredBlackHoleInputID(in: inputDevices)

        let defaultInputID = Self.defaultInputDeviceID()
        let defaultName: String
        if let defaultInputID {
            defaultName = inputDevices.first(where: { $0.id == defaultInputID })?.name
                ?? Self.deviceName(deviceID: defaultInputID)
                ?? ""
        } else {
            defaultName = ""
        }

        let defaultIsBlackHole: Bool
        if let defaultInputID, let foundBlackHoleID, defaultInputID == foundBlackHoleID {
            defaultIsBlackHole = true
        } else {
            defaultIsBlackHole = !defaultName.isEmpty
                && defaultName.localizedCaseInsensitiveContains("blackhole")
        }

        if blackHoleInputDeviceID != foundBlackHoleID {
            blackHoleInputDeviceID = foundBlackHoleID
        }
        if currentDefaultInputName != defaultName {
            currentDefaultInputName = defaultName
        }
        if isDefaultInputBlackHole != defaultIsBlackHole {
            isDefaultInputBlackHole = defaultIsBlackHole
        }
    }

    /// Switches macOS's default audio INPUT device (`kAudioHardwarePropertyDefaultInputDevice`)
    /// to BlackHole 2ch. Never touches default output/speakers.
    @discardableResult
    func switchDefaultInputToBlackHole() -> Bool {
        if blackHoleInputDeviceID == nil {
            refresh()
        }
        guard var deviceID = blackHoleInputDeviceID else {
            return false
        }

        // Remember the user's original non-BlackHole input device so we can restore it on quit.
        if previousDefaultInputDeviceID == nil,
           !isDefaultInputBlackHole,
           let currentID = Self.defaultInputDeviceID(),
           currentID != deviceID {
            previousDefaultInputDeviceID = currentID
        }

        var address = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultInputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        let size = UInt32(MemoryLayout<AudioDeviceID>.size)
        let status = AudioObjectSetPropertyData(
            AudioObjectID(kAudioObjectSystemObject),
            &address,
            0,
            nil,
            size,
            &deviceID
        )

        refresh()
        return status == noErr
    }

    /// Restores the previously active non-BlackHole default input device on app termination,
    /// only if macOS is still set to BlackHole and the original device is still connected.
    @discardableResult
    func restorePreviousDefaultInputIfNeeded() -> Bool {
        guard var restoreID = previousDefaultInputDeviceID else {
            return false
        }
        previousDefaultInputDeviceID = nil
        refresh()

        guard isDefaultInputBlackHole else {
            return false
        }
        let allIDs = Self.allAudioDeviceIDs()
        guard allIDs.contains(restoreID), Self.hasInputStreams(deviceID: restoreID) else {
            return false
        }

        var address = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultInputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        let size = UInt32(MemoryLayout<AudioDeviceID>.size)
        let status = AudioObjectSetPropertyData(
            AudioObjectID(kAudioObjectSystemObject),
            &address,
            0,
            nil,
            size,
            &restoreID
        )
        refresh()
        return status == noErr
    }

    // MARK: - CoreAudio Query Helpers

    private static func preferredBlackHoleInputID(
        in inputDevices: [(id: AudioDeviceID, name: String)]
    ) -> AudioDeviceID? {
        if let exact = inputDevices.first(where: {
            $0.name.caseInsensitiveCompare("BlackHole 2ch") == .orderedSame
        }) {
            return exact.id
        }
        return inputDevices.first(where: {
            $0.name.localizedCaseInsensitiveContains("blackhole")
        })?.id
    }

    private static func allAudioDeviceIDs() -> [AudioDeviceID] {
        var address = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDevices,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var dataSize: UInt32 = 0
        guard AudioObjectGetPropertyDataSize(
            AudioObjectID(kAudioObjectSystemObject),
            &address,
            0,
            nil,
            &dataSize
        ) == noErr, dataSize > 0 else {
            return []
        }

        let count = Int(dataSize) / MemoryLayout<AudioDeviceID>.size
        var deviceIDs = [AudioDeviceID](repeating: 0, count: count)
        let status = AudioObjectGetPropertyData(
            AudioObjectID(kAudioObjectSystemObject),
            &address,
            0,
            nil,
            &dataSize,
            &deviceIDs
        )
        return status == noErr ? deviceIDs : []
    }

    private static func defaultInputDeviceID() -> AudioDeviceID? {
        var address = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultInputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var deviceID = AudioDeviceID(kAudioObjectUnknown)
        var dataSize = UInt32(MemoryLayout<AudioDeviceID>.size)
        let status = AudioObjectGetPropertyData(
            AudioObjectID(kAudioObjectSystemObject),
            &address,
            0,
            nil,
            &dataSize,
            &deviceID
        )
        guard status == noErr, deviceID != kAudioObjectUnknown else {
            return nil
        }
        return deviceID
    }

    private static func hasInputStreams(deviceID: AudioDeviceID) -> Bool {
        var address = AudioObjectPropertyAddress(
            mSelector: kAudioDevicePropertyStreamConfiguration,
            mScope: kAudioDevicePropertyScopeInput,
            mElement: kAudioObjectPropertyElementMain
        )
        var dataSize: UInt32 = 0
        guard AudioObjectGetPropertyDataSize(deviceID, &address, 0, nil, &dataSize) == noErr,
              dataSize > 0 else {
            return false
        }

        let rawBuffer = UnsafeMutableRawPointer.allocate(
            byteCount: Int(dataSize),
            alignment: MemoryLayout<AudioBufferList>.alignment
        )
        defer { rawBuffer.deallocate() }

        guard AudioObjectGetPropertyData(deviceID, &address, 0, nil, &dataSize, rawBuffer) == noErr else {
            return false
        }

        let bufferList = UnsafeMutableAudioBufferListPointer(
            rawBuffer.assumingMemoryBound(to: AudioBufferList.self)
        )
        let inputChannelCount = bufferList.reduce(0) { $0 + Int($1.mNumberChannels) }
        return inputChannelCount > 0
    }

    private static func deviceName(deviceID: AudioDeviceID) -> String? {
        var address = AudioObjectPropertyAddress(
            mSelector: kAudioObjectPropertyName,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var unmanagedName: Unmanaged<CFString>?
        var dataSize = UInt32(MemoryLayout<Unmanaged<CFString>?>.size)
        let status = AudioObjectGetPropertyData(
            deviceID,
            &address,
            0,
            nil,
            &dataSize,
            &unmanagedName
        )
        guard status == noErr, let cfName = unmanagedName?.takeRetainedValue() else {
            return nil
        }
        return (cfName as String).trimmingCharacters(in: .whitespacesAndNewlines)
    }
}
