// SPDX-License-Identifier: GPL-3.0-only
import Observation
import SwiftUI
import UIKit

/// Coordinates native iOS 26 / iPadOS 26 orientation updates (`UIWindowScene.requestGeometryUpdate`)
/// with live gravity-rotation sync and a seamless 90° soft-rotation fallback (e.g. iPad Split View / Stage Manager).
@MainActor
@Observable
final class OrientationManager {
    static let shared = OrientationManager()

    var osIsLandscape: Bool = false
    var softRotate90: Bool = false
    var lockedMask: UIInterfaceOrientationMask = .allButUpsideDown

    var effectiveIsLandscape: Bool {
        PlaybackPolicy.effectiveLandscape(osLandscape: osIsLandscape, softRotate90: softRotate90)
    }

    var rotateButtonLabel: String {
        PlaybackPolicy.rotateButtonLabel(effectiveLandscape: effectiveIsLandscape)
    }

    private var verifyTask: Task<Void, Never>?

    func syncFromGeometry(size: CGSize) {
        guard size.width > 0, size.height > 0 else { return }
        let nowLandscape = size.width > size.height
        if nowLandscape != osIsLandscape {
            osIsLandscape = nowLandscape
            // Physical gravity rotation occurred -> clear soft rotation to prevent double-rotation!
            verifyTask?.cancel()
            softRotate90 = false
            // Keep gravity sensor responsive on iPad / after manual turn
            if UIDevice.current.userInterfaceIdiom == .pad {
                lockedMask = .all
            }
        }
    }

    func toggleManualOrientation(allowSoftFallback: Bool = true) {
        verifyTask?.cancel()
        let targetLandscape = !effectiveIsLandscape

        // If returning from soft-rotation back to natural OS orientation, snap immediately
        if softRotate90 && targetLandscape == osIsLandscape {
            softRotate90 = false
            lockedMask = UIDevice.current.userInterfaceIdiom == .pad ? .all : .allButUpsideDown
            return
        }

        softRotate90 = false
        let targetMask: UIInterfaceOrientationMask = targetLandscape ? .landscape : .portrait
        lockedMask = targetMask

        if let scene = UIApplication.shared.connectedScenes
            .compactMap({ $0 as? UIWindowScene })
            .first(where: { $0.activationState == .foregroundActive }) ?? UIApplication.shared.connectedScenes.first as? UIWindowScene {
            if let rootVC = scene.windows.first(where: { $0.isKeyWindow })?.rootViewController {
                rootVC.setNeedsUpdateOfSupportedInterfaceOrientations()
            }
            let prefs = UIWindowScene.GeometryPreferences.iOS(interfaceOrientations: targetMask)
            scene.requestGeometryUpdate(prefs) { _ in }
        }

        // Verify after 360ms: if iPad Stage Manager / Split View / orientation lock ignored OS request, engage 90° soft rotation!
        verifyTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .milliseconds(360))
            guard let self, !Task.isCancelled else { return }
            if self.osIsLandscape != targetLandscape {
                // Restore unrestricted mask so physical gravity rotation still works
                self.lockedMask = UIDevice.current.userInterfaceIdiom == .pad ? .all : .allButUpsideDown
                if allowSoftFallback {
                    self.softRotate90 = true
                }
            } else {
                // Re-allow physical rotation smoothly once geometry settled on iPad
                if UIDevice.current.userInterfaceIdiom == .pad {
                    self.lockedMask = .all
                }
            }
        }
    }

    func resetSoftRotation() {
        verifyTask?.cancel()
        softRotate90 = false
        lockedMask = UIDevice.current.userInterfaceIdiom == .pad ? .all : .allButUpsideDown
    }
}

final class MowanAppDelegate: NSObject, UIApplicationDelegate {
    func application(
        _ application: UIApplication,
        supportedInterfaceOrientationsFor window: UIWindow?
    ) -> UIInterfaceOrientationMask {
        MainActor.assumeIsolated {
            OrientationManager.shared.lockedMask
        }
    }
}
