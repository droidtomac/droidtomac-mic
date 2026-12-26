import AppKit
import Combine
import SwiftUI

@MainActor
final class StatusBarController: NSObject, NSPopoverDelegate {
    private let bridge: DroidMicBridge
    private let statusItem: NSStatusItem
    private let popover: NSPopover
    private var cancellables: Set<AnyCancellable> = []

    init(bridge: DroidMicBridge) {
        self.bridge = bridge
        self.statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        self.popover = NSPopover()

        super.init()

        configurePopover()
        configureStatusButton()
        observeBridgeState()
        updateStatusIcon()
    }

    private func configurePopover() {
        popover.behavior = .transient
        popover.animates = true
        popover.delegate = self
        popover.contentViewController = NSHostingController(
            rootView: MenuBarPopoverView(
                bridge: bridge,
                onQuit: { NSApp.terminate(nil) }
            )
        )
    }

    private func configureStatusButton() {
        guard let button = statusItem.button else { return }
        button.target = self
        button.action = #selector(handleStatusButtonClick(_:))
        button.sendAction(on: [.leftMouseUp, .rightMouseUp])
        button.toolTip = "DroidMic"
    }

    private func observeBridgeState() {
        Publishers.CombineLatest3(
            bridge.$stats.map(\.state).removeDuplicates(),
            bridge.$isMuted.removeDuplicates(),
            bridge.$isBlackHoleMissing.removeDuplicates()
        )
        .receive(on: RunLoop.main)
        .sink { [weak self] _, _, _ in
            self?.updateStatusIcon()
        }
        .store(in: &cancellables)
    }

    private func updateStatusIcon() {
        guard let button = statusItem.button else { return }

        let symbolName: String
        let accessibilityDescription: String
        let symbolConfig: NSImage.SymbolConfiguration

        if bridge.isBlackHoleMissing || bridge.stats.state == .error {
            symbolName = "exclamationmark.triangle.fill"
            accessibilityDescription = "DroidMic — Error"
            symbolConfig = NSImage.SymbolConfiguration(pointSize: 14, weight: .medium)
                .applying(.init(paletteColors: [.systemRed]))
        } else if bridge.isRunning && bridge.isMuted {
            symbolName = "mic.slash.fill"
            accessibilityDescription = "DroidMic — Muted"
            symbolConfig = NSImage.SymbolConfiguration(pointSize: 14, weight: .medium)
                .applying(.init(paletteColors: [.systemOrange]))
        } else {
            switch bridge.stats.state {
            case .connected:
                symbolName = "mic.fill"
                accessibilityDescription = "DroidMic — Connected"
                symbolConfig = NSImage.SymbolConfiguration(pointSize: 14, weight: .medium)
                    .applying(.init(paletteColors: [.systemGreen]))
            case .listening:
                symbolName = "mic"
                accessibilityDescription = "DroidMic — Listening"
                symbolConfig = NSImage.SymbolConfiguration(pointSize: 14, weight: .medium)
            case .idle:
                symbolName = "mic.slash"
                accessibilityDescription = "DroidMic — Stopped"
                symbolConfig = NSImage.SymbolConfiguration(pointSize: 14, weight: .regular)
            case .error:
                symbolName = "exclamationmark.triangle.fill"
                accessibilityDescription = "DroidMic — Error"
                symbolConfig = NSImage.SymbolConfiguration(pointSize: 14, weight: .medium)
                    .applying(.init(paletteColors: [.systemRed]))
            }
        }

        if let baseImage = NSImage(systemSymbolName: symbolName, accessibilityDescription: accessibilityDescription),
           let configured = baseImage.withSymbolConfiguration(symbolConfig) {
            let isColored = bridge.isBlackHoleMissing
                || bridge.stats.state == .error
                || bridge.stats.state == .connected
                || (bridge.isRunning && bridge.isMuted)
            configured.isTemplate = !isColored
            button.image = configured
        }
        button.toolTip = "DroidMic — \(bridge.statusLabel)"
    }

    @objc private func handleStatusButtonClick(_ sender: NSStatusBarButton) {
        if let event = NSApp.currentEvent, event.type == .rightMouseUp {
            showContextMenu(from: sender)
            return
        }
        togglePopover(sender)
    }

    private func togglePopover(_ sender: NSStatusBarButton) {
        if popover.isShown {
            popover.performClose(sender)
        } else {
            NSApp.activate(ignoringOtherApps: true)
            popover.show(relativeTo: sender.bounds, of: sender, preferredEdge: .minY)
            popover.contentViewController?.view.window?.makeKey()
        }
    }

    private func showContextMenu(from button: NSStatusBarButton) {
        let menu = NSMenu()

        let statusLine = NSMenuItem(title: "Status: \(bridge.statusLabel)", action: nil, keyEquivalent: "")
        statusLine.isEnabled = false
        menu.addItem(statusLine)

        if bridge.stats.boundPort > 0 {
            let endpointItem = NSMenuItem(title: "Local: \(bridge.listeningEndpoint)", action: nil, keyEquivalent: "")
            endpointItem.isEnabled = false
            menu.addItem(endpointItem)
        }

        menu.addItem(.separator())

        let toggleItem = NSMenuItem(
            title: bridge.isRunning ? "Stop Listening" : "Start Listening",
            action: #selector(toggleListeningAction),
            keyEquivalent: ""
        )
        toggleItem.target = self
        menu.addItem(toggleItem)

        let muteItem = NSMenuItem(
            title: bridge.isMuted ? "Unmute" : "Mute",
            action: #selector(toggleMuteAction),
            keyEquivalent: ""
        )
        muteItem.target = self
        menu.addItem(muteItem)

        menu.addItem(.separator())

        let quitItem = NSMenuItem(title: "Quit DroidMic", action: #selector(quitAction), keyEquivalent: "q")
        quitItem.target = self
        menu.addItem(quitItem)

        statusItem.menu = menu
        button.performClick(nil)
        statusItem.menu = nil
    }

    @objc private func toggleListeningAction() {
        bridge.toggleListening()
    }

    @objc private func toggleMuteAction() {
        bridge.toggleMute()
    }

    @objc private func quitAction() {
        NSApp.terminate(nil)
    }

    // MARK: - NSPopoverDelegate

    func popoverDidShow(_ notification: Notification) {
        bridge.setPopoverOpen(true)
    }

    func popoverDidClose(_ notification: Notification) {
        bridge.setPopoverOpen(false)
    }
}
