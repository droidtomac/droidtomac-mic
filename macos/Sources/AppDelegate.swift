import AppKit
import Foundation

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    private var bridge: DroidToMacBridge?
    private var inputMonitor: SystemAudioInputMonitor?
    private var statusBarController: StatusBarController?

    func applicationDidFinishLaunching(_ notification: Notification) {
        let bridge = DroidToMacBridge()
        let inputMonitor = SystemAudioInputMonitor()
        self.bridge = bridge
        self.inputMonitor = inputMonitor
        self.statusBarController = StatusBarController(bridge: bridge, inputMonitor: inputMonitor)

        // Attempt to start listening immediately on launch (strictly BlackHole 2ch).
        // If BlackHole 2ch is not installed, DroidToMac Mic surfaces a clear recovery banner
        // and never silently falls back to built-in speakers.
        bridge.startListening(port: 0)
    }

    func applicationWillTerminate(_ notification: Notification) {
        bridge?.stopListening()
    }
}
