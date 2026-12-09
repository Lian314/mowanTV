// SPDX-License-Identifier: GPL-3.0-only
import AVFoundation
import SwiftUI

struct ScheduledDanmaku: Identifiable {
    let id: String
    let text: String
    let startMs: Int64
    let endMs: Int64
    let lane: Int
    let widthEstimate: CGFloat
}

/// Hardware-synced 60/120fps ProMotion rolling danmaku overlay.
/// Reads continuous sub-millisecond playback time straight from `AVPlayer.currentTime()`
/// on every display refresh frame and caches lane schedules so layout never runs per frame.
struct DanmakuOverlayView: View {
    let player: AVPlayer
    let items: [DanmakuItem]
    let fallbackTimeMs: Int64
    let isPlaying: Bool
    let settings: DanmakuSettings

    @State private var scheduled: [ScheduledDanmaku] = []

    private struct ScheduleKey: Equatable {
        let count: Int
        let firstId: String
        let lastId: String
        let widthInt: Int
        let heightInt: Int
        let settings: DanmakuSettings
    }

    var body: some View {
        if settings.enabled && !items.isEmpty {
            GeometryReader { geo in
                let key = ScheduleKey(
                    count: items.count,
                    firstId: items.first?.id ?? "",
                    lastId: items.last?.id ?? "",
                    widthInt: Int(geo.size.width.rounded()),
                    heightInt: Int(geo.size.height.rounded()),
                    settings: settings
                )
                TimelineView(.animation(paused: !isPlaying)) { _ in
                    let nowMs = livePlaybackTimeMs()
                    Canvas(opaque: false, rendersAsynchronously: false) { ctx, size in
                        guard size.width > 0, size.height > 0, !scheduled.isEmpty else { return }
                        let fontPx = CGFloat(settings.fontSize)
                        let lineHeight = max(fontPx + 4, fontPx * CGFloat(settings.lineHeightTenths) / 10.0)
                        let areaHeight = size.height * settings.area.fraction
                        let topOffset: CGFloat
                        switch settings.area {
                        case .middle: topOffset = (size.height - areaHeight) / 2.0
                        case .bottom: topOffset = size.height - areaHeight
                        default: topOffset = 8
                        }
                        let alpha = Double(settings.opacity) / 100.0
                        let font = Font.system(size: fontPx, weight: .medium)
                        let strokeOffset = CGFloat(settings.strokeWidth) * 0.65

                        for bullet in scheduled {
                            let start = Double(bullet.startMs)
                            if start > nowMs { break }
                            let end = Double(bullet.endMs)
                            if end < nowMs { continue }

                            let span = max(1.0, end - start)
                            let progress = CGFloat((nowMs - start) / span)
                            let x = size.width - (size.width + bullet.widthEstimate) * progress
                            let y = topOffset + CGFloat(bullet.lane) * lineHeight
                            guard y + fontPx <= size.height else { continue }

                            if settings.strokeWidth > 0 {
                                let shadowText = ctx.resolve(
                                    Text(bullet.text)
                                        .font(font)
                                        .foregroundColor(.black.opacity(alpha * 0.85))
                                )
                                ctx.draw(shadowText, at: CGPoint(x: x + strokeOffset, y: y + strokeOffset), anchor: .topLeading)
                                ctx.draw(shadowText, at: CGPoint(x: x - strokeOffset, y: y), anchor: .topLeading)
                            }
                            let mainText = ctx.resolve(
                                Text(bullet.text)
                                    .font(font)
                                    .foregroundColor(.white.opacity(alpha))
                            )
                            ctx.draw(mainText, at: CGPoint(x: x, y: y), anchor: .topLeading)
                        }
                    }
                }
                .allowsHitTesting(false)
                .task(id: key) {
                    scheduled = Self.computeSchedule(items: items, viewportSize: geo.size, settings: settings)
                }
            }
        }
    }

    private func livePlaybackTimeMs() -> Double {
        let sec = player.currentTime().seconds
        if sec.isFinite && sec >= 0 {
            return sec * 1000.0
        }
        return Double(fallbackTimeMs)
    }

    private static func computeSchedule(
        items: [DanmakuItem],
        viewportSize: CGSize,
        settings: DanmakuSettings
    ) -> [ScheduledDanmaku] {
        guard viewportSize.width > 0, viewportSize.height > 0 else { return [] }
        let fontPx = CGFloat(settings.fontSize)
        let lineHeight = max(fontPx + 4, fontPx * CGFloat(settings.lineHeightTenths) / 10.0)
        let areaHeight = max(lineHeight, viewportSize.height * settings.area.fraction)
        let naturalLanes = max(1, Int(areaHeight / lineHeight))
        let laneCount = settings.maxLanes > 0 ? min(settings.maxLanes, naturalLanes) : min(naturalLanes, 12)
        let travelMs = Int64(settings.travelSeconds * 1000)

        var source = items.sorted { $0.timeMs < $1.timeMs }
        if settings.mergeDuplicates {
            var merged: [(DanmakuItem, Int)] = []
            for item in source {
                if let idx = merged.lastIndex(where: { $0.0.text == item.text && abs(item.timeMs - $0.0.timeMs) <= 5000 }) {
                    merged[idx].1 += 1
                } else {
                    merged.append((item, 1))
                }
            }
            source = merged.map { pair in
                pair.1 > 1
                    ? DanmakuItem(id: pair.0.id, text: "\(pair.0.text) ×\(pair.1)", timeMs: pair.0.timeMs)
                    : pair.0
            }
        }

        var laneFreeAt = [Int64](repeating: Int64.min, count: laneCount)
        var lastGlobalStart: Int64 = Int64.min
        let globalGap = settings.density.startGapMs
        var out: [ScheduledDanmaku] = []
        out.reserveCapacity(source.count)

        for (idx, item) in source.enumerated() {
            let start = max(item.timeMs, lastGlobalStart == Int64.min ? item.timeMs : lastGlobalStart + globalGap)
            let estWidth = CGFloat(item.text.count) * fontPx * 0.92 + 24
            let speedPxPerMs = (viewportSize.width + estWidth) / CGFloat(max(1000, travelMs))
            let tailClearMs = Int64((estWidth + 32) / max(0.05, speedPxPerMs))

            var chosenLane: Int?
            for lane in 0..<laneCount {
                if laneFreeAt[lane] <= start {
                    chosenLane = lane
                    break
                }
            }
            if chosenLane == nil {
                if settings.avoidOverlap { continue }
                chosenLane = idx % laneCount
            }
            let lane = chosenLane!
            laneFreeAt[lane] = start + max(400, tailClearMs)
            lastGlobalStart = start
            out.append(ScheduledDanmaku(
                id: item.id,
                text: item.text,
                startMs: start,
                endMs: start + travelMs,
                lane: lane,
                widthEstimate: estWidth
            ))
        }
        return out
    }
}
