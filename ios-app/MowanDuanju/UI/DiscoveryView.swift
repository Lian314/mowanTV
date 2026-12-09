// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

struct DiscoveryView: View {
    let palette: InkPalette
    let onSelectSeries: (Series) -> Void

    @Environment(\.horizontalSizeClass) private var hSize
    @State private var selection = DiscoverySelection()
    @State private var groups: [DiscoveryGroup] = []
    @State private var items: [Series] = []
    @State private var cursor: DiscoveryCursor?
    @State private var loading = false
    @State private var loadingMore = false
    @State private var errorMessage: String?
    @State private var filtersExpanded = true

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 16) {
                filterPanel

                if loading && items.isEmpty {
                    ProgressView("正在筛选片库…")
                        .tint(palette.accentSecondary)
                        .foregroundStyle(palette.muted)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 60)
                } else if let errorMessage, items.isEmpty {
                    InkEmptyState(
                        icon: "line.3.horizontal.decrease.circle",
                        title: "找剧加载失败",
                        message: errorMessage,
                        actionTitle: "重试",
                        palette: palette
                    ) {
                        Task { await reload() }
                    }
                } else if items.isEmpty {
                    InkEmptyState(
                        icon: "sparkles.tv",
                        title: "暂无匹配短剧",
                        message: "换个题材或清空筛选试试看",
                        actionTitle: "重置筛选",
                        palette: palette
                    ) {
                        selection = DiscoverySelection()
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
                                    Task { await loadNext() }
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
            .padding(.horizontal, hSize == .regular ? 24 : 16)
            .padding(.top, 10)
            .padding(.bottom, 32)
        }
        .refreshable {
            await reload()
        }
        .task {
            if items.isEmpty && groups.isEmpty {
                await reload()
            }
        }
    }

    private var filterPanel: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                SectionHeading(title: "多维找剧", palette: palette)
                if !selection.values.isEmpty {
                    Button("重置") {
                        selection = DiscoverySelection()
                        Task { await reload() }
                    }
                    .font(.system(.caption, design: .serif, weight: .bold))
                    .foregroundStyle(palette.accent)
                }
                Button {
                    withAnimation(.easeInOut(duration: 0.2)) {
                        filtersExpanded.toggle()
                    }
                } label: {
                    Image(systemName: filtersExpanded ? "chevron.up.circle" : "chevron.down.circle")
                        .font(.title3)
                        .foregroundStyle(palette.accentSecondary)
                }
                .buttonStyle(.plain)
            }

            if filtersExpanded && !groups.isEmpty {
                VStack(alignment: .leading, spacing: 10) {
                    ForEach(groups) { group in
                        HStack(alignment: .center, spacing: 10) {
                            Text(group.label)
                                .font(.system(.caption, design: .serif, weight: .bold))
                                .foregroundStyle(palette.muted)
                                .frame(width: 34, alignment: .leading)

                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    let activeId = selection.values[group.type] ?? ""
                                    ForEach(group.options) { opt in
                                        let isSelected = opt.id == activeId || (opt.id.isEmpty && activeId.isEmpty)
                                        InkChip(label: opt.label, selected: isSelected, palette: palette) {
                                            selection = selection.choosing(type: group.type, id: opt.id)
                                            Task { await reload() }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                .padding(14)
                .background(palette.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .stroke(palette.outline.opacity(0.5), lineWidth: 0.9)
                )
            }
        }
    }

    private func reload() async {
        loading = true
        errorMessage = nil
        do {
            let res = try await ContentAPI.shared.filteredDiscovery(selection: selection, cursor: nil)
            if !res.groups.isEmpty { groups = res.groups }
            items = res.items
            cursor = res.next
        } catch {
            errorMessage = error.localizedDescription
        }
        loading = false
    }

    private func loadNext() async {
        guard let nextCursor = cursor, !loading, !loadingMore else { return }
        loadingMore = true
        do {
            let res = try await ContentAPI.shared.filteredDiscovery(selection: selection, cursor: nextCursor)
            let existing = Set(items.map(\.id))
            let fresh = res.items.filter { !existing.contains($0.id) }
            items.append(contentsOf: fresh)
            cursor = fresh.isEmpty ? nil : res.next
        } catch {
            cursor = nil
        }
        loadingMore = false
    }
}
