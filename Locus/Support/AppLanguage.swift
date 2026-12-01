import Foundation
import ObjectiveC

/// Idioma escolhido dentro do app (Localização Fake 2027).
/// "system" segue o idioma do iPhone; "pt-BR" e "en" forçam um idioma.
enum AppLanguage: String, CaseIterable, Identifiable {
    case system
    case portuguese = "pt-BR"
    case english = "en"

    var id: String { rawValue }

    static let defaultsKey = "app.language"

    var title: String {
        switch self {
        case .system: return L("Automatic (system)")
        case .portuguese: return "Português (Brasil)"
        case .english: return "English"
        }
    }

    static var current: AppLanguage {
        AppLanguage(rawValue: UserDefaults.standard.string(forKey: defaultsKey) ?? "") ?? .system
    }

    /// Pasta .lproj efetivamente usada.
    static var resolvedCode: String {
        switch current {
        case .portuguese: return "pt-BR"
        case .english: return "en"
        case .system:
            let first = Locale.preferredLanguages.first ?? "en"
            return first.hasPrefix("pt") ? "pt-BR" : "en"
        }
    }

    static func set(_ language: AppLanguage) {
        UserDefaults.standard.set(language.rawValue, forKey: defaultsKey)
        apply()
    }

    private static var swizzled = false

    /// Faz o Bundle.main buscar textos na pasta do idioma escolhido.
    static func apply() {
        if !swizzled {
            object_setClass(Bundle.main, LanguageBundle.self)
            swizzled = true
        }
        if let path = Bundle.main.path(forResource: resolvedCode, ofType: "lproj") {
            LanguageBundle.selected = Bundle(path: path)
        } else {
            LanguageBundle.selected = nil
        }
    }
}

private final class LanguageBundle: Bundle, @unchecked Sendable {
    static var selected: Bundle?

    override func localizedString(forKey key: String, value: String?, table tableName: String?) -> String {
        if let bundle = LanguageBundle.selected {
            return bundle.localizedString(forKey: key, value: value, table: tableName)
        }
        return super.localizedString(forKey: key, value: value, table: tableName)
    }
}

/// Texto traduzido para o idioma escolhido.
func L(_ key: String) -> String {
    Bundle.main.localizedString(forKey: key, value: nil, table: nil)
}
