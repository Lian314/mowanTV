// SPDX-License-Identifier: GPL-3.0-only
import CoreGraphics
import Foundation

/// Pure testable mobile/tablet playback gestures & geometry policies (parity with Android).
enum PlaybackPolicy {
    static let speedOptions: [Float] = [0.75, 1.0, 1.25, 1.5, 1.75, 2.0, 3.0]
    static let qualityOptions: [Int] = [1080, 720, 540, 480, 360]

    /// Long-press speed boost: `< 2×` -> `2×`; `≥ 2×` -> `3×`.
    static func longPressBoostSpeed(currentSpeed: Float) -> Float {
        currentSpeed < 2.0 ? 2.0 : 3.0
    }

    static func speedLabel(_ value: Float) -> String {
        let formatted = String(format: "%.2f", value)
            .replacingOccurrences(of: #"0+$"#, with: "", options: .regularExpression)
            .replacingOccurrences(of: #"\.$"#, with: "", options: .regularExpression)
        return "\(formatted)×"
    }

    /// Swipe UP (`dy < 0`) -> Next Episode (`+1`); Swipe DOWN (`dy > 0`) -> Previous Episode (`-1`).
    static func verticalEpisodeSwipeDirection(dx: CGFloat, dy: CGFloat, threshold: CGFloat) -> Int {
        guard abs(dy) >= threshold else { return 0 }
        guard abs(dy) > abs(dx) * 1.15 else { return 0 }
        return dy < 0 ? 1 : -1
    }

    /// Avoids hijacking iOS Control Center / Notification Center pull-down or Home indicator swipe-up.
    static func isSafeVerticalSwipeOrigin(
        startY: CGFloat,
        viewHeight: CGFloat,
        topEdge: CGFloat,
        bottomEdge: CGFloat
    ) -> Bool {
        guard viewHeight > 0 else { return false }
        return startY > topEdge && startY < (viewHeight - bottomEdge)
    }

    static func effectiveLandscape(osLandscape: Bool, softRotate90: Bool) -> Bool {
        softRotate90 ? !osLandscape : osLandscape
    }

    static func rotateButtonLabel(effectiveLandscape: Bool) -> String {
        effectiveLandscape ? "竖屏" : "横屏"
    }

    /// Computes the top Y edge (in points inside stage) of the actual rendered video content
    /// so `>>2×` / `>>3×` hugs the top-center of the video image itself rather than letterbox bars.
    static func videoContentTop(
        stageSize: CGSize,
        videoSize: CGSize,
        frameMode: VideoFrameMode
    ) -> CGFloat {
        guard stageSize.width > 0, stageSize.height > 0, videoSize.width > 0, videoSize.height > 0 else {
            return 0
        }
        guard frameMode == .fit else { return 0 }
        let videoAspect = videoSize.width / videoSize.height
        let stageAspect = stageSize.width / stageSize.height
        guard videoAspect > stageAspect else { return 0 }
        let renderedHeight = stageSize.width / videoAspect
        return max(0, (stageSize.height - renderedHeight) / 2.0)
    }

    /// Background audio playback continues only when enabled, a media item is loaded,
    /// and playback was not explicitly paused by the user.
    static func shouldContinueInBackground(
        enabled: Bool,
        hasActiveItem: Bool,
        pausedByUser: Bool
    ) -> Bool {
        enabled && hasActiveItem && !pausedByUser
    }

    /// Video layer must detach from `AVPlayer` in background so iOS permits audio-only playback.
    static func shouldDetachVideoLayer(
        isInBackground: Bool,
        backgroundAudioEnabled: Bool
    ) -> Bool {
        isInBackground && backgroundAudioEnabled
    }
}
