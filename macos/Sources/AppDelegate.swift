import AppKit
import Foundation

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    private static let hasLaunchedOnceKey = "droidtomac.hasLaunchedOnce"

    private var bridge: DroidToMacBridge?
    private var inputMonitor: SystemAudioInputMonitor?
    private var statusBarController: StatusBarController?

    func applicationDidFinishLaunching(_ notification: Notification) {
        let bridge = DroidToMacBridge()
        let inputMonitor = SystemAudioInputMonitor()
        let statusBarController = StatusBarController(bridge: bridge, inputMonitor: inputMonitor)
        self.bridge = bridge
        self.inputMonitor = inputMonitor
        self.statusBarController = statusBarController

        // Attempt to start listening immediately on launch (strictly BlackHole 2ch,
        // preferring fixed port 50000 with automatic ephemeral fallback on conflict).
        bridge.startListening(port: DroidToMacBridge.defaultListeningPort)

        let defaults = UserDefaults.standard
        let isFirstLaunch = !defaults.bool(forKey: Self.hasLaunchedOnceKey)
        if isFirstLaunch {
            defaults.set(true, forKey: Self.hasLaunchedOnceKey)
        }
        if isFirstLaunch || bridge.isBlackHoleMissing {
            DispatchQueue.main.async { [weak statusBarController] in
                statusBarController?.presentPopover()
            }
        }
    }

    func applicationWillTerminate(_ notification: Notification) {
        inputMonitor?.restorePreviousDefaultInputIfNeeded()
        bridge?.stopListening()
    }
}
