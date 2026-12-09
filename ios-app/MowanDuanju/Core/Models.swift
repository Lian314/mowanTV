// SPDX-License-Identifier: GPL-3.0-only
import Foundation

struct Series: Identifiable, Hashable, Codable, Sendable {
    let id: String
    let title: String
    let cover: String
    let description: String
    let badge: String
    let tags: String

    init(
        id: String,
        title: String,
        cover: String = "",
        description: String = "",
        badge: String = "",
        tags: String = ""
    ) {
        self.id = id
        self.title = title
        self.cover = cover
        self.description = description
        self.badge = badge
        self.tags = tags
    }
}

struct SeriesDetail: Sendable {
    let series: Series
    let episodes: [String]
}

struct RankPosition: Hashable, Sendable {
    let rank: Int?
    let heat: String
    let metrics: String
}

struct RankMeta: Sendable {
    let positions: [String: RankPosition]
    let totalPages: Int
    let updatedText: String
}

enum RankBoard: String, CaseIterable, Identifiable, Sendable {
    case all = "ALL"
    case real = "REAL"
    case comic = "COMIC"
    case ai = "AI"

    var id: String { rawValue }

    var label: String {
        switch self {
        case .all: return "综合"
        case .real: return "真人剧"
        case .comic: return "漫剧"
        case .ai: return "AI 剧"
        }
    }

    var route: String {
        switch self {
        case .all: return "hot-drama"
        case .real: return "hot-real-drama"
        case .comic: return "hot-comic-drama"
        case .ai: return "hot-ai-drama"
        }
    }

    var key: String {
        switch self {
        case .all: return "hongguo"
        case .real: return "real"
        case .comic: return "comic"
        case .ai: return "ai"
        }
    }

    var loader: String { "rank_\(route)/page" }
}

struct RankSnapshot: Sendable {
    let board: RankBoard
    let items: [Series]
    let meta: RankMeta

    static let genreTopics: Set<String> = [
        "都市", "都市修仙", "玄幻", "仙侠", "修仙", "武侠", "奇幻", "科幻",
        "穿越", "重生", "逆袭", "系统", "脑洞", "异能", "末世", "游戏", "电竞",
        "古装", "古风", "古代", "历史", "宫廷", "宫斗", "宅斗", "权谋", "民国", "年代",
        "爱情", "言情", "现言", "古言", "甜宠", "虐恋", "暗恋", "恋爱", "婚恋",
        "闪婚", "先婚后爱", "破镜重圆", "总裁", "霸总", "豪门", "豪门恩怨",
        "家庭", "家族", "亲情", "萌宝", "女性", "女性成长", "大女主",
        "职场", "校园", "青春", "成长", "励志", "创业", "现实", "乡村", "农村",
        "剧情", "喜剧", "搞笑", "轻喜剧", "治愈", "悬疑", "推理", "探案", "犯罪",
        "复仇", "战神", "神医", "赘婿", "高手下山", "热血", "动作", "冒险", "战斗",
    ]

    var topics: [String] {
        var counts: [String: Int] = [:]
        for item in items {
            for t in itemTopics(item) {
                counts[t, default: 0] += 1
            }
        }
        return counts.sorted { a, b in
            a.value != b.value ? a.value > b.value : a.key < b.key
        }.map(\.key)
    }

    func filtered(topic: String) -> [Series] {
        guard !topic.isEmpty else { return items }
        return items.filter { itemTopics($0).contains(topic) }
    }

    private func itemTopics(_ item: Series) -> [String] {
        var seen = Set<String>()
        var out: [String] = []
        for raw in item.tags.components(separatedBy: " · ") {
            let t = raw.trimmingCharacters(in: .whitespaces)
            if Self.genreTopics.contains(t) && seen.insert(t).inserted {
                out.append(t)
            }
        }
        return out
    }
}

struct CatalogPage: Sendable {
    let items: [Series]
    let hasMore: Bool
    let ranking: RankMeta?
}

struct DiscoveryFilter: Identifiable, Hashable, Sendable {
    let id: String
    let label: String
}

struct DiscoveryGroup: Identifiable, Hashable, Sendable {
    let type: String
    let label: String
    let options: [DiscoveryFilter]
    var id: String { type }
}

struct DiscoveryCursor: Sendable {
    let offset: Int
    let session: String
    let page: Int
}

struct DiscoverySelection: Equatable, Sendable {
    var values: [String: String] = [:]

    static let orderedLabels: [(String, String)] = [
        ("genre", "类型"),
        ("category_dim_theme", "主题"),
        ("category_dim_role", "设定"),
        ("category_dim_epoch", "背景"),
        ("sort", "推荐"),
        ("gender", "受众"),
        ("online_time", "时间"),
        ("creation_status", "状态"),
    ]

    static let labelMap: [String: String] = Dictionary(uniqueKeysWithValues: orderedLabels)

    func choosing(type: String, id: String) -> DiscoverySelection {
        var next = type == "genre" ? [:] : values
        if id.isEmpty {
            next.removeValue(forKey: type)
        } else {
            next[type] = id
        }
        return DiscoverySelection(values: next)
    }

    func requestJSON(cursor: DiscoveryCursor?) -> [String: Any] {
        var selected: [String: [String]] = [:]
        for (key, _) in Self.orderedLabels {
            if let v = values[key] { selected[key] = [v] } else { selected[key] = [] }
        }
        let genre = values["genre"]
        let scene = (genre == "comic_series" || genre == "ai_series") ? genre! : "default"
        return [
            "offset": cursor?.offset ?? 0,
            "limit": 24,
            "need_selector_panel": cursor == nil,
            "select_items": selected,
            "session_id": cursor?.session ?? "",
            "req_type": cursor == nil ? "default" : "only_content",
            "client_req_type": 3,
            "filter_ids": "",
            "req_scene": scene,
        ]
    }
}

struct FilteredDiscoveryPage: Sendable {
    let items: [Series]
    let groups: [DiscoveryGroup]
    let next: DiscoveryCursor?
}

struct RelatedWork: Identifiable, Hashable, Sendable {
    let series: Series
    let season: String
    let upcoming: Bool
    let seasonIndex: Int
    var id: String { series.id }
}

struct Rendition: Identifiable, Hashable, Sendable {
    let quality: Int
    let codec: String
    let width: Int?
    let height: Int?
    let url: String
    let key: Data?
    let backupUrl: String?

    var id: String { "\(quality)-\(codec)-\(url.hashValue)" }

    var qualityLabel: String {
        quality > 0 ? "\(quality)P" : "自动"
    }
}

struct StreamLadder: Sendable {
    let renditions: [Rendition]

    private static let avcLabels: Set<String> = ["h264", "avc", "avc1", "avc3"]

    private func isBetter(_ a: Rendition, than b: Rendition) -> Bool {
        if a.quality != b.quality { return a.quality > b.quality }
        let aAvc = Self.avcLabels.contains(a.codec) ? 1 : 0
        let bAvc = Self.avcLabels.contains(b.codec) ? 1 : 0
        return aAvc > bAvc
    }

    func select(maxQuality: Int) -> Rendition? {
        let within = renditions.filter { $0.quality > 0 && $0.quality <= maxQuality }
        if let best = within.sorted(by: isBetter).first { return best }
        let unknown = renditions.filter { $0.quality <= 0 }
        if let best = unknown.sorted(by: isBetter).first { return best }
        return renditions.sorted { !isBetter($0, than: $1) }.first
    }

    var availableQualities: [Int] {
        Array(Set(renditions.map(\.quality).filter { $0 > 0 })).sorted(by: >)
    }
}

struct DanmakuItem: Identifiable, Hashable, Sendable {
    let id: String
    let text: String
    let timeMs: Int64
}

struct DanmakuWindow: Sendable {
    let startMs: Int64
    let nextMs: Int64
    let nextCursor: String
    let hasMore: Bool
    let items: [DanmakuItem]
}

struct CommentItem: Identifiable, Hashable, Sendable {
    let id: String
    let author: String
    let avatar: String
    let content: String
    let created: Int64
    let likes: Int64
}

struct CommentPage: Sendable {
    let total: Int64
    let items: [CommentItem]
    let nextCursor: String
    let hasMore: Bool
}

struct WatchProgress: Identifiable, Codable, Hashable, Sendable {
    let series: Series
    let episodeId: String
    let episodeIndex: Int
    let positionMs: Int64
    let durationMs: Int64
    let completed: Bool
    let updatedAt: Int64

    var id: String { series.id }
}

enum VideoFrameMode: String, CaseIterable, Identifiable, Codable, Sendable {
    case fit
    case zoom
    case fill

    var id: String { rawValue }
    var label: String {
        switch self {
        case .fit: return "完整画面"
        case .zoom: return "等比铺满"
        case .fill: return "拉伸铺满"
        }
    }
}

enum DanmakuArea: String, CaseIterable, Identifiable, Codable, Sendable {
    case topEighth = "top_eighth"
    case topQuarter = "top_quarter"
    case topHalf = "top"
    case topThreeQuarters = "top_three_quarters"
    case full = "full"
    case middle = "middle"
    case bottom = "bottom"

    var id: String { rawValue }
    var label: String {
        switch self {
        case .topEighth: return "顶部 1/8"
        case .topQuarter: return "顶部 1/4"
        case .topHalf: return "顶部 1/2"
        case .topThreeQuarters: return "顶部 3/4"
        case .full: return "全屏"
        case .middle: return "中部 1/2"
        case .bottom: return "底部 1/2"
        }
    }

    var fraction: CGFloat {
        switch self {
        case .topEighth: return 0.125
        case .topQuarter: return 0.25
        case .topHalf: return 0.5
        case .topThreeQuarters: return 0.75
        case .full: return 1.0
        case .middle: return 0.5
        case .bottom: return 0.5
        }
    }
}

enum DanmakuDensity: String, CaseIterable, Identifiable, Codable, Sendable {
    case standard = "standard"
    case relaxed = "relaxed"
    case sparse = "sparse"

    var id: String { rawValue }
    var label: String {
        switch self {
        case .standard: return "标准"
        case .relaxed: return "较疏"
        case .sparse: return "稀疏"
        }
    }

    var startGapMs: Int64 {
        switch self {
        case .standard: return 0
        case .relaxed: return 500
        case .sparse: return 1000
        }
    }
}
