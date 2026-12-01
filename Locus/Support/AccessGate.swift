import Foundation
import SwiftUI

/// Controle de acesso (Firebase): usuário/senha cadastrados pelo administrador
/// e um botão geral para desativar o app (Firestore: config/app → ativo = false).
enum FirebaseConfig {
    static let apiKey = "AIzaSyAnjcV-UW1E7LRtpDHJYWl2zY-x7v39IXM"
    static let projectId = "localizacao-fake-2027"
    /// Usuário "joao" = e-mail "joao@lf2027.app" no Firebase Authentication.
    static let userDomain = "@lf2027.app"
    /// Sem internet: libera por até 24h desde a última checagem bem-sucedida.
    static let offlineGrace: TimeInterval = 24 * 3600
}

@MainActor
final class AccessGate: ObservableObject {
    enum State: Equatable {
        case checking
        case login(String?)
        case blocked(String)
        case allowed
    }

    @Published private(set) var state: State = .checking
    @Published var busy = false

    private let tokenKey = "access.refreshToken"
    private let okKey = "access.lastOK"
    private var timer: Timer?

    private var refreshToken: String? {
        get { UserDefaults.standard.string(forKey: tokenKey) }
        set { UserDefaults.standard.set(newValue, forKey: tokenKey) }
    }

    private var lastOK: Date {
        get { Date(timeIntervalSince1970: UserDefaults.standard.double(forKey: okKey)) }
        set { UserDefaults.standard.set(newValue.timeIntervalSince1970, forKey: okKey) }
    }

    var hasSession: Bool { refreshToken != nil }

    init() {
        timer = Timer.scheduledTimer(withTimeInterval: 30 * 60, repeats: true) { [weak self] _ in
            Task { @MainActor in await self?.check(silent: true) }
        }
    }

    // MARK: - Fluxo

    func check(silent: Bool = false) async {
        guard let token = refreshToken else {
            state = .login(nil)
            return
        }
        if !silent { state = .checking }
        do {
            _ = try await post(
                "https://securetoken.googleapis.com/v1/token?key=\(FirebaseConfig.apiKey)",
                form: ["grant_type": "refresh_token", "refresh_token": token]
            )
            let (active, message) = try await appStatus()
            guard active else {
                state = .blocked(message ?? L("The app is currently disabled."))
                return
            }
            lastOK = Date()
            state = .allowed
        } catch let error as AccessError {
            refreshToken = nil
            state = .login(error.message)
        } catch {
            if Date().timeIntervalSince(lastOK) < FirebaseConfig.offlineGrace {
                state = .allowed
            } else {
                state = .blocked(L("No internet to verify your access. Connect and try again."))
            }
        }
    }

    func signIn(user rawUser: String, password: String) async {
        let user = rawUser.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !user.isEmpty, !password.isEmpty else {
            state = .login(L("Enter username and password."))
            return
        }
        busy = true
        defer { busy = false }
        let email = user.contains("@") ? user : user + FirebaseConfig.userDomain
        do {
            let json = try await post(
                "https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=\(FirebaseConfig.apiKey)",
                json: ["email": email, "password": password, "returnSecureToken": true]
            )
            refreshToken = json["refreshToken"] as? String
            await check()
        } catch let error as AccessError {
            state = .login(error.message)
        } catch {
            state = .login(L("No internet to verify your access. Connect and try again."))
        }
    }

    func signOut() {
        refreshToken = nil
        lastOK = .distantPast
        state = .login(nil)
    }

    // MARK: - Rede

    struct AccessError: Error { let message: String }

    private static let messages: [String: String] = [
        "INVALID_LOGIN_CREDENTIALS": "Wrong username or password.",
        "INVALID_PASSWORD": "Wrong username or password.",
        "EMAIL_NOT_FOUND": "Wrong username or password.",
        "INVALID_EMAIL": "Invalid username.",
        "USER_DISABLED": "Your access was disabled by the administrator.",
        "USER_NOT_FOUND": "Your access was removed by the administrator.",
        "TOO_MANY_ATTEMPTS_TRY_LATER": "Too many attempts. Try again in a few minutes.",
        "TOKEN_EXPIRED": "Your session expired. Sign in again.",
        "INVALID_REFRESH_TOKEN": "Your session expired. Sign in again.",
    ]

    private func appStatus() async throws -> (Bool, String?) {
        let url = URL(string: "https://firestore.googleapis.com/v1/projects/\(FirebaseConfig.projectId)/databases/(default)/documents/config/app?key=\(FirebaseConfig.apiKey)")!
        let (data, response) = try await URLSession.shared.data(from: url)
        if (response as? HTTPURLResponse)?.statusCode == 404 { return (true, nil) }
        let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
        let fields = json["fields"] as? [String: Any] ?? [:]
        let ativo = (fields["ativo"] as? [String: Any])?["booleanValue"] as? Bool
        let msg = (fields["mensagem"] as? [String: Any])?["stringValue"] as? String
        return (ativo != false, msg)
    }

    private func post(_ urlString: String, json: [String: Any]? = nil, form: [String: String]? = nil) async throws -> [String: Any] {
        var request = URLRequest(url: URL(string: urlString)!)
        request.httpMethod = "POST"
        if let form {
            request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
            let body = form.map { key, value in
                "\(key)=\(value.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? value)"
            }.joined(separator: "&")
            request.httpBody = body.data(using: .utf8)
        } else if let json {
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = try JSONSerialization.data(withJSONObject: json)
        }
        let (data, response) = try await URLSession.shared.data(for: request)
        let object = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(status) else {
            let raw = ((object["error"] as? [String: Any])?["message"] as? String) ?? "HTTP \(status)"
            let code = raw.components(separatedBy: " ").first ?? raw
            throw AccessError(message: L(Self.messages[code] ?? code))
        }
        return object
    }
}

/// Tela de login / bloqueio mostrada antes do app.
struct AccessGateView: View {
    @EnvironmentObject private var gate: AccessGate
    @State private var user = ""
    @State private var password = ""

    var body: some View {
        ZStack {
            Color(red: 0.04, green: 0.11, blue: 0.24).ignoresSafeArea()
            VStack(spacing: 14) {
                Image(systemName: "mappin.and.ellipse")
                    .font(.system(size: 54, weight: .semibold))
                    .foregroundStyle(.white)
                Text(verbatim: "Localização Fake 2027 - Rayru")
                    .font(.title2.bold())
                    .foregroundStyle(.white)

                switch gate.state {
                case .checking:
                    ProgressView().tint(.white)
                    Text(L("Checking access…")).foregroundStyle(.white.opacity(0.8))
                case .blocked(let message):
                    Text(message)
                        .multilineTextAlignment(.center)
                        .foregroundStyle(.white)
                        .padding()
                        .background(Color.red.opacity(0.35), in: RoundedRectangle(cornerRadius: 12))
                    Button(L("Try again")) { Task { await gate.check() } }
                        .buttonStyle(.borderedProminent)
                    if gate.hasSession {
                        Button(L("Sign out")) { gate.signOut() }
                            .foregroundStyle(.white.opacity(0.7))
                    }
                case .login(let message):
                    Text(L("Sign in with the username and password you received."))
                        .font(.footnote)
                        .multilineTextAlignment(.center)
                        .foregroundStyle(.white.opacity(0.8))
                    TextField(L("Username"), text: $user)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .textContentType(.username)
                        .padding(12)
                        .background(.white, in: RoundedRectangle(cornerRadius: 10))
                        .foregroundStyle(.black)
                    SecureField(L("Password"), text: $password)
                        .textContentType(.password)
                        .padding(12)
                        .background(.white, in: RoundedRectangle(cornerRadius: 10))
                        .foregroundStyle(.black)
                    Button {
                        Task {
                            await gate.signIn(user: user, password: password)
                            password = ""
                        }
                    } label: {
                        Group {
                            if gate.busy { ProgressView() } else { Text(L("Sign in")).bold() }
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 6)
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(gate.busy)
                    if let message {
                        Text(message)
                            .font(.footnote)
                            .multilineTextAlignment(.center)
                            .foregroundStyle(Color(red: 1, green: 0.85, blue: 0.85))
                    }
                case .allowed:
                    EmptyView()
                }
            }
            .padding(28)
            .frame(maxWidth: 380)
        }
    }
}
