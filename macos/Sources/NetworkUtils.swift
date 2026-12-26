import Darwin
import Foundation
import SystemConfiguration

enum NetworkUtils {
    /// Returns the human-readable Mac display name for Bonjour discovery.
    static func computerDisplayName() -> String {
        if let name = SCDynamicStoreCopyComputerName(nil, nil) as String? {
            let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty {
                return trimmed
            }
        }
        let host = ProcessInfo.processInfo.hostName
            .replacingOccurrences(of: ".local", with: "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        return host.isEmpty ? "Mac" : host
    }

    /// Returns the primary active local IPv4 address for manual Android fallback.
    static func localIPv4Address() -> String? {
        var ifaddrPointer: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddrPointer) == 0, let firstAddr = ifaddrPointer else {
            return nil
        }
        defer { freeifaddrs(firstAddr) }

        var candidates: [(name: String, ip: String, priority: Int)] = []

        var current: UnsafeMutablePointer<ifaddrs>? = firstAddr
        while let ptr = current {
            defer { current = ptr.pointee.ifa_next }

            let flags = Int32(ptr.pointee.ifa_flags)
            let isUp = (flags & IFF_UP) != 0
            let isRunning = (flags & IFF_RUNNING) != 0
            let isLoopback = (flags & IFF_LOOPBACK) != 0
            guard isUp, isRunning, !isLoopback, let addr = ptr.pointee.ifa_addr else {
                continue
            }

            if addr.pointee.sa_family == UInt8(AF_INET) {
                var hostname = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                let result = getnameinfo(
                    addr,
                    socklen_t(addr.pointee.sa_len),
                    &hostname,
                    socklen_t(hostname.count),
                    nil,
                    0,
                    NI_NUMERICHOST
                )
                guard result == 0 else { continue }

                let ip = String(cString: hostname)
                // Skip link-local 169.254.x.x addresses
                if ip.hasPrefix("169.254.") { continue }

                let ifName = String(cString: ptr.pointee.ifa_name)
                let priority: Int
                if ifName == "en0" {
                    priority = 0
                } else if ifName == "en1" {
                    priority = 1
                } else if ifName.hasPrefix("en") {
                    priority = 2
                } else if ifName.hasPrefix("bridge") {
                    priority = 3
                } else {
                    priority = 4
                }
                candidates.append((name: ifName, ip: ip, priority: priority))
            }
        }

        return candidates.sorted { lhs, rhs in
            if lhs.priority != rhs.priority {
                return lhs.priority < rhs.priority
            }
            return lhs.name < rhs.name
        }.first?.ip
    }
}
