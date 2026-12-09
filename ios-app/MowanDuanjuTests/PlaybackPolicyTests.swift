// SPDX-License-Identifier: GPL-3.0-only
import CoreGraphics
import XCTest
@testable import MowanDuanju

final class PlaybackPolicyTests: XCTestCase {
    func testLongPressSpeedBoostRule() {
        XCTAssertEqual(PlaybackPolicy.longPressBoostSpeed(currentSpeed: 0.75), 2.0)
        XCTAssertEqual(PlaybackPolicy.longPressBoostSpeed(currentSpeed: 1.0), 2.0)
        XCTAssertEqual(PlaybackPolicy.longPressBoostSpeed(currentSpeed: 1.5), 2.0)
        XCTAssertEqual(PlaybackPolicy.longPressBoostSpeed(currentSpeed: 1.75), 2.0)
        XCTAssertEqual(PlaybackPolicy.longPressBoostSpeed(currentSpeed: 2.0), 3.0)
        XCTAssertEqual(PlaybackPolicy.longPressBoostSpeed(currentSpeed: 3.0), 3.0)
    }

    func testSpeedLabelFormatting() {
        XCTAssertEqual(PlaybackPolicy.speedLabel(1.0), "1×")
        XCTAssertEqual(PlaybackPolicy.speedLabel(1.25), "1.25×")
        XCTAssertEqual(PlaybackPolicy.speedLabel(1.5), "1.5×")
        XCTAssertEqual(PlaybackPolicy.speedLabel(2.0), "2×")
        XCTAssertEqual(PlaybackPolicy.speedLabel(3.0), "3×")
    }

    func testVerticalSwipeDownNextEpisodeUpPrevEpisode() {
        XCTAssertEqual(PlaybackPolicy.verticalEpisodeSwipeDirection(dx: 8, dy: 90, threshold: 64), 1)
        XCTAssertEqual(PlaybackPolicy.verticalEpisodeSwipeDirection(dx: -10, dy: -90, threshold: 64), -1)
        XCTAssertEqual(PlaybackPolicy.verticalEpisodeSwipeDirection(dx: 0, dy: 40, threshold: 64), 0)
        XCTAssertEqual(PlaybackPolicy.verticalEpisodeSwipeDirection(dx: 95, dy: 80, threshold: 64), 0)
    }

    func testVerticalSwipeEdgeGuard() {
        XCTAssertFalse(PlaybackPolicy.isSafeVerticalSwipeOrigin(startY: 20, viewHeight: 844, topEdge: 60, bottomEdge: 60))
        XCTAssertFalse(PlaybackPolicy.isSafeVerticalSwipeOrigin(startY: 810, viewHeight: 844, topEdge: 60, bottomEdge: 60))
        XCTAssertTrue(PlaybackPolicy.isSafeVerticalSwipeOrigin(startY: 420, viewHeight: 844, topEdge: 60, bottomEdge: 60))
    }

    func testVideoContentTopAnchorsInsideActualVideoFrame() {
        // Landscape 16:9 video centered inside portrait iPhone stage (390x844) -> letterboxed!
        let stage = CGSize(width: 390, height: 844)
        let landscapeVideo = CGSize(width: 1920, height: 1080)
        let top = PlaybackPolicy.videoContentTop(stageSize: stage, videoSize: landscapeVideo, frameMode: .fit)
        let expectedRenderedH = 390.0 / (1920.0 / 1080.0)
        XCTAssertEqual(top, (844.0 - expectedRenderedH) / 2.0, accuracy: 0.5)

        // Portrait 9:16 video in portrait stage fills height -> top == 0
        let portraitVideo = CGSize(width: 1080, height: 1920)
        XCTAssertEqual(PlaybackPolicy.videoContentTop(stageSize: stage, videoSize: portraitVideo, frameMode: .fit), 0)

        // ZOOM / FILL modes fill the full stage -> top == 0
        XCTAssertEqual(PlaybackPolicy.videoContentTop(stageSize: stage, videoSize: landscapeVideo, frameMode: .zoom), 0)
        XCTAssertEqual(PlaybackPolicy.videoContentTop(stageSize: stage, videoSize: landscapeVideo, frameMode: .fill), 0)
    }

    func testOrientationPolicyLabels() {
        XCTAssertFalse(PlaybackPolicy.effectiveLandscape(osLandscape: false, softRotate90: false))
        XCTAssertTrue(PlaybackPolicy.effectiveLandscape(osLandscape: false, softRotate90: true))
        XCTAssertFalse(PlaybackPolicy.effectiveLandscape(osLandscape: true, softRotate90: true))
        XCTAssertEqual(PlaybackPolicy.rotateButtonLabel(effectiveLandscape: false), "横屏")
        XCTAssertEqual(PlaybackPolicy.rotateButtonLabel(effectiveLandscape: true), "竖屏")
    }
}
