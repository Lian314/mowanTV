// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

private struct PlayerLaunchRequest: Identifiable {
    let id = UUID()
    let detail: SeriesDetail
    let episodeIndex: Int
    let startPositionMs: Int64
}

struct SeriesDetailView: View {
    let series: Series
    let palette: InkPalette
    let onSelectSeries: (Series) -> Void

    @Environment(\.horizontalSizeClass) private var hSize
    @State private var library = LibraryStore.shared
    @State private var detail: SeriesDetail?
    @State private var related: [RelatedWork] = []
    @State private var loading = true
    @State private var errorMessage: String?
    @State private var selectedGroup = 0
    @State private var launchRequest: PlayerLaunchRequest?

    private let pageSize = 20

    var body: some View {
        ZStack {
            InkBackdropView(palette: palette)

            ScrollView {
                VStack(alignment: .leading, spacing: 22) {
                    headerCard

                    if loading && detail == nil {
                        ProgressView("正在展开分集目录…")
                            .tint(palette.accentSecondary)
                            .foregroundStyle(palette.muted)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 48)
                    } else if let errorMessage, detail == nil {
                        InkEmptyState(
                            icon: "exclamationmark.triangle",
                            title: "剧集详情加载失败",
                            message: errorMessage,
                            actionTitle: "重试",
                            palette: palette
                        ) {
                            Task { await loadData() }
                        }
                    } else if let detail {
                        if !related.isEmpty {
                            relatedSection
                        }
                        episodesSection(detail: detail)
                    }
                }
                .padding(.horizontal, hSize == .regular ? 28 : 16)
                .padding(.top, 12)
                .padding(.bottom, 36)
            }
        }
        .navigationTitle(detail?.series.title ?? series.title)
        .navigationBarTitleDisplayMode(.inline)
        .task(id: series.id) {
            await loadData()
        }
        .fullScreenCover(item: $launchRequest) { req in
            VideoPlayerView(
                detail: req.detail,
                episodeIndex: req.episodeIndex,
                startPositionMs: req.startPositionMs,
                palette: palette
            )
        }
    }

    // MARK: - Header (iPhone Stacked / iPad Two-Column)

    private var activeSeries: Series {
        detail?.series ?? series
    }

    private var savedProgress: WatchProgress? {
        library.progress(for: series.id)
    }

    private var headerCard: some View {
        let isRegular = hSize == .regular
        return Group {
            if isRegular {
                HStack(alignment: .top, spacing: 22) {
                    coverArt
                        .frame(width: 176, height: 246)
                    headerInfoAndActions
                }
            } else {
                VStack(alignment: .leading, spacing: 14) {
                    HStack(alignment: .top, spacing: 14) {
                        coverArt
                            .frame(width: 112, height: 156)
                        VStack(alignment: .leading, spacing: 8) {
                            titleAndMeta
                        }
                    }
                    if !activeSeries.description.isEmpty {
                        Text(activeSeries.description)
                            .font(.subheadline)
                            .foregroundStyle(palette.muted)
                            .lineSpacing(4)
                    }
                    actionButtons
                }
            }
        }
        .padding(isRegular ? 20 : 14)
        .background(palette.surface, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .stroke(palette.outline.opacity(0.55), lineWidth: 1)
        )
    }

    private var coverArt: some View {
        CachedCoverImage(urlString: activeSeries.cover, palette: palette, cornerRadius: 14)
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .stroke(palette.outline.opacity(0.6), lineWidth: 1)
            )
    }

    private var headerInfoAndActions: some View {
        VStack(alignment: .leading, spacing: 12) {
            titleAndMeta
            if !activeSeries.description.isEmpty {
                Text(activeSeries.description)
                    .font(.subheadline)
                    .foregroundStyle(palette.muted)
                    .lineSpacing(4)
            }
            Spacer(minLength: 4)
            actionButtons
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var titleAndMeta: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(activeSeries.title)
                .font(.system(.title3, design: .serif, weight: .bold))
                .foregroundStyle(palette.text)

            HStack(spacing: 8) {
                if let count = detail?.episodes.count, count > 0 {
                    Text("全 \(count) 集")
                        .font(.caption.weight(.bold))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 3)
                        .background(palette.accent, in: Capsule())
                } else if !activeSeries.badge.isEmpty {
                    Text(activeSeries.badge)
                        .font(.caption.weight(.bold))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 3)
                        .background(palette.accent, in: Capsule())
                }
            }

            if !activeSeries.tags.isEmpty {
                Text(activeSeries.tags)
                    .font(.caption)
                    .foregroundStyle(palette.accentSecondary)
            }
        }
    }

    private var actionButtons: some View {
        HStack(spacing: 10) {
            Button {
                guard let detail, !detail.episodes.isEmpty else { return }
                if let saved = savedProgress, saved.episodeIndex < detail.episodes.count {
                    let startMs: Int64 = saved.completed ? 0 : saved.positionMs
                    let idx = (saved.completed && saved.episodeIndex + 1 < detail.episodes.count)
                        ? saved.episodeIndex + 1
                        : saved.episodeIndex
                    launchRequest = PlayerLaunchRequest(detail: detail, episodeIndex: idx, startPositionMs: startMs)
                } else {
                    launchRequest = PlayerLaunchRequest(detail: detail, episodeIndex: 0, startPositionMs: 0)
                }
            } label: {
                HStack(spacing: 6) {
                    Image(systemName: "play.fill")
                    Text(primaryPlayLabel)
                }
                .font(.system(.subheadline, design: .serif, weight: .bold))
                .foregroundStyle(.white)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 12)
                .background(palette.accent, in: Capsule())
                .overlay(Capsule().stroke(palette.accentSecondary.opacity(0.75), lineWidth: 1))
            }
            .buttonStyle(.plain)
            .disabled(detail == nil || detail?.episodes.isEmpty == true)
            .opacity(detail == nil ? 0.5 : 1)

            Button {
                library.toggleFavorite(activeSeries)
            } label: {
                let fav = library.isFavorite(series.id)
                HStack(spacing: 5) {
                    Image(systemName: fav ? "heart.fill" : "heart")
                    Text(fav ? "已收藏" : "收藏")
                }
                .font(.system(.subheadline, design: .serif, weight: .semibold))
                .foregroundStyle(fav ? palette.accent : palette.text)
                .padding(.horizontal, 18)
                .padding(.vertical, 12)
                .background(palette.raised, in: Capsule())
                .overlay(Capsule().stroke(palette.outline.opacity(0.7), lineWidth: 1))
            }
            .buttonStyle(.plain)
        }
    }

    private var primaryPlayLabel: String {
        guard let saved = savedProgress else { return "立即播放 第 1 集" }
        if saved.completed, let count = detail?.episodes.count, saved.episodeIndex + 1 < count {
            return "连播 第 \(saved.episodeIndex + 2) 集"
        }
        return "继续观看 第 \(saved.episodeIndex + 1) 集"
    }

    // MARK: - Related Seasons

    private var relatedSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            SectionHeading(title: "同系列作品", palette: palette)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 12) {
                    ForEach(related) { work in
                        let isCurrent = work.series.id == series.id
                        Button {
                            if !isCurrent && !work.upcoming {
                                onSelectSeries(work.series)
                            }
                        } label: {
                            HStack(spacing: 8) {
                                Text(work.season.isEmpty ? work.series.title : work.season)
                                    .font(.system(.subheadline, design: .serif, weight: isCurrent ? .bold : .medium))
                                    .foregroundStyle(isCurrent ? .white : palette.text)
                                if work.upcoming {
                                    Text("待播")
                                        .font(.caption2)
                                        .foregroundStyle(palette.accentSecondary)
                                }
                            }
                            .padding(.horizontal, 14)
                            .padding(.vertical, 9)
                            .background(
                                Capsule().fill(isCurrent ? palette.accent : palette.surface)
                            )
                            .overlay(
                                Capsule().stroke(palette.outline.opacity(0.6), lineWidth: 0.9)
                            )
                        }
                        .buttonStyle(.plain)
                        .disabled(isCurrent || work.upcoming)
                    }
                }
            }
        }
    }

    // MARK: - Episodes Grid

    private func episodesSection(detail: SeriesDetail) -> some View {
        let total = detail.episodes.count
        let groupCount = max(1, (total + pageSize - 1) / pageSize)
        let safeGroup = min(selectedGroup, groupCount - 1)
        let start = safeGroup * pageSize
        let end = min(total, start + pageSize)
        let watchedIdx = savedProgress?.episodeIndex

        return VStack(alignment: .leading, spacing: 12) {
            SectionHeading(title: "选集列表", subtitle: "共 \(total) 集", palette: palette)

            if groupCount > 1 {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(0..<groupCount, id: \.self) { g in
                            let s = g * pageSize + 1
                            let e = min(total, (g + 1) * pageSize)
                            InkChip(label: "\(s)-\(e)", selected: safeGroup == g, palette: palette) {
                                selectedGroup = g
                            }
                        }
                    }
                }
            }

            let cols = [GridItem(.adaptive(minimum: hSize == .regular ? 86 : 64), spacing: 10)]
            LazyVGrid(columns: cols, spacing: 10) {
                ForEach(start..<end, id: \.self) { idx in
                    let isWatched = watchedIdx == idx
                    Button {
                        let resumeMs: Int64 = (watchedIdx == idx && savedProgress?.completed == false)
                            ? (savedProgress?.positionMs ?? 0)
                            : 0
                        launchRequest = PlayerLaunchRequest(detail: detail, episodeIndex: idx, startPositionMs: resumeMs)
                    } label: {
                        Text("\(idx + 1)")
                            .font(.system(.subheadline, design: .serif, weight: isWatched ? .bold : .medium).monospacedDigit())
                            .foregroundStyle(isWatched ? .white : palette.text)
                            .frame(maxWidth: .infinity)
                            .frame(height: 44)
                            .background(
                                RoundedRectangle(cornerRadius: 11, style: .continuous)
                                    .fill(isWatched ? palette.accent : palette.surface)
                            )
                            .overlay(
                                RoundedRectangle(cornerRadius: 11, style: .continuous)
                                    .stroke(isWatched ? palette.accentSecondary : palette.outline.opacity(0.55), lineWidth: isWatched ? 1.3 : 0.8)
                            )
                    }
                    .buttonStyle(.plain)
                }
            }
        }
    }

    // MARK: - Data Fetch

    private func loadData() async {
        loading = true
        errorMessage = nil
        async let detailFetch = ContentAPI.shared.detail(seriesId: series.id)
        async let relatedFetch: [RelatedWork] = (try? await ContentAPI.shared.related(seriesId: series.id)) ?? []
        do {
            let fetched = try await detailFetch
            let rel = await relatedFetch
            detail = fetched
            related = rel
            if let saved = library.progress(for: series.id) {
                selectedGroup = saved.episodeIndex / pageSize
            }
        } catch {
            errorMessage = error.localizedDescription
        }
        loading = false
    }
}
