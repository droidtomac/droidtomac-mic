import AppKit
import Combine
import SwiftUI

@MainActor
final class StatusBarController: NSObject, NSPopoverDelegate {
    private let bridge: DroidToMacBridge
    private let inputMonitor: SystemAudioInputMonitor
    private let statusItem: NSStatusItem
    private let popover: NSPopover
    private var cancellables: Set<AnyCancellable> = []

    init(bridge: DroidToMacBridge, inputMonitor: SystemAudioInputMonitor) {
        self.bridge = bridge
        self.inputMonitor = inputMonitor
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
        // Disable AppKit popover resize animation so expanding/collapsing Details
        // resizes instantaneously in lockstep with SwiftUI's preferredContentSize
        // without vertical drift or content/window desynchronization.
        popover.animates = false
        popover.appearance = NSAppearance(named: .darkAqua)
        popover.delegate = self
        let hostingController = NSHostingController(
            rootView: MenuBarPopoverView(
                bridge: bridge,
                inputMonitor: inputMonitor,
                onQuit: { NSApp.terminate(nil) }
            )
        )
        hostingController.sizingOptions = .preferredContentSize
        popover.contentViewController = hostingController
    }

    private func configureStatusButton() {
        guard let button = statusItem.button else { return }
        button.target = self
        button.action = #selector(handleStatusButtonClick(_:))
        button.sendAction(on: [.leftMouseUp, .rightMouseUp])
        button.toolTip = L10n.string("app.name")
    }

    private func observeBridgeState() {
        Publishers.CombineLatest4(
            bridge.$stats.map(\.state).removeDuplicates(),
            bridge.$isMuted.removeDuplicates(),
            bridge.$isBlackHoleMissing.removeDuplicates(),
            LocalizationManager.shared.$language.removeDuplicates()
        )
        .receive(on: RunLoop.main)
        .sink { [weak self] _, _, _, _ in
            self?.updateStatusIcon()
        }
        .store(in: &cancellables)

        bridge.newPendingPairPinPublisher
            .receive(on: RunLoop.main)
            .sink { [weak self] _ in
                self?.presentPopoverForPairing()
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
            accessibilityDescription = L10n.string("status_bar.accessibility_error")
            symbolConfig = NSImage.SymbolConfiguration(pointSize: 14, weight: .medium)
                .applying(.init(paletteColors: [.systemRed]))
        } else if bridge.isRunning && bridge.isMuted {
            symbolName = "mic.slash.fill"
            accessibilityDescription = L10n.string("status_bar.accessibility_muted")
            symbolConfig = NSImage.SymbolConfiguration(pointSize: 14, weight: .medium)
                .applying(.init(paletteColors: [.systemOrange]))
        } else {
            switch bridge.stats.state {
            case .connected:
                symbolName = "mic.fill"
                accessibilityDescription = L10n.string("status_bar.accessibility_connected")
                symbolConfig = NSImage.SymbolConfiguration(pointSize: 14, weight: .medium)
                    .applying(.init(paletteColors: [.systemGreen]))
            case .listening:
                symbolName = "mic"
                accessibilityDescription = L10n.string("status_bar.accessibility_listening")
                symbolConfig = NSImage.SymbolConfiguration(pointSize: 14, weight: .medium)
            case .idle:
                symbolName = "mic.slash"
                accessibilityDescription = L10n.string("status_bar.accessibility_stopped")
                symbolConfig = NSImage.SymbolConfiguration(pointSize: 14, weight: .regular)
            case .error:
                symbolName = "exclamationmark.triangle.fill"
                accessibilityDescription = L10n.string("status_bar.accessibility_error")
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
        button.toolTip = L10n.format("status_bar.tooltip_fmt", bridge.statusLabel)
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

    func presentPopover() {
        guard let button = statusItem.button else { return }
        NSApp.activate(ignoringOtherApps: true)
        if !popover.isShown {
            popover.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
        }
        popover.contentViewController?.view.window?.makeKeyAndOrderFront(nil)
    }

    private func presentPopoverForPairing() {
        presentPopover()
    }

    private func showContextMenu(from button: NSStatusBarButton) {
        let menu = NSMenu()

        let statusLine = NSMenuItem(
            title: L10n.format("menu.status_fmt", bridge.statusLabel),
            action: nil,
            keyEquivalent: ""
        )
        statusLine.isEnabled = false
        menu.addItem(statusLine)

        if bridge.stats.boundPort > 0 {
            let endpointItem = NSMenuItem(
                title: L10n.format("menu.local_fmt", bridge.listeningEndpoint),
                action: nil,
                keyEquivalent: ""
            )
            endpointItem.isEnabled = false
            menu.addItem(endpointItem)
        }

        menu.addItem(.separator())

        let toggleItem = NSMenuItem(
            title: bridge.isRunning ? L10n.string("action.stop_listening") : L10n.string("action.start_listening"),
            action: #selector(toggleListeningAction),
            keyEquivalent: ""
        )
        toggleItem.target = self
        menu.addItem(toggleItem)

        let muteItem = NSMenuItem(
            title: bridge.isMuted ? L10n.string("audio.unmute") : L10n.string("audio.mute"),
            action: #selector(toggleMuteAction),
            keyEquivalent: ""
        )
        muteItem.target = self
        menu.addItem(muteItem)

        menu.addItem(.separator())

        let languageParent = NSMenuItem(title: L10n.string("language.title"), action: nil, keyEquivalent: "")
        let languageSubmenu = NSMenu()
        for option in AppLanguage.allCases {
            let item = NSMenuItem(
                title: LocalizationManager.shared.displayName(for: option),
                action: #selector(selectLanguageAction(_:)),
                keyEquivalent: ""
            )
            item.target = self
            item.representedObject = option.rawValue
            item.state = LocalizationManager.shared.language == option ? .on : .off
            languageSubmenu.addItem(item)
        }
        languageParent.submenu = languageSubmenu
        menu.addItem(languageParent)

        menu.addItem(.separator())

        let quitItem = NSMenuItem(title: L10n.string("menu.quit_app"), action: #selector(quitAction), keyEquivalent: "q")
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

    @objc private func selectLanguageAction(_ sender: NSMenuItem) {
        guard let raw = sender.representedObject as? String,
              let selected = AppLanguage(rawValue: raw) else {
            return
        }
        LocalizationManager.shared.language = selected
    }

    @objc private func quitAction() {
        NSApp.terminate(nil)
    }

    // MARK: - NSPopoverDelegate

    func popoverDidShow(_ notification: Notification) {
        bridge.setPopoverOpen(true)
        inputMonitor.refresh()
    }

    func popoverDidClose(_ notification: Notification) {
        bridge.setPopoverOpen(false)
    }
}
