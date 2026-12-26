import AppKit
import Foundation

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    private var bridge: DroidToMacBridge?
    private var statusBarController: StatusBarController?

    func applicationDidFinishLaunching(_ notification: Notification) {
        let bridge = DroidToMacBridge()
        self.bridge = bridge
        self.statusBarController = StatusBarController(bridge: bridge)

        // Attempt to start listening immediately on launch (strictly BlackHole 2ch).
        // If BlackHole 2ch is not installed, DroidToMac Mic surfaces a clear recovery banner
        // and never silently falls back to built-in speakers.
        bridge.startListening(port: 0)
    }

    func applicationWillTerminate(_ notification: Notification) {
        bridge?.stopListening()
    }
}
