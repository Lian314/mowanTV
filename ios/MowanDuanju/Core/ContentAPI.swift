// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// Upstream content, playback model, danmaku, and comment client (100% native URLSession async/await).
actor ContentAPI {
    static let shared = ContentAPI()

    enum APIError: LocalizedError {
        case message(String)
        case emptyPlaybackModel
        case http(Int)

        var errorDescription: String? {
            switch self {
            case let .message(s): return s
            case .emptyPlaybackModel: return "播放接口暂时返回空响应，请稍后重试"
            case let .http(code): return "内容请求失败（HTTP \(code)）"
            }
        }
    }

    private let site = "https://hongguoduanju.com"
    private let suggestionWebId = UUID().uuidString.lowercased()
    private let signer = RequestSigner()
    private let commentSigner = CommentSigner()

    private let session: URLSession = {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 15
        cfg.timeoutIntervalForResource = 35
        cfg.httpCookieAcceptPolicy = .always
        cfg.httpShouldSetCookies = true
        return URLSession(configuration: cfg)
    }()

    private let anonymousSession: URLSession = {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 12
        cfg.timeoutIntervalForResource = 25
        cfg.httpShouldSetCookies = false
        cfg.httpCookieStorage = nil
        return URLSession(configuration: cfg)
    }()

    private struct AppSearchCursor: Sendable {
        let searchId: String
        let passback: String
        let offset: Int?
        let updatedAt: Date
        let hasMore: Bool
        let deviceId: String
    }

    private var detailCache: [String: SeriesDetail] = [:]
    private var relatedCache: [String: [RelatedWork]] = [:]
    private var rankCache: [RankBoard: (Date, RankSnapshot)] = [:]
    private var appSearchRoutes: [String] = []
    private var preferAppSearch = false
    private var searchCursors: [String: AppSearchCursor] = [:]
    private var searchSignerCache: (deviceId: String, signer: RequestSigner)?

    private static let playHosts = [
        "api5-normal-sinfonlineb.fqnovel.com",
        "api5-normal-hl.fqnovel.com",
        "api5-normal-lf.fqnovel.com",
    ]

    // MARK: - Home / Discovery / Ranking / Search

    func home(page: Int = 1) async throws -> CatalogPage {
        let url = "\(site)/category?tab=1&sort_type=1" + (page > 1 ? "&page=\(page)" : "")
        let loaderData = try await fetchRouterData(url)
        let section = (loaderData["category_page"] as? [String: Any])
            ?? (loaderData["category_$"] as? [String: Any])
        guard let section else { throw APIError.message("首页数据结构已变化") }
        let rows = (section["recommendList"] as? [[String: Any]])
            ?? ((section["categoryData"] as? [String: Any])?["recommendList"] as? [[String: Any]])
        guard let rows else { throw APIError.message("首页数据暂不可用") }
        let items = Self.dedupeValid(rows.map(Self.parseCard))
        let totalPages = ((section["pagination"] as? [String: Any])?["totalPages"] as? Int) ?? 100
        return CatalogPage(items: items, hasMore: !items.isEmpty && page < min(totalPages, 100), ranking: nil)
    }

    func rankSnapshot(board: RankBoard, force: Bool = false) async throws -> RankSnapshot {
        if !force, let (saved, snap) = rankCache[board], Date().timeIntervalSince(saved) < 600 {
            return snap
        }
        let first = try await rankPage(board: board, page: 1)
        guard let meta = first.ranking else { throw APIError.message("榜单信息缺失") }
        var items = first.items
        var positions = meta.positions
        let pages = min(meta.totalPages, 5)
        if pages >= 2 {
            for p in 2...pages {
                if let next = try? await rankPage(board: board, page: p) {
                    items.append(contentsOf: next.items)
                    if let nextPos = next.ranking?.positions {
                        for (k, v) in nextPos where positions[k] == nil {
                            positions[k] = v
                        }
                    }
                }
            }
        }
        let snap = RankSnapshot(
            board: board,
            items: Self.dedupeValid(items),
            meta: RankMeta(positions: positions, totalPages: pages, updatedText: meta.updatedText)
        )
        rankCache[board] = (Date(), snap)
        return snap
    }

    func rankPage(board: RankBoard, page: Int) async throws -> CatalogPage {
        let html = try await fetchText("\(site)/rank/\(board.route)?page=\(page)")
        return try Self.parseRankHTML(html, page: page, board: board)
    }

    func filteredDiscovery(selection: DiscoverySelection, cursor: DiscoveryCursor? = nil) async throws -> FilteredDiscoveryPage {
        let values = mergedOrdered(VendorConstants.deviceOrdered, [
            ("version_code", "73532"),
            ("manifest_version_code", "73532"),
            ("update_version_code", "73532"),
            ("pv_player", "73532"),
            ("version_name", "7.3.5.32"),
        ])
        let bodyData = try JSONSerialization.data(withJSONObject: selection.requestJSON(cursor: cursor))
        let signed = try signer.sign(
            base: "https://api5-normal-sinfonlineb.fqnovel.com/reading/distribution/category/landpage/v/",
            values: values,
            body: bodyData
        )
        let raw = try await fetchSignedText(signed)
        return try Self.parseFilteredDiscovery(raw, cursor: cursor)
    }

    func searchSuggestions(keyword: String) async throws -> [String] {
        let clean = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return [] }
        let encoded = RequestSigner.encodeComponent(String(clean.prefix(80)))
        let raw = try await fetchText("\(site)/incent_resource/suggestion?app_id=8662&web_id=\(suggestionWebId)&query=\(encoded)&count=8")
        guard let root = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
              let rows = root["suggest_list"] as? [[String: Any]] else { return [] }
        var seen = Set<String>()
        var out: [String] = []
        for row in rows {
            let name = Self.str(row, "name").isEmpty
                ? ((row["display_words"] as? [String])?.first?.trimmingCharacters(in: .whitespacesAndNewlines) ?? "")
                : Self.str(row, "name")
            if !name.isEmpty && name.count <= 80 && seen.insert(name).inserted {
                out.append(name)
            }
            if out.count >= 8 { break }
        }
        return out
    }

    /// Keep website pagination while available; on HTTP 444 seamlessly switch to signed anonymous App Search
    /// across both comic (`tab_type=19`) and short-drama (`tab_type=11`) tabs with cursor pagination.
    func search(keyword: String, page: Int = 1) async throws -> CatalogPage {
        let clean = String(keyword.trimmingCharacters(in: .whitespacesAndNewlines).prefix(80))
        guard !clean.isEmpty, (1...100).contains(page) else {
            return CatalogPage(items: [], hasMore: false, ranking: nil)
        }
        if preferAppSearch || appSearchRoutes.contains(clean) {
            return try await appSearchAll(keyword: clean, page: page)
        }
        do {
            return try await websiteSearch(keyword: clean, page: page)
        } catch APIError.http(444) {
            preferAppSearch = true
            if !appSearchRoutes.contains(clean) {
                appSearchRoutes.append(clean)
                if appSearchRoutes.count > 100 { appSearchRoutes.removeFirst() }
            }
            if page > 1 {
                return try await appSearchAll(keyword: clean, page: 1)
            }
            return try await appSearchAll(keyword: clean, page: 1)
        }
    }

    private func websiteSearch(keyword: String, page: Int) async throws -> CatalogPage {
        let encoded = RequestSigner.encodeComponent(keyword)
        let raw = try await fetchText("\(site)/api/search/result?query=\(encoded)&page=\(page)", keepFullUA: true)
        guard let root = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
              let rows = root["searchList"] as? [[String: Any]] else {
            throw APIError.message("搜索响应格式已变化，请稍后重试")
        }
        let items = Self.prioritizeSearch(Self.dedupeValid(rows.map(Self.parseCard)), keyword: keyword)
        let hasMore: Bool
        if let hm = root["hasMore"] as? Bool {
            hasMore = hm
        } else if let tp = root["totalPages"] as? Int, tp > 0 {
            hasMore = page < tp
        } else {
            hasMore = !rows.isEmpty && page < 100
        }
        return CatalogPage(items: items, hasMore: !rows.isEmpty && page < 100 && hasMore, ranking: nil)
    }

    private func appSearchAll(keyword: String, page: Int) async throws -> CatalogPage {
        // Query both Comic (19) and Short Drama (11) tabs, matching Android ContentType.entries
        let tabTypes = [19, 11]
        var allItems: [Series] = []
        var anyMore = false
        for tab in tabTypes {
            let res = try await appSearch(keyword: keyword, page: page, tabType: tab)
            allItems.append(contentsOf: res.items)
            if res.hasMore { anyMore = true }
        }
        let combined = Self.prioritizeSearch(Self.dedupeValid(allItems), keyword: keyword)
        return CatalogPage(items: combined, hasMore: anyMore && page < 100, ranking: nil)
    }

    private func appSearch(keyword: String, page: Int, tabType: Int) async throws -> CatalogPage {
        let profile = try await PlaybackDeviceSession.shared.profile()
        let deviceId = orderedLookup(profile.values, "device_id") ?? ""
        let baseValues = mergedOrdered(profile.values, [
            ("version_code", "72232"),
            ("manifest_version_code", "72232"),
            ("update_version_code", "72232"),
            ("pv_player", "72232"),
            ("version_name", "7.2.2.32"),
        ])

        let activeSigner: RequestSigner
        if let cached = searchSignerCache, cached.deviceId == deviceId {
            activeSigner = cached.signer
        } else {
            let created = RequestSigner(device: baseValues, mobileV5: false)
            searchSignerCache = (deviceId, created)
            activeSigner = created
        }

        let now = Date()
        // Prune expired (>300s) or mismatched-device cursors; clear keyword cursors on fresh page 1
        searchCursors = searchCursors.filter { key, cur in
            let age = now.timeIntervalSince(cur.updatedAt)
            guard age >= 0 && age <= 300 && cur.deviceId == deviceId else { return false }
            if page == 1 && key.hasPrefix("\(tabType)|\(keyword)|") { return false }
            return true
        }

        let prevKey = "\(tabType)|\(keyword)|\(page - 1)"
        let cursor = searchCursors[prevKey]
        if page > 1 && cursor == nil {
            throw APIError.message("搜索结果已过期，请从第 1 页重新搜索")
        }
        if let c = cursor, !c.hasMore {
            rememberSearchCursor(
                key: "\(tabType)|\(keyword)|\(page)",
                cursor: AppSearchCursor(
                    searchId: c.searchId,
                    passback: c.passback,
                    offset: c.offset,
                    updatedAt: now,
                    hasMore: false,
                    deviceId: deviceId
                )
            )
            return CatalogPage(items: [], hasMore: false, ranking: nil)
        }

        var extra: [(String, String)] = [
            ("query", keyword),
            ("count", "20"),
            ("offset", String(cursor?.offset ?? ((page - 1) * 20))),
            ("tab_type", String(tabType)),
            ("bookshelf_search_plan", "4"),
            ("use_correct", "true"),
            ("user_is_login", "0"),
        ]
        if let c = cursor {
            if !c.searchId.isEmpty { extra.append(("search_id", c.searchId)) }
            if !c.passback.isEmpty { extra.append(("passback", c.passback)) }
        }

        let queryValues = mergedOrdered(baseValues, extra)
        let signed = try activeSigner.sign(
            base: "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v",
            values: queryValues,
            identity: queryValues
        )
        let raw = try await fetchSignedText(signed, cookie: profile.cookie, anonymous: true)
        let parsed = try Self.parseAppSearchPayload(raw, tabType: tabType, keyword: keyword)
        rememberSearchCursor(
            key: "\(tabType)|\(keyword)|\(page)",
            cursor: AppSearchCursor(
                searchId: parsed.searchId,
                passback: parsed.passback,
                offset: parsed.nextOffset,
                updatedAt: Date(),
                hasMore: parsed.hasMore,
                deviceId: deviceId
            )
        )
        return CatalogPage(items: parsed.items, hasMore: parsed.hasMore && page < 100, ranking: nil)
    }

    private func rememberSearchCursor(key: String, cursor: AppSearchCursor) {
        searchCursors[key] = cursor
        if searchCursors.count > 100, let oldest = searchCursors.min(by: { $0.value.updatedAt < $1.value.updatedAt })?.key {
            searchCursors.removeValue(forKey: oldest)
        }
    }

    // MARK: - Series Detail & Related Works

    func detail(seriesId: String) async throws -> SeriesDetail {
        if let cached = detailCache[seriesId] { return cached }
        guard Self.isNumericId(seriesId) else { throw APIError.message("剧集编号无效") }
        let loaderData = try await fetchRouterData("\(site)/detail?series_id=\(seriesId)")
        guard let detailPage = loaderData["detail_page"] as? [String: Any],
              let seriesObj = detailPage["seriesDetail"] as? [String: Any] else {
            throw APIError.message("剧集详情暂不可用")
        }
        let expected = max(
            0,
            Self.int(seriesObj, "episode_cnt"),
            Self.int(seriesObj["series_episode_info"] as? [String: Any] ?? [:], "episode_cnt")
        )
        let webEpisodes = Self.validEpisodes(seriesObj["vid_list"] as? [Any], expected: expected)
        let episodes: [String]
        if let webEpisodes {
            episodes = webEpisodes
        } else {
            episodes = try await fetchDirectoryEpisodes(seriesId: seriesId, expected: expected)
        }
        let parsed = Self.parseCard(seriesObj)
        let card = Series(
            id: seriesId,
            title: parsed.title,
            cover: parsed.cover,
            description: parsed.description,
            badge: parsed.badge.isEmpty ? "全 \(episodes.count) 集" : parsed.badge,
            tags: parsed.tags
        )
        let result = SeriesDetail(series: card, episodes: episodes)
        if detailCache.count > 24 { detailCache.removeAll() }
        detailCache[seriesId] = result
        return result
    }

    private func fetchDirectoryEpisodes(seriesId: String, expected: Int) async throws -> [String] {
        let hosts = ["api5-normal-sinfonlinea.fqnovel.com", "api5-normal-sinfonlineb.fqnovel.com"]
        var lastError: Error = APIError.message("完整分集暂不可用，请稍后重试")
        for host in hosts {
            do {
                let values = mergedOrdered(VendorConstants.deviceOrdered, [
                    ("book_id", seriesId),
                    ("need_version", "true"),
                ])
                let signed = try signer.sign(base: "https://\(host)/reading/bookapi/directory/all_items/v/", values: values)
                let body = try await fetchSignedText(signed)
                guard let root = try? JSONSerialization.jsonObject(with: Data(body.utf8)) as? [String: Any] else {
                    throw APIError.message("完整分集响应格式异常")
                }
                let code = root["code"] as? Int ?? root["Code"] as? Int
                let ok = (code == 0)
                    || ((root["message"] as? String)?.caseInsensitiveCompare("SUCCESS") == .orderedSame)
                if !ok {
                    if code == 101104 {
                        throw APIError.message("该剧暂不支持获取完整分集（错误码 101104），请先观看其他剧集。")
                    }
                    throw APIError.message("完整分集接口暂不可用")
                }
                let rows = (root["data"] as? [String: Any])?["item_data_list"] as? [[String: Any]] ?? []
                let ids = rows.map { Self.str($0, "item_id") }
                if let valid = Self.validEpisodes(ids, expected: expected) {
                    return valid
                }
                throw APIError.message("完整分集数据缺失或异常")
            } catch {
                lastError = error
            }
        }
        throw lastError
    }

    func related(seriesId: String) async throws -> [RelatedWork] {
        if let cached = relatedCache[seriesId] { return cached }
        guard Self.isNumericId(seriesId) else { return [] }
        let values = mergedOrdered(VendorConstants.deviceOrdered, [
            ("version_code", "72232"),
            ("manifest_version_code", "72232"),
            ("update_version_code", "72232"),
            ("pv_player", "72232"),
            ("version_name", "7.2.2.32"),
            ("scene", "10"),
            ("from", "detail_page_more_related"),
            ("book_id", seriesId),
            ("new_search_middle_page", "false"),
            ("bookstore_tab_type", "0"),
            ("query_history_removed", "false"),
            ("user_is_login", "0"),
            ("bookstore_tab", "0"),
            ("search_middle_page_version", "0"),
            ("pad_column_detail", "0"),
            ("hot_word_exchange", "false"),
            ("device_level", "3"),
            ("limit", "0"),
            ("offset", "0"),
            ("is_horizontal_screen", "false"),
            ("reader_single_col_from_ip_strategy", "false"),
        ])
        let hosts = [
            "api5-normal-sinfonlinec.fqnovel.com",
            "api5-normal-hl.fqnovel.com",
            "api5-normal-lf.fqnovel.com",
        ]
        for host in hosts {
            do {
                let signed = try signer.sign(base: "https://\(host)/reading/bookapi/plan/v:version/", values: values)
                let raw = try await fetchSignedText(signed)
                if raw.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { continue }
                let rows = Self.parseRelated(raw, currentId: seriesId)
                if relatedCache.count > 12 { relatedCache.removeAll() }
                relatedCache[seriesId] = rows
                return rows
            } catch {
                continue
            }
        }
        return []
    }

    // MARK: - Playback Stream Ladder (v5 Mobile + video_tab + Codec Negotiation)

    func streamLadder(episodeId: String) async throws -> StreamLadder {
        guard Self.isNumericId(episodeId) else { throw APIError.message("分集编号无效") }
        let profile = try await PlaybackDeviceSession.shared.profile()
        do {
            return try await fetchMobileStreamLadder(episodeId: episodeId, profile: profile)
        } catch APIError.emptyPlaybackModel {
            if let fresh = await PlaybackDeviceSession.shared.rotateIfAllowed() {
                return try await fetchMobileStreamLadder(episodeId: episodeId, profile: fresh)
            }
            throw APIError.emptyPlaybackModel
        }
    }

    private func fetchMobileStreamLadder(episodeId: String, profile: PlaybackDeviceSession.Profile) async throws -> StreamLadder {
        // 1. Primary current-app POST /novel/player/video_model/v1/ on reading.snssdk.com
        do {
            return try await mobilePostLadder(episodeId: episodeId, profile: profile, host: "reading.snssdk.com")
        } catch APIError.emptyPlaybackModel {
            // Fall through to video_tab multi-host GET + LF POST
        }

        // 2. Fallback GET /reading/bookapi/video_tab/multi_video_model/v1/ across PlayRetryPlan hosts
        for host in Self.playHosts {
            if let ladder = try? await mobileVideoTabLadder(episodeId: episodeId, profile: profile, host: host) {
                return ladder
            }
        }

        // 3. Final fallback POST on LF host
        return try await mobilePostLadder(episodeId: episodeId, profile: profile, host: Self.playHosts[2])
    }

    private func mobileQueryPairs(_ profile: PlaybackDeviceSession.Profile) -> [(String, String)] {
        [
            ("aid", "8662"),
            ("app_name", "novelread"),
            ("version_code", "74732"),
            ("version_name", "7.4.7.32"),
            ("update_version_code", "74732"),
            ("manifest_version_code", "74732"),
            ("os", "android"),
            ("ssmix", "a"),
            ("channel", "update_64"),
            ("device_platform", "android"),
            ("device_type", "25053RT47C"),
            ("device_brand", "Redmi"),
            ("os_version", "16"),
            ("os_api", "36"),
            ("ac", "wifi"),
            ("language", "zh"),
            ("host_abi", "arm64-v8a"),
            ("iid", orderedLookup(profile.values, "iid") ?? ""),
            ("cdid", orderedLookup(profile.values, "cdid") ?? ""),
            ("device_id", orderedLookup(profile.values, "device_id") ?? ""),
        ]
    }

    private func mobilePostLadder(
        episodeId: String,
        profile: PlaybackDeviceSession.Profile,
        host: String
    ) async throws -> StreamLadder {
        let now = Int64(Date().timeIntervalSince1970 * 1000.0)
        let payload: [String: Any] = [
            "video_id": episodeId,
            "video_id_type": 0,
            "device_level": 4,
            "need_all_video_definition": true,
            "need_mp4_align": false,
            "use_os_player": false,
            "video_platform": 1024,
            "source": 4,
            "from_video_id": "",
        ]
        let gzipBody = CryptoPrimitives.gzipCompress(try JSONSerialization.data(withJSONObject: payload))
        let signed = try profile.v5Signer.signPlayback(
            base: "https://\(host)/novel/player/video_model/v1/",
            values: mobileQueryPairs(profile),
            body: gzipBody,
            now: now
        )
        var req = URLRequest(url: URL(string: signed.url)!)
        req.httpMethod = "POST"
        req.httpBody = gzipBody
        req.setValue("okhttp/4.12.0", forHTTPHeaderField: "User-Agent")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        req.setValue("gzip", forHTTPHeaderField: "Content-Encoding")
        for (k, v) in signed.headers { req.setValue(v, forHTTPHeaderField: k) }

        let (data, response) = try await anonymousSession.data(for: req)
        guard let http = response as? HTTPURLResponse else { throw APIError.message("播放请求失败") }
        guard (200...299).contains(http.statusCode) else { throw APIError.http(http.statusCode) }
        if data.isEmpty { throw APIError.emptyPlaybackModel }
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw APIError.message("播放信息格式异常")
        }
        let code = (root["Code"] as? Int) ?? (root["code"] as? Int) ?? 0
        guard code == 0 else { throw APIError.message("上游拒绝播放请求（错误码 \(code)）") }
        guard let payloadData = root["data"] as? [String: Any] else { throw APIError.message("播放信息为空") }
        let entries = (payloadData["1004"] as? [String: Any]) ?? payloadData
        let model = Self.jsonDict(payloadData["video_model"])
            ?? Self.jsonDict((entries[episodeId] as? [String: Any])?["video_model"])
        guard let model else { throw APIError.message("没有可播放的视频资源") }
        return try await resolveCompatibleLadder(model: model)
    }

    private func mobileVideoTabLadder(
        episodeId: String,
        profile: PlaybackDeviceSession.Profile,
        host: String
    ) async throws -> StreamLadder {
        let now = Int64(Date().timeIntervalSince1970 * 1000.0)
        let values = mobileQueryPairs(profile) + [
            ("video_id", episodeId),
            ("video_id_type", "0"),
            ("device_level", "1"),
            ("need_all_video_definition", "1"),
            ("need_mp4_align", "0"),
            ("use_os_player", "0"),
            ("video_platform", "1024"),
            ("source", "0"),
            ("from_video_id", ""),
        ]
        let signed = try profile.v5Signer.signPlayback(
            base: "https://\(host)/reading/bookapi/video_tab/multi_video_model/v1/",
            values: values,
            body: Data(),
            now: now
        )
        var req = URLRequest(url: URL(string: signed.url)!)
        req.httpMethod = "GET"
        req.setValue(VendorConstants.mobileTabUA, forHTTPHeaderField: "User-Agent")
        req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Accept")
        req.setValue("zh-CN,zh;q=0.9", forHTTPHeaderField: "Accept-Language")
        for (k, v) in signed.headers {
            let lower = k.lowercased()
            if lower == "x-ss-stub" || lower == "content-type" || lower == "content-encoding" { continue }
            req.setValue(v, forHTTPHeaderField: k)
        }
        let (data, response) = try await anonymousSession.data(for: req)
        guard let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode), !data.isEmpty else {
            throw APIError.emptyPlaybackModel
        }
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              ((root["code"] as? Int) ?? (root["Code"] as? Int) ?? -1) == 0,
              let dataDict = root["data"] as? [String: Any] else {
            throw APIError.emptyPlaybackModel
        }
        let rows = (dataDict["video_model_data"] as? [String: Any]) ?? dataDict
        let row = (rows[episodeId] as? [String: Any]) ?? rows.values.compactMap { $0 as? [String: Any] }.first
        guard let model = Self.jsonDict(row?["video_model"]) else { throw APIError.emptyPlaybackModel }
        return try await resolveCompatibleLadder(model: model)
    }

    private func resolveCompatibleLadder(model: [String: Any]) async throws -> StreamLadder {
        var candidates = Self.parseRenditions(model)
        if !candidates.isEmpty { return StreamLadder(renditions: candidates) }
        guard let fallbackStr = Self.extractFallbackUrl(model),
              var comps = URLComponents(string: fallbackStr) else {
            throw APIError.message("没有可播放的兼容清晰度")
        }
        for codec in ["1", "3"] {
            var q = comps.queryItems ?? []
            q.removeAll { $0.name == "codec_type" }
            q.append(URLQueryItem(name: "codec_type", value: codec))
            comps.queryItems = q
            guard let url = comps.url else { continue }
            var req = URLRequest(url: url)
            req.setValue("application/json", forHTTPHeaderField: "Accept")
            if let (data, resp) = try? await anonymousSession.data(for: req),
               let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode),
               let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
               let info = (root["video_info"] as? [String: Any])?["data"] as? [String: Any] {
                let extra = Self.parseRenditions(info)
                for r in extra where !candidates.contains(where: { $0.url == r.url }) {
                    candidates.append(r)
                }
                if !candidates.isEmpty { return StreamLadder(renditions: candidates) }
            }
        }
        throw APIError.message("本集暂无兼容清晰度，请尝试切换其他集数")
    }

    // MARK: - Danmaku & Episode Comments

    func timedDanmaku(seriesId: String, episodeId: String, startMs: Int64, durationMs: Int64, cursor: String = "") async throws -> DanmakuWindow {
        let profile = try await PlaybackDeviceSession.shared.profile()
        let payload: [String: Any] = [
            "comment_source": 601,
            "server_channel": 1000,
            "group_id": episodeId,
            "group_type": 30,
            "comment_type": 20,
            "sort": 1,
            "count": 90,
            "cursor": cursor,
            "aid": 8662,
            "compliance_status": 0,
            "business_param": [
                "book_id": seriesId,
                "start_offset_time": startMs,
                "playlet_item_duration": durationMs,
                "need_danmaku_guide_type": [1, 3, 4, 2],
            ],
        ]
        let body = try JSONSerialization.data(withJSONObject: payload)
        let values = mergedOrdered(profile.values, [
            ("aid", "8662"),
            ("version_code", "74332"),
            ("version_name", "7.4.3.32"),
            ("manifest_version_code", "74332"),
            ("update_version_code", "74332"),
            ("pv_player", "74332"),
        ])
        let base = "https://api5-normal-sinfonlineb.fqnovel.com/novel/commentapi/comment/list/\(episodeId)/v1/"
        let signed = try profile.commentSigner.signPlayback(base: base, values: values, body: body)
        var req = URLRequest(url: URL(string: signed.url)!)
        req.httpMethod = "POST"
        req.httpBody = body
        for (k, v) in signed.headers { req.setValue(v, forHTTPHeaderField: k) }
        req.setValue("com.phoenix.read/74332 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3)", forHTTPHeaderField: "User-Agent")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        req.setValue("0", forHTTPHeaderField: "X-XS-From-Web")
        req.setValue("2", forHTTPHeaderField: "Sdk-Version")
        req.setValue("601", forHTTPHeaderField: "Comment-Source")
        req.setValue("1000", forHTTPHeaderField: "Server-Channel")
        if !profile.cookie.isEmpty { req.setValue(profile.cookie, forHTTPHeaderField: "Cookie") }

        let (data, resp) = try await anonymousSession.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode),
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              (root["code"] as? Int) == 0,
              let d = root["data"] as? [String: Any],
              let extra = d["extra"] as? [String: Any],
              let nextRaw = (extra["next_query_danmaku_list_time"] as? NSNumber)?.int64Value,
              nextRaw > startMs else {
            throw APIError.message("弹幕读取暂不可用")
        }
        let endMs = min(nextRaw, durationMs)
        let atEnd = nextRaw >= durationMs
        let rows = d["data_list"] as? [[String: Any]] ?? []
        var items: [DanmakuItem] = []
        var seen = Set<String>()
        for row in rows.prefix(300) {
            guard let comment = row["comment"] as? [String: Any],
                  let common = comment["common"] as? [String: Any],
                  let expand = comment["expand"] as? [String: Any],
                  Self.str(common, "group_id") == episodeId,
                  Self.int(common, "status", fallback: -1) == 1 else { continue }
            let t = (expand["offset_time"] as? NSNumber)?.int64Value ?? -1
            guard t >= startMs && t < endMs else { continue }
            let id = String(Self.str(comment, "comment_id").prefix(120))
            let rawText = Self.str(common["content"] as? [String: Any] ?? [:], "text")
            let text = String(rawText.replacingOccurrences(of: "\n", with: " ").trimmingCharacters(in: .whitespacesAndNewlines).prefix(180))
            guard !id.isEmpty, !text.isEmpty, seen.insert(id).inserted else { continue }
            items.append(DanmakuItem(id: id, text: text, timeMs: t))
            if items.count >= 90 { break }
        }
        let info = d["common_list_info"] as? [String: Any]
        let hasMore = !atEnd && ((info?["has_more"] as? Bool) ?? false)
        let nextCursor = atEnd ? "" : Self.str(info ?? [:], "cursor")
        return DanmakuWindow(
            startMs: startMs,
            nextMs: endMs,
            nextCursor: nextCursor,
            hasMore: hasMore,
            items: items.sorted { $0.timeMs < $1.timeMs }
        )
    }

    func episodeComments(seriesId: String, episodeId: String, cursor: String = "") async throws -> CommentPage {
        let now = Int64(Date().timeIntervalSince1970 * 1000.0)
        let queryDict: [String: String] = [
            "aid": "8662", "app_name": "novelread", "version_code": "73532", "version_name": "7.3.5.32",
            "manifest_version_code": "73532", "update_version_code": "73532", "channel": "update_64",
            "device_platform": "android", "os": "android", "ssmix": "a", "device_type": "25053RT47C",
            "device_brand": "Redmi", "language": "zh", "os_api": "36", "os_version": "16",
            "resolution": "1280*2772", "dpi": "520", "ac": "wifi",
            "device_id": "7397450988462912345", "iid": "7397450988462912346",
            "_rticket": String(now),
        ]
        let sortedPairs = queryDict.sorted { $0.key < $1.key }
        let encoded = RequestSigner.encodeQuery(sortedPairs)
        let payload: [String: Any] = [
            "comment_source": 4, "server_channel": 18, "group_id": episodeId,
            "group_type": 30, "comment_type": 4, "sort": 1, "need_count": true,
            "count": 20, "cursor": cursor, "aid": 8662, "compliance_status": 0,
            "business_param": ["book_id": seriesId, "req_type": 0],
        ]
        let body = try JSONSerialization.data(withJSONObject: payload)
        var req = URLRequest(url: URL(string: "https://api5-normal-sinfonlineb.fqnovel.com/novel/commentapi/comment/list/\(episodeId)/v1/?\(encoded)")!)
        req.httpMethod = "POST"
        req.httpBody = body
        req.setValue("com.phoenix.read/73532 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)", forHTTPHeaderField: "User-Agent")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        req.setValue("0", forHTTPHeaderField: "X-XS-From-Web")
        req.setValue("2", forHTTPHeaderField: "Sdk-Version")
        req.setValue("4", forHTTPHeaderField: "Comment-Source")
        req.setValue("18", forHTTPHeaderField: "Server-Channel")
        for (k, v) in try commentSigner.headers(query: encoded, now: now) {
            req.setValue(v, forHTTPHeaderField: k)
        }
        let (data, resp) = try await anonymousSession.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode),
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              (root["code"] as? Int) == 0,
              let d = root["data"] as? [String: Any],
              let info = d["common_list_info"] as? [String: Any] else {
            throw APIError.message("评论暂时无法加载")
        }
        let rows = d["data_list"] as? [[String: Any]] ?? []
        var items: [CommentItem] = []
        var seen = Set<String>()
        for row in rows.prefix(100) {
            guard let comment = row["comment"] as? [String: Any],
                  let common = comment["common"] as? [String: Any],
                  Self.int(common, "status", fallback: -1) == 1 else { continue }
            let id = Self.str(comment, "comment_id")
            let content = Self.str(common["content"] as? [String: Any] ?? [:], "text")
            guard !id.isEmpty, !content.isEmpty, seen.insert(id).inserted else { continue }
            let baseInfo = (common["user_info"] as? [String: Any])?["base_info"] as? [String: Any] ?? [:]
            let author = Self.str(baseInfo, "user_name").isEmpty ? "观众" : Self.str(baseInfo, "user_name")
            let avatar = Self.str(baseInfo, "user_avatar")
            let created = (common["create_timestamp"] as? NSNumber)?.int64Value ?? 0
            let likes = ((comment["stat"] as? [String: Any])?["digg_count"] as? NSNumber)?.int64Value ?? 0
            items.append(CommentItem(id: id, author: author, avatar: avatar.hasPrefix("https://") ? avatar : "", content: content, created: max(0, created), likes: max(0, likes)))
        }
        let hasMore = (info["has_more"] as? Bool) ?? false
        let next = hasMore ? Self.str(info, "cursor") : ""
        let total = max(0, (info["total"] as? NSNumber)?.int64Value ?? Int64(items.count))
        return CommentPage(total: total, items: items, nextCursor: next, hasMore: hasMore)
    }

    // MARK: - HTTP & Parsers

    private func fetchText(_ urlString: String, keepFullUA: Bool = false) async throws -> String {
        guard let url = URL(string: urlString) else { throw APIError.message("请求地址无效") }
        var req = URLRequest(url: url)
        req.setValue("zh-CN,zh;q=0.9", forHTTPHeaderField: "Accept-Language")
        if url.host == "hongguoduanju.com" {
            req.setValue("\(site)/", forHTTPHeaderField: "Referer")
            req.setValue(keepFullUA ? VendorConstants.videoUA : "Mozilla/5.0", forHTTPHeaderField: "User-Agent")
        } else {
            req.setValue(VendorConstants.videoUA, forHTTPHeaderField: "User-Agent")
        }
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else { throw APIError.message("网络请求失败") }
        guard (200...299).contains(http.statusCode) else { throw APIError.http(http.statusCode) }
        return String(data: data, encoding: .utf8) ?? ""
    }

    private func fetchSignedText(
        _ signed: RequestSigner.SignedRequest,
        cookie: String = "",
        anonymous: Bool = false
    ) async throws -> String {
        guard let url = URL(string: signed.url) else { throw APIError.message("请求地址无效") }
        var req = URLRequest(url: url)
        req.setValue(VendorConstants.videoUA, forHTTPHeaderField: "User-Agent")
        req.setValue("zh-CN,zh;q=0.9", forHTTPHeaderField: "Accept-Language")
        for (k, v) in signed.headers { req.setValue(v, forHTTPHeaderField: k) }
        if !cookie.isEmpty {
            req.setValue(cookie, forHTTPHeaderField: "Cookie")
        }
        if let body = signed.body {
            req.httpMethod = "POST"
            req.httpBody = body
            req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        }
        let transport = anonymous ? anonymousSession : session
        let (data, resp) = try await transport.data(for: req)
        guard let http = resp as? HTTPURLResponse else { throw APIError.message("网络请求失败") }
        guard (200...299).contains(http.statusCode) else { throw APIError.http(http.statusCode) }
        return String(data: data, encoding: .utf8) ?? ""
    }

    private func fetchRouterData(_ urlString: String) async throws -> [String: Any] {
        let html = try await fetchText(urlString)
        let router = try Self.extractRouter(html)
        guard let loaderData = router["loaderData"] as? [String: Any] else {
            throw APIError.message("页面数据不完整")
        }
        return loaderData
    }

    static func extractRouter(_ html: String) throws -> [String: Any] {
        guard let marker = html.range(of: "_ROUTER_DATA"),
              let firstBrace = html[marker.lowerBound...].firstIndex(of: "{") else {
            throw APIError.message("页面没有内容数据")
        }
        var depth = 0
        var quoted = false
        var escaped = false
        var idx = firstBrace
        while idx < html.endIndex {
            let ch = html[idx]
            if quoted {
                if escaped { escaped = false }
                else if ch == "\\" { escaped = true }
                else if ch == "\"" { quoted = false }
            } else {
                switch ch {
                case "\"": quoted = true
                case "{", "[": depth += 1
                case "}", "]":
                    depth -= 1
                    if depth == 0 {
                        let slice = String(html[firstBrace...idx])
                        guard let obj = try? JSONSerialization.jsonObject(with: Data(slice.utf8)) as? [String: Any] else {
                            throw APIError.message("页面数据解析失败")
                        }
                        return obj
                    }
                default: break
                }
            }
            idx = html.index(after: idx)
        }
        throw APIError.message("页面数据不完整")
    }

    private static func parseRankHTML(_ html: String, page: Int, board: RankBoard) throws -> CatalogPage {
        let route = (try? extractRouter(html)["loaderData"] as? [String: Any])?[board.loader] as? [String: Any]
        let updatedText = str(route ?? [:], "updatedText")
        var payloads: [[String: Any]] = []
        if let content = route?["content"] as? [String: Any] {
            payloads.append(content)
        }
        // Extract deferred script[data-fn-name][data-fn-args] JSON payloads without Jsoup
        let pattern = #"data-fn-name="([^"]+)"[^>]*data-fn-args="([^"]+)""#
        if let regex = try? NSRegularExpression(pattern: pattern) {
            let ns = html as NSString
            let matches = regex.matches(in: html, range: NSRange(location: 0, length: ns.length))
            for m in matches {
                let fnName = ns.substring(with: m.range(at: 1))
                guard fnName == "r" || fnName == "mergeLoaderData" else { continue }
                let rawArgs = htmlUnescape(ns.substring(with: m.range(at: 2)))
                guard let args = try? JSONSerialization.jsonObject(with: Data(rawArgs.utf8)) as? [Any],
                      (args.first as? String) == board.loader else { continue }
                var candidate: Any?
                if fnName == "r", args.count >= 3, (args[1] as? String) == "content" {
                    candidate = args[2]
                } else if fnName == "mergeLoaderData", args.count >= 2, let list = args[1] as? [[String: Any]] {
                    if let hit = list.first(where: { str($0, "key") == "content" && str($0, "routerDataFnName") == "p" }),
                       let fnArgs = hit["routerDataFnArgs"] as? [Any] {
                        candidate = fnArgs.first
                    }
                }
                if let dict = jsonDict(candidate) { payloads.append(dict) }
            }
        }
        for payload in payloads {
            guard (payload["isSuccess"] as? Bool) == true,
                  let rows = payload["rankList"] as? [[String: Any]],
                  let pagination = payload["pagination"] as? [String: Any] else { continue }
            let totalPages = int(pagination, "totalPages")
            guard totalPages >= 1 else { continue }
            var positions: [String: RankPosition] = [:]
            var items: [Series] = []
            for row in rows {
                let id = str(row, "seriesId").isEmpty ? str(row, "id") : str(row, "seriesId")
                let title = str(row, "title")
                guard isNumericId(id), !title.isEmpty else { continue }
                let count = int(row, "episodeCount", fallback: (row["episodeVids"] as? [Any])?.count ?? 0)
                let tags = (row["tags"] as? [String] ?? []).prefix(5).joined(separator: " · ")
                let metrics = [str(row, "scoreText"), str(row, "favoriteText"), str(row, "likeText")]
                    .filter { !$0.isEmpty }.joined(separator: " · ")
                if positions[id] == nil {
                    let rankVal = int(row, "rank")
                    positions[id] = RankPosition(rank: rankVal > 0 ? rankVal : nil, heat: str(row, "heatText"), metrics: metrics)
                }
                items.append(Series(
                    id: id,
                    title: title,
                    cover: cleanUrl(str(row, "cover")),
                    description: str(row, "description"),
                    badge: count > 0 ? "全 \(count) 集" : str(row, "heatText"),
                    tags: tags
                ))
            }
            let deduped = dedupeValid(items)
            return CatalogPage(
                items: deduped,
                hasMore: !deduped.isEmpty && page < min(totalPages, 100),
                ranking: RankMeta(positions: positions, totalPages: min(totalPages, 100), updatedText: updatedText)
            )
        }
        throw APIError.message("剧集榜单暂不可用，请稍后刷新")
    }

    private static func parseFilteredDiscovery(_ raw: String, cursor: DiscoveryCursor?) throws -> FilteredDiscoveryPage {
        guard let root = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
              int(root, "code", fallback: -1) == 0,
              let data = root["data"] as? [String: Any],
              let rows = data["video_data"] as? [[String: Any]] else {
            throw APIError.message("分类服务暂不可用")
        }
        var items: [Series] = []
        for video in rows {
            let id = str(video, "series_id")
            let title = str(video, "title")
            guard isNumericId(id), !title.isEmpty else { continue }
            var tagNames: [String] = []
            if let schemaStr = video["category_schema"] as? String,
               let arr = try? JSONSerialization.jsonObject(with: Data(schemaStr.utf8)) as? [[String: Any]] {
                tagNames = arr.compactMap { let n = str($0, "name"); return n.isEmpty ? nil : n }
            }
            let count = int(video, "episode_cnt")
            items.append(Series(
                id: id,
                title: title,
                cover: cleanUrl(str(video, "cover")),
                description: str(video, "video_desc"),
                badge: count > 0 ? "共 \(count) 集" : "",
                tags: tagNames.prefix(8).joined(separator: " · ")
            ))
        }
        var groups: [DiscoveryGroup] = []
        var seenTypes = Set<String>()
        for row in (data["selector_rows"] as? [[String: Any]] ?? []) {
            let type = str(row, "type")
            guard let label = DiscoverySelection.labelMap[type], seenTypes.insert(type).inserted else { continue }
            var seenIds = Set<String>()
            var options: [DiscoveryFilter] = []
            for item in (row["items"] as? [[String: Any]] ?? []) {
                let fid = str(item, "selector_item_id")
                let name = str(item, "show_name")
                if !fid.isEmpty && !name.isEmpty && seenIds.insert(fid).inserted {
                    options.append(DiscoveryFilter(id: fid, label: name))
                }
            }
            groups.append(DiscoveryGroup(type: type, label: label, options: options))
        }
        let page = cursor?.page ?? 1
        let more = ((data["has_more"] as? Bool) ?? false) && page < 100
        var nextCursor: DiscoveryCursor?
        if more {
            let offset = int(data, "next_offset", fallback: -1)
            let session = str(data, "session_id").isEmpty ? (cursor?.session ?? "") : str(data, "session_id")
            if offset > (cursor?.offset ?? 0) && !session.isEmpty {
                nextCursor = DiscoveryCursor(offset: offset, session: session, page: page + 1)
            }
        }
        return FilteredDiscoveryPage(items: dedupeValid(items), groups: groups, next: nextCursor)
    }

    private static func parseRelated(_ raw: String, currentId: String) -> [RelatedWork] {
        guard let root = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
              int(root, "code", fallback: -1) == 0,
              let cells = root["data"] as? [[String: Any]] else { return [] }
        var seen = Set<String>()
        var out: [RelatedWork] = []
        for cell in cells where int(cell, "show_type") == 547 || str(cell, "cell_name") == "相关作品" {
            for row in (cell["video_data"] as? [[String: Any]] ?? []) {
                let id = str(row, "series_id")
                let title = str(row, "title")
                let type = int(row, "content_type")
                guard id != currentId, isNumericId(id), !title.isEmpty, (type == 1004 || type == 1007),
                      seen.insert(id).inserted else { continue }
                let upcoming = type == 1007
                let count = int(row, "episode_cnt")
                if !upcoming && ((row["disable_play"] as? Bool) == true || count <= 0) { continue }
                let rawTag = str(row["tag_info"] as? [String: Any] ?? [:], "text")
                let seasonIndex = max(0, int(row, "season_index"))
                let season = rawTag.isEmpty ? (seasonIndex > 0 ? "第\(seasonIndex)季" : "") : rawTag
                out.append(RelatedWork(
                    series: Series(
                        id: id,
                        title: title,
                        cover: cleanUrl(str(row, "cover")),
                        description: str(row, "video_desc"),
                        badge: upcoming ? "待上线" : "全 \(count) 集"
                    ),
                    season: season,
                    upcoming: upcoming,
                    seasonIndex: seasonIndex
                ))
            }
        }
        return out.sorted { ($0.seasonIndex > 0 ? $0.seasonIndex : Int.max) < ($1.seasonIndex > 0 ? $1.seasonIndex : Int.max) }
    }

    static func parseRenditions(_ model: [String: Any]) -> [Rendition] {
        var entries: [(String, [String: Any])] = []
        if let dict = model["video_list"] as? [String: Any] {
            for (k, v) in dict {
                if let d = v as? [String: Any] { entries.append((k, d)) }
            }
        } else if let arr = model["video_list"] as? [[String: Any]] {
            entries = arr.map { ("", $0) }
        }
        let seed = str(model, "key_seed").isEmpty ? nil : CryptoPrimitives.decodeBase64Lenient(str(model, "key_seed"))
        var out: [Rendition] = []
        for (name, entry) in entries {
            let meta = entry["video_meta"] as? [String: Any] ?? [:]
            let codecAll = [str(entry, "codec_type"), str(entry, "gear_des_key"), str(meta, "codec_type")]
                .joined(separator: " ").lowercased()
            if codecAll.contains("bytevc2") || codecAll.contains("bvc2") { continue }
            let enc = entry["encrypt_info"] as? [String: Any]
            let spadeRaw = str(enc ?? [:], "spade_a").isEmpty ? str(entry, "spade_a") : str(enc ?? [:], "spade_a")
            let key: Data? = spadeRaw.isEmpty ? nil : (try? MediaCrypto.deriveKey(spadeRaw))
            if let enc, key == nil {
                let encFlag = enc["encrypt"]
                let unencrypted = (encFlag as? Bool == false) || (encFlag as? Int == 0) || (encFlag as? String == "0") || (encFlag as? String == "false")
                if !unencrypted { continue }
            }
            func decodeField(_ field: String) -> String? {
                let raw = cleanUrl(str(entry, field))
                guard !raw.isEmpty else { return nil }
                if raw.hasPrefix("https://") || raw.hasPrefix("http://") { return raw }
                if let seed, let decrypted = try? MediaCrypto.decryptUrl(raw, seed: seed),
                   decrypted.hasPrefix("https://") || decrypted.hasPrefix("http://") {
                    return decrypted
                }
                if let b64 = CryptoPrimitives.decodeBase64Lenient(raw),
                   let s = String(data: b64, encoding: .utf8),
                   s.hasPrefix("https://") || s.hasPrefix("http://") {
                    return s
                }
                return nil
            }
            let backup = decodeField("backup_url_1")
            guard let resolved = decodeField("main_url") ?? decodeField("play_url") ?? backup else { continue }
            let w = [int(entry, "vwidth"), int(meta, "vwidth"), int(entry, "width"), int(meta, "width")].first { $0 > 0 } ?? 0
            let h = [int(entry, "vheight"), int(meta, "vheight"), int(entry, "height"), int(meta, "height")].first { $0 > 0 } ?? 0
            let dimStr = (w > 0 && h > 0) ? String(min(w, h)) : ""
            let qHint = [str(entry, "quality_desc"), str(meta, "definition"), dimStr, str(entry, "height"), str(entry, "vheight"), str(entry, "quality"), name]
                .first { !$0.isEmpty } ?? ""
            let quality = qualityNumber(qHint)
            let codecLabel = (str(entry, "codec_type").isEmpty ? str(meta, "codec_type") : str(entry, "codec_type")).lowercased()
            out.append(Rendition(
                quality: quality,
                codec: codecLabel,
                width: w > 0 ? w : nil,
                height: h > 0 ? h : nil,
                url: resolved,
                key: key,
                backupUrl: backup == resolved ? nil : backup
            ))
        }
        return out
    }

    private static func extractFallbackUrl(_ model: [String: Any]) -> String? {
        let raw = model["fallback_api"]
        var value = ""
        if let arr = raw as? [String], let first = arr.first {
            value = first
        } else if let dict = jsonDict(raw) {
            value = str(dict, "fallback_api")
        } else if let s = raw as? String {
            value = s
        }
        let cleaned = cleanUrl(value).trimmingCharacters(in: .whitespacesAndNewlines)
        return cleaned.hasPrefix("https://") ? cleaned : nil
    }

    private static func parseCard(_ item: [String: Any]) -> Series {
        let o = (item["video_data"] as? [String: Any]) ?? item
        let count = int(o, "episode_cnt", fallback: int(o["series_episode_info"] as? [String: Any] ?? [:], "episode_cnt"))
        let tagsRaw = (o["tags"] as? [Any]) ?? (o["category_list"] as? [Any]) ?? []
        let tags = tagsRaw.prefix(5).compactMap { el -> String? in
            if let d = el as? [String: Any] { let n = str(d, "name"); return n.isEmpty ? nil : n }
            if let s = el as? String, !s.isEmpty { return s }
            return nil
        }.joined(separator: " · ")
        let title = str(o, "series_name").isEmpty
            ? (str(o, "series_title").isEmpty ? str(item, "name") : str(o, "series_title"))
            : str(o, "series_name")
        let right = str(o, "episode_right_text")
        return Series(
            id: str(o, "series_id"),
            title: title,
            cover: cleanUrl(str(o, "series_cover")),
            description: str(o, "series_intro"),
            badge: right.isEmpty ? (count > 0 ? "全 \(count) 集" : "") : right,
            tags: tags
        )
    }

    struct AppSearchParsedPage: Sendable {
        let items: [Series]
        let hasMore: Bool
        let searchId: String
        let passback: String
        let nextOffset: Int?
    }

    static func parseAppSearchPayload(_ body: String, tabType: Int, keyword: String) throws -> AppSearchParsedPage {
        let cleaned = body.hasPrefix("\u{FEFF}") ? String(body.dropFirst()) : body
        guard !cleaned.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw APIError.message("搜索服务返回空内容，请稍后重试")
        }
        guard let root = try? JSONSerialization.jsonObject(with: Data(cleaned.utf8)) as? [String: Any] else {
            throw APIError.message("搜索服务返回了无法识别的内容，请稍后重试")
        }
        let code = int(root, "code", fallback: int(root, "Code", fallback: -1))
        guard code == 0 else {
            throw APIError.message("搜索服务暂不可用（错误码 \(code)），请稍后重试")
        }
        let tabs = (root["search_tabs"] as? [[String: Any]])
            ?? ((root["data"] as? [String: Any])?["search_tabs"] as? [[String: Any]])
        guard let tabs else {
            throw APIError.message("搜索数据格式已变化，需要更新内容接口")
        }
        guard let tab = tabs.first(where: { int($0, "tab_type", fallback: -1) == tabType }) else {
            throw APIError.message("搜索分类暂不可用，请稍后重试")
        }
        guard let rows = tab["data"] as? [[String: Any]] else {
            throw APIError.message("搜索列表格式已变化，需要更新内容接口")
        }

        var items: [Series] = []
        for cell in rows {
            var cells: [[String: Any]] = [cell]
            if let embedded = jsonDict(cell["lynx_data"]),
               let nested = embedded["cell_data"] as? [[String: Any]] {
                cells.append(contentsOf: nested)
            }
            for row in cells {
                let videos: [[String: Any]]
                if let arr = row["video_data"] as? [[String: Any]] {
                    videos = arr
                } else if let obj = row["video_data"] as? [String: Any] {
                    videos = [obj]
                } else {
                    videos = []
                }
                for video in videos {
                    let id = firstNonEmpty(
                        str(video, "series_id"),
                        str(row, "book_id"),
                        str(row, "search_result_id")
                    )
                    let highlightTitle = str(
                        (row["search_high_light"] as? [String: Any])?["title"] as? [String: Any] ?? [:],
                        "text"
                    )
                    let rawTitle = firstNonEmpty(
                        str(video, "series_name"),
                        str(video, "series_title"),
                        str(video, "title"),
                        highlightTitle,
                        str(row, "cell_name")
                    )
                    let title = stripHTMLTags(rawTitle)
                    guard isNumericId(id), !title.isEmpty else { continue }
                    let count = int(video, "episode_cnt")
                    let cover = cleanUrl(firstNonEmpty(
                        str(video, "cover"),
                        str(video, "cover_url"),
                        str(video, "series_cover")
                    ))
                    let desc = firstNonEmpty(str(video, "video_desc"), str(video, "series_intro"))
                    let badge = count > 0 ? "全 \(count) 集" : str(video, "rec_text")
                    items.append(Series(
                        id: id,
                        title: title,
                        cover: cover,
                        description: desc,
                        badge: badge,
                        tags: str(video, "sub_title")
                    ))
                }
            }
        }

        let hasMore: Bool
        if let b = tab["has_more"] as? Bool {
            hasMore = b
        } else if let n = tab["has_more"] as? NSNumber {
            hasMore = n.intValue != 0
        } else if let s = tab["has_more"] as? String {
            hasMore = s == "1" || s.caseInsensitiveCompare("true") == .orderedSame
        } else {
            hasMore = false
        }

        let nextOffsetStr = str(tab, "next_offset")
        let nextOffset = Int(nextOffsetStr).flatMap { $0 >= 0 ? $0 : nil }
        return AppSearchParsedPage(
            items: prioritizeSearch(dedupeValid(items), keyword: keyword),
            hasMore: hasMore,
            searchId: str(tab, "search_id"),
            passback: str(tab, "passback"),
            nextOffset: nextOffset
        )
    }

    static func prioritizeSearch(_ items: [Series], keyword: String) -> [Series] {
        let q = normalizedSearchKey(keyword)
        guard !q.isEmpty else { return items }
        if q.contains(where: { $0.isASCII && $0.isLetter }) && q.allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber) }) {
            return items
        }
        let seriesQuery = q.replacingOccurrences(
            of: #"第[零〇一二三四五六七八九十百千万两0-9]+[季部集]"#,
            with: "",
            options: .regularExpression
        )
        let matching = items.filter { item in
            let t = normalizedSearchKey(item.title)
            return t.contains(q) || (seriesQuery.count >= 2 && t.contains(seriesQuery))
        }
        return matching.sorted { a, b in
            let ta = normalizedSearchKey(a.title)
            let tb = normalizedSearchKey(b.title)
            func rank(_ t: String) -> Int {
                if t == q { return 0 }
                if t.hasPrefix(q) { return 1 }
                if t.contains(q) { return 2 }
                return 3
            }
            return rank(ta) < rank(tb)
        }
    }

    private static func normalizedSearchKey(_ value: String) -> String {
        value.precomposedStringWithCompatibilityMapping
            .lowercased()
            .filter { $0.isLetter || $0.isNumber }
    }

    private static func stripHTMLTags(_ value: String) -> String {
        let noTags = value.replacingOccurrences(of: #"<[^>]+>"#, with: "", options: .regularExpression)
        return htmlUnescape(noTags).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func firstNonEmpty(_ values: String...) -> String {
        values.first(where: { !$0.isEmpty }) ?? ""
    }

    private static func validEpisodes(_ raw: [Any]?, expected: Int) -> [String]? {
        guard let raw else { return nil }
        let ids = raw.compactMap { v -> String? in
            if let s = v as? String { return s }
            if let n = v as? NSNumber { return n.stringValue }
            return nil
        }
        guard !ids.isEmpty, ids.count >= expected, ids.allSatisfy(isNumericId), Set(ids).count == ids.count else {
            return nil
        }
        return ids
    }

    private static func dedupeValid(_ rows: [Series]) -> [Series] {
        var seen = Set<String>()
        var out: [Series] = []
        for s in rows where isNumericId(s.id) && !s.title.isEmpty && seen.insert(s.id).inserted {
            out.append(s)
        }
        return out
    }

    static func qualityNumber(_ value: String) -> Int {
        for q in [2160, 1440, 1080, 720, 576, 540, 480, 360] {
            if value.contains(String(q)) { return q }
        }
        let map = ["1920": 1080, "1280": 720, "1024": 576, "854": 480, "640": 360]
        if let mapped = map[value] { return mapped }
        return Int(value) ?? 0
    }

    static func isNumericId(_ s: String) -> Bool {
        !s.isEmpty && s.count <= 30 && s.allSatisfy { $0 >= "0" && $0 <= "9" }
    }

    static func cleanUrl(_ s: String) -> String {
        s.replacingOccurrences(of: "\\/", with: "/")
            .replacingOccurrences(of: "\\u002F", with: "/", options: .caseInsensitive)
            .replacingOccurrences(of: "\\u0026", with: "&")
            .replacingOccurrences(of: "&amp;", with: "&")
    }

    private static func htmlUnescape(_ s: String) -> String {
        s.replacingOccurrences(of: "&quot;", with: "\"")
            .replacingOccurrences(of: "&#34;", with: "\"")
            .replacingOccurrences(of: "&amp;", with: "&")
            .replacingOccurrences(of: "&lt;", with: "<")
            .replacingOccurrences(of: "&gt;", with: ">")
            .replacingOccurrences(of: "&#39;", with: "'")
    }

    private static func jsonDict(_ value: Any?) -> [String: Any]? {
        if let d = value as? [String: Any] { return d }
        if let s = value as? String, let data = s.data(using: .utf8) {
            return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
        }
        return nil
    }

    private static func str(_ dict: [String: Any], _ key: String) -> String {
        guard let v = dict[key], !(v is NSNull) else { return "" }
        if let s = v as? String { return s.trimmingCharacters(in: .whitespacesAndNewlines) }
        if let n = v as? NSNumber { return n.stringValue }
        return ""
    }

    private static func int(_ dict: [String: Any], _ key: String, fallback: Int = 0) -> Int {
        guard let v = dict[key], !(v is NSNull) else { return fallback }
        if let n = v as? NSNumber { return n.intValue }
        if let s = v as? String, let parsed = Int(s) { return parsed }
        return fallback
    }
}
