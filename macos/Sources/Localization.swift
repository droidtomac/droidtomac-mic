import Combine
import Foundation

enum AppLanguage: String, CaseIterable, Identifiable, Sendable {
    case system = "system"
    case korean = "ko"
    case english = "en"

    var id: String { rawValue }

    var localizationCode: String? {
        switch self {
        case .system:
            return nil
        case .korean:
            return "ko"
        case .english:
            return "en"
        }
    }
}

@MainActor
final class LocalizationManager: ObservableObject {
    static let shared = LocalizationManager()

    private static let defaultsKey = "droidmic.appLanguage"
    private static let supportedCodes = ["en", "ko"]

    @Published var language: AppLanguage {
        didSet {
            guard language != oldValue else { return }
            userDefaults.set(language.rawValue, forKey: Self.defaultsKey)
            resolvedBundle = Self.loadBundle(for: language)
        }
    }

    private let userDefaults: UserDefaults
    private var resolvedBundle: Bundle

    init(userDefaults: UserDefaults = .standard) {
        self.userDefaults = userDefaults
        let saved = userDefaults.string(forKey: Self.defaultsKey)
            .flatMap(AppLanguage.init(rawValue:)) ?? .system
        self.language = saved
        self.resolvedBundle = Self.loadBundle(for: saved)
    }

    var effectiveLanguageCode: String {
        Self.resolveLanguageCode(for: language)
    }

    var effectiveLocale: Locale {
        Locale(identifier: effectiveLanguageCode)
    }

    func string(_ key: String) -> String {
        resolvedBundle.localizedString(forKey: key, value: nil, table: nil)
    }

    func format(_ key: String, _ args: CVarArg...) -> String {
        let template = string(key)
        return String(format: template, locale: effectiveLocale, arguments: args)
    }

    func displayName(for option: AppLanguage) -> String {
        switch option {
        case .system:
            return string("language.system")
        case .korean:
            return string("language.korean")
        case .english:
            return string("language.english")
        }
    }

    func shortDisplayName(for option: AppLanguage) -> String {
        switch option {
        case .system:
            return string("language.short_system")
        case .korean:
            return string("language.short_korean")
        case .english:
            return string("language.short_english")
        }
    }

    /// Loads a `.lproj` bundle explicitly for a given language code (used by tests/smoke-test).
    static func bundle(forCode code: String) -> Bundle? {
        guard let path = Bundle.main.path(forResource: code, ofType: "lproj") else {
            return nil
        }
        return Bundle(path: path)
    }

    private static func resolveLanguageCode(for language: AppLanguage) -> String {
        if let explicit = language.localizationCode {
            return explicit
        }
        let preferred = Bundle.preferredLocalizations(
            from: supportedCodes,
            forPreferences: Locale.preferredLanguages
        )
        return preferred.first ?? "en"
    }

    private static func loadBundle(for language: AppLanguage) -> Bundle {
        let code = resolveLanguageCode(for: language)
        if let localized = bundle(forCode: code) {
            return localized
        }
        if code != "en", let fallback = bundle(forCode: "en") {
            return fallback
        }
        return Bundle.main
    }
}

@MainActor
enum L10n {
    static func string(_ key: String) -> String {
        LocalizationManager.shared.string(key)
    }

    static func format(_ key: String, _ args: CVarArg...) -> String {
        let template = LocalizationManager.shared.string(key)
        return String(format: template, locale: LocalizationManager.shared.effectiveLocale, arguments: args)
    }
}
