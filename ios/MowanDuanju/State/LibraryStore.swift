// SPDX-License-Identifier: GPL-3.0-only
import Foundation
import Observation

struct DanmakuSettings: Codable, Equatable, Sendable {
    var enabled: Bool = true
    var area: DanmakuArea = .topHalf
    var maxLanes: Int = 0 // 0 = 自动
    var density: DanmakuDensity = .standard
    var fontSize: Int = 18 // 12...36 step 2
    var opacity: Int = 85 // 20...100 step 5
    var travelSeconds: Int = 8 // 5, 7, 8, 10, 12, 15
    var avoidOverlap: Bool = true
    var lineHeightTenths: Int = 15 // 12...20 step 2
    var strokeWidth: Int = 2 // 0...3
    var mergeDuplicates: Bool = true

    static let fontSteps = Array(stride(from: 12, through: 36, by: 2))
    static let opacitySteps = Array(stride(from: 20, through: 100, by: 5))
    static let travelSteps = [5, 7, 8, 10, 12, 15]
    static let laneSteps = Array(0...12)
    static let lineHeightSteps = Array(stride(from: 12, through: 20, by: 2))
    static let strokeSteps = Array(0...3)
}

@MainActor
@Observable
final class LibraryStore {
    static let shared = LibraryStore()

    var favorites: [Series] = [] { didSet { save() } }
    var history: [WatchProgress] = [] { didSet { save() } }
    var recentSearches: [String] = [] { didSet { save() } }

    var themeId: String = "system" { didSet { save() } }
    var lastLightThemeId: String = "xuan" { didSet { save() } }
    var lastDarkThemeId: String = "obsidian" { didSet { save() } }

    var maxQuality: Int = 1080 { didSet { save() } }
    var playbackSpeed: Float = 1.0 { didSet { save() } }
    var autoNext: Bool = true { didSet { save() } }
    var backgroundAudio: Bool = true { didSet { save() } }
    var frameMode: VideoFrameMode = .fit { didSet { save() } }
    var danmaku: DanmakuSettings = DanmakuSettings() { didSet { save() } }

    private var loading = false
    private let fileURL: URL

    private struct Snapshot: Codable {
        var favorites: [Series] = []
        var history: [WatchProgress] = []
        var recentSearches: [String] = []
        var themeId: String = "system"
        var lastLightThemeId: String = "xuan"
        var lastDarkThemeId: String = "obsidian"
        var maxQuality: Int = 1080
        var playbackSpeed: Float = 1.0
        var autoNext: Bool = true
        var backgroundAudio: Bool = true
        var frameMode: VideoFrameMode = .fit
        var danmaku: DanmakuSettings = DanmakuSettings()

        init() {}

        init(
            favorites: [Series],
            history: [WatchProgress],
            recentSearches: [String],
            themeId: String,
            lastLightThemeId: String,
            lastDarkThemeId: String,
            maxQuality: Int,
            playbackSpeed: Float,
            autoNext: Bool,
            backgroundAudio: Bool,
            frameMode: VideoFrameMode,
            danmaku: DanmakuSettings
        ) {
            self.favorites = favorites
            self.history = history
            self.recentSearches = recentSearches
            self.themeId = themeId
            self.lastLightThemeId = lastLightThemeId
            self.lastDarkThemeId = lastDarkThemeId
            self.maxQuality = maxQuality
            self.playbackSpeed = playbackSpeed
            self.autoNext = autoNext
            self.backgroundAudio = backgroundAudio
            self.frameMode = frameMode
            self.danmaku = danmaku
        }

        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            favorites = try c.decodeIfPresent([Series].self, forKey: .favorites) ?? []
            history = try c.decodeIfPresent([WatchProgress].self, forKey: .history) ?? []
            recentSearches = try c.decodeIfPresent([String].self, forKey: .recentSearches) ?? []
            themeId = try c.decodeIfPresent(String.self, forKey: .themeId) ?? "system"
            lastLightThemeId = try c.decodeIfPresent(String.self, forKey: .lastLightThemeId) ?? "xuan"
            lastDarkThemeId = try c.decodeIfPresent(String.self, forKey: .lastDarkThemeId) ?? "obsidian"
            maxQuality = try c.decodeIfPresent(Int.self, forKey: .maxQuality) ?? 1080
            playbackSpeed = try c.decodeIfPresent(Float.self, forKey: .playbackSpeed) ?? 1.0
            autoNext = try c.decodeIfPresent(Bool.self, forKey: .autoNext) ?? true
            backgroundAudio = try c.decodeIfPresent(Bool.self, forKey: .backgroundAudio) ?? true
            frameMode = try c.decodeIfPresent(VideoFrameMode.self, forKey: .frameMode) ?? .fit
            danmaku = try c.decodeIfPresent(DanmakuSettings.self, forKey: .danmaku) ?? DanmakuSettings()
        }
    }

    init() {
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        let dir = support.appendingPathComponent("MowanDuanju", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        self.fileURL = dir.appendingPathComponent("library.json")
        load()
    }

    func isFavorite(_ seriesId: String) -> Bool {
        favorites.contains(where: { $0.id == seriesId })
    }

    func toggleFavorite(_ series: Series) {
        if let idx = favorites.firstIndex(where: { $0.id == series.id }) {
            favorites.remove(at: idx)
        } else {
            favorites.insert(series, at: 0)
            if favorites.count > 500 { favorites.removeLast() }
        }
    }

    func progress(for seriesId: String) -> WatchProgress? {
        history.first(where: { $0.id == seriesId })
    }

    func recordProgress(_ entry: WatchProgress) {
        history.removeAll(where: { $0.id == entry.id })
        history.insert(entry, at: 0)
        if history.count > 200 { history.removeLast() }
    }

    func removeHistory(_ seriesId: String) {
        history.removeAll(where: { $0.id == seriesId })
    }

    func clearHistory() {
        history.removeAll()
    }

    func rememberSearch(_ keyword: String) {
        let clean = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        recentSearches.removeAll(where: { $0 == clean })
        recentSearches.insert(clean, at: 0)
        if recentSearches.count > 20 { recentSearches.removeLast() }
    }

    func clearSearches() {
        recentSearches.removeAll()
    }

    func toggleDarkLight(currentIsLight: Bool) -> InkPalette {
        if currentIsLight {
            themeId = lastDarkThemeId
            return InkPalette.all.first(where: { $0.id == themeId }) ?? .obsidian
        } else {
            themeId = lastLightThemeId
            return InkPalette.all.first(where: { $0.id == themeId }) ?? .xuan
        }
    }

    func selectTheme(_ id: String) {
        themeId = id
        if let p = InkPalette.all.first(where: { $0.id == id }) {
            if p.isLight { lastLightThemeId = id } else { lastDarkThemeId = id }
        }
    }

    private func load() {
        loading = true
        defer { loading = false }
        guard let data = try? Data(contentsOf: fileURL),
              let snap = try? JSONDecoder().decode(Snapshot.self, from: data) else { return }
        favorites = snap.favorites
        history = snap.history
        recentSearches = snap.recentSearches
        themeId = snap.themeId
        lastLightThemeId = snap.lastLightThemeId
        lastDarkThemeId = snap.lastDarkThemeId
        maxQuality = snap.maxQuality
        playbackSpeed = snap.playbackSpeed
        autoNext = snap.autoNext
        backgroundAudio = snap.backgroundAudio
        frameMode = snap.frameMode
        danmaku = snap.danmaku
    }

    private func save() {
        guard !loading else { return }
        let snap = Snapshot(
            favorites: favorites,
            history: history,
            recentSearches: recentSearches,
            themeId: themeId,
            lastLightThemeId: lastLightThemeId,
            lastDarkThemeId: lastDarkThemeId,
            maxQuality: maxQuality,
            playbackSpeed: playbackSpeed,
            autoNext: autoNext,
            backgroundAudio: backgroundAudio,
            frameMode: frameMode,
            danmaku: danmaku
        )
        guard let data = try? JSONEncoder().encode(snap) else { return }
        try? data.write(to: fileURL, options: .atomic)
    }
}
