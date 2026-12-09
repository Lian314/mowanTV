// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

struct HomeView: View {
    let palette: InkPalette
    let onSelectSeries: (Series) -> Void

    @Environment(\.horizontalSizeClass) private var hSize
    @State private var library = LibraryStore.shared
    @State private var items: [Series] = []
    @State private var page = 1
    @State private var hasMore = true
    @State private var loading = false
    @State private var loadingMore = false
    @State private var errorMessage: String?

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 22) {
                heroBanner

                if !library.history.isEmpty {
                    continueWatchingRail
                }

                VStack(alignment: .leading, spacing: 14) {
                    SectionHeading(
                        title: "热播推荐",
                        subtitle: items.isEmpty ? "" : "共加载 \(items.count) 部",
                        palette: palette
                    )

                    if loading && items.isEmpty {
                        ProgressView("正在展开卷轴…")
                            .tint(palette.accentSecondary)
                            .foregroundStyle(palette.muted)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 60)
                    } else if let errorMessage, items.isEmpty {
                        InkEmptyState(
                            icon: "wifi.exclamationmark",
                            title: "首页加载失败",
                            message: errorMessage,
                            actionTitle: "重新加载",
                            palette: palette
                        ) {
                            Task { await reload() }
                        }
                    } else {
                        LazyVGrid(columns: AdaptiveLayout.posterColumns(for: hSize), spacing: 18) {
                            ForEach(items) { item in
                                InkPosterCard(series: item, palette: palette) {
                                    onSelectSeries(item)
                                }
                                .onAppear {
                                    if item.id == items.last?.id {
                                        Task { await loadNextPage() }
                                    }
                                }
                            }
                        }

                        if loadingMore {
                            ProgressView()
                                .tint(palette.accentSecondary)
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 16)
                        }
                    }
                }
            }
            .padding(.horizontal, hSize == .regular ? 24 : 16)
            .padding(.top, 10)
            .padding(.bottom, 32)
        }
        .refreshable {
            await reload()
        }
        .task {
            if items.isEmpty {
                await reload()
            }
        }
    }

    // MARK: - Hero Spotlight

    private var heroBanner: some View {
        let featured = items.first
        let bannerHeight: CGFloat = hSize == .regular ? 228 : 186

        return Color.clear
            .frame(maxWidth: .infinity)
            .frame(height: bannerHeight)
            .overlay {
                Image(palette.heroAsset)
                    .resizable()
                    .scaledToFill()
            }
            .overlay {
                LinearGradient(
                    colors: [
                        Color.black.opacity(palette.isLight ? 0.14 : 0.20),
                        Color.black.opacity(palette.isLight ? 0.56 : 0.78),
                    ],
                    startPoint: .top,
                    endPoint: .bottom
                )
            }
            .overlay(alignment: .bottomLeading) {
                HStack(alignment: .bottom, spacing: 14) {
                    VStack(alignment: .leading, spacing: 8) {
                        HStack(spacing: 8) {
                            Image("BrandMark")
                                .resizable()
                                .scaledToFit()
                                .frame(width: 28, height: 28)
                                .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                            Image("BrandTitleDark")
                                .resizable()
                                .scaledToFit()
                                .frame(height: 24)
                        }

                        if let featured {
                            Text(featured.title)
                                .font(.system(hSize == .regular ? .title2 : .headline, design: .serif, weight: .bold))
                                .foregroundStyle(.white)
                                .lineLimit(1)
                            if !featured.tags.isEmpty {
                                Text(featured.tags)
                                    .font(.caption)
                                    .foregroundStyle(.white.opacity(0.82))
                                    .lineLimit(1)
                            }
                        } else {
                            Text("水墨短剧 · 随时开演")
                                .font(.system(.headline, design: .serif, weight: .bold))
                                .foregroundStyle(.white)
                        }
                    }

                    Spacer(minLength: 8)

                    if let featured {
                        Button {
                            onSelectSeries(featured)
                        } label: {
                            HStack(spacing: 5) {
                                Image(systemName: "play.fill")
                                Text("立即追剧")
                            }
                            .font(.system(.subheadline, design: .serif, weight: .bold))
                            .foregroundStyle(.white)
                            .padding(.horizontal, 16)
                            .padding(.vertical, 10)
                            .background(palette.accent, in: Capsule())
                            .overlay(Capsule().stroke(palette.accentSecondary.opacity(0.8), lineWidth: 1))
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(hSize == .regular ? 22 : 16)
            }
            .clipped()
            .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 18, style: .continuous)
                    .stroke(palette.outline.opacity(0.65), lineWidth: 1)
            )
    }

    // MARK: - Continue Watching Rail

    private var continueWatchingRail: some View {
        VStack(alignment: .leading, spacing: 12) {
            SectionHeading(title: "继续观看", subtitle: "最近足迹", palette: palette)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 14) {
                    ForEach(library.history.prefix(12)) { entry in
                        InkPosterCard(
                            series: entry.series,
                            palette: palette,
                            footerNote: "第 \(entry.episodeIndex + 1) 集"
                        ) {
                            onSelectSeries(entry.series)
                        }
                        .frame(width: hSize == .regular ? 140 : 114)
                    }
                }
                .padding(.vertical, 2)
            }
        }
    }

    // MARK: - Data Loading

    private func reload() async {
        loading = true
        errorMessage = nil
        do {
            let first = try await ContentAPI.shared.home(page: 1)
            items = first.items
            page = 1
            hasMore = first.hasMore
        } catch {
            errorMessage = error.localizedDescription
        }
        loading = false
    }

    private func loadNextPage() async {
        guard hasMore, !loading, !loadingMore else { return }
        loadingMore = true
        let next = page + 1
        do {
            let res = try await ContentAPI.shared.home(page: next)
            let existing = Set(items.map(\.id))
            let fresh = res.items.filter { !existing.contains($0.id) }
            items.append(contentsOf: fresh)
            page = next
            hasMore = res.hasMore && !fresh.isEmpty
        } catch {
            hasMore = false
        }
        loadingMore = false
    }
}
