import SwiftUI

@main
struct LocusApp: App {
    @StateObject private var session = SpoofSession()
    @StateObject private var pairing = PairingStore()
    @StateObject private var gate = AccessGate()
    @Environment(\.scenePhase) private var scenePhase
    @AppStorage(SetupGate.defaultsKey) private var setupComplete = false
    @AppStorage(AppLanguage.defaultsKey) private var appLanguage = AppLanguage.system.rawValue

    init() {
        AppLanguage.apply()
    }

    /// Map when setup finished, or when already paired outside this walkthrough.
    private var showMap: Bool {
        setupComplete || (pairing.hasPairingFile && !SetupGate.isInProgress)
    }

    var body: some Scene {
        WindowGroup {
            Group {
                if gate.state != .allowed {
                    AccessGateView()
                } else if showMap {
                    RootView()
                } else {
                    SetupFlowView(initialStep: SetupGate.initialStep(hasPairingFile: pairing.hasPairingFile)) {
                        SetupGate.markComplete()
                        setupComplete = true
                    }
                }
            }
            .environment(\.locale, Locale(identifier: AppLanguage.resolvedCode))
            .id(appLanguage)
            .environmentObject(session)
            .environmentObject(pairing)
            .environmentObject(gate)
            .task { await gate.check() }
            .onChange(of: scenePhase) { _, phase in
                if phase == .active { Task { await gate.check(silent: true) } }
            }
            .onChange(of: gate.state) { _, newState in
                if newState != .allowed, session.isSpoofing {
                    session.stop(pairing: pairing)
                }
            }
            .preferredColorScheme(.dark)
            .onOpenURL { url in
                handleIncoming(url)
            }
            .onAppear {
                if !setupComplete, pairing.hasPairingFile, !SetupGate.isInProgress {
                    SetupGate.markComplete()
                    setupComplete = true
                }
            }
        }
    }

    private func handleIncoming(_ url: URL) {
        let ext = url.pathExtension.lowercased()
        if ["plist", "mobiledevicepairing", "mobiledevicepair"].contains(ext) {
            try? pairing.importPairing(from: url)
        } else if ext == "gpx" {
            NotificationCenter.default.post(name: .locusImportGPX, object: url)
        }
    }
}

extension Notification.Name {
    static let locusImportGPX = Notification.Name("locusImportGPX")
}
