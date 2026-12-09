// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

struct SearchView: View {
    let palette: InkPalette
    let onSelectSeries: (Series) -> Void

    @Environment(\.horizontalSizeClass) private var hSize
    @State private var library = LibraryStore.shared
    @State private var query = ""
    @State private var submittedQuery = ""
    @State private var suggestions: [String] = []
    @State private var results: [Series] = []
    @State private var page = 1
    @State private var hasMore = false
    @State private var loading = false
    @State private var loadingMore = false
    @State private var errorMessage: String?
    @State private var suggestTask: Task<Void, Never>?

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 18) {
                searchInputBar

                if !suggestions.isEmpty && query.trimmingCharacters(in: .whitespacesAndNewlines) != submittedQuery {
                    VStack(alignment: .leading, spacing: 0) {
                        ForEach(suggestions, id: \.self) { sug in
                            Button {
                                runSearch(sug)
                            } label: {
                                HStack(spacing: 10) {
                                    Image(systemName: "magnifyingglass")
                                        .font(.caption)
                                        .foregroundStyle(palette.accentSecondary)
                                    Text(sug)
                                        .font(.system(.subheadline, design: .serif))
                                        .foregroundStyle(palette.text)
                                        .lineLimit(1)
                                    Spacer()
                                }
                                .padding(.horizontal, 14)
                                .padding(.vertical, 11)
                            }
                            .buttonStyle(.plain)
                            if sug != suggestions.last {
                                Divider().overlay(palette.outline.opacity(0.3))
                            }
                        }
                    }
                    .background(palette.surface, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 14, style: .continuous)
                            .stroke(palette.outline.opacity(0.5), lineWidth: 0.9)
                    )
                }

                if submittedQuery.isEmpty {
                    recentSearchSection
                } else if loading && results.isEmpty {
                    ProgressView("正在寻剧…")
                        .tint(palette.accentSecondary)
                        .foregroundStyle(palette.muted)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 60)
                } else if let errorMessage, results.isEmpty {
                    InkEmptyState(
                        icon: "exclamationmark.magnifyingglass",
                        title: "搜索失败",
                        message: errorMessage,
                        actionTitle: "重试",
                        palette: palette
                    ) {
                        runSearch(submittedQuery)
                    }
                } else if results.isEmpty {
                    InkEmptyState(
                        icon: "magnifyingglass",
                        title: "未找到「\(submittedQuery)」",
                        message: "试试换一个剧名关键词或主角名字",
                        palette: palette
                    )
                } else {
                    SectionHeading(
                        title: "搜索结果",
                        subtitle: "「\(submittedQuery)」· 已找到 \(results.count) 部",
                        palette: palette
                    )

                    LazyVGrid(columns: AdaptiveLayout.posterColumns(for: hSize), spacing: 18) {
                        ForEach(results) { item in
                            InkPosterCard(series: item, palette: palette) {
                                onSelectSeries(item)
                            }
                            .onAppear {
                                if item.id == results.last?.id {
                                    Task { await loadMore() }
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
        .scrollDismissesKeyboard(.interactively)
    }

    private var searchInputBar: some View {
        HStack(spacing: 10) {
            Image(systemName: "magnifyingglass")
                .foregroundStyle(palette.accentSecondary)

            TextField("搜索短剧名称、题材、角色…", text: $query)
                .font(.system(.body, design: .serif))
                .foregroundStyle(palette.text)
                .submitLabel(.search)
                .onSubmit {
                    runSearch(query)
                }
                .onChange(of: query) { _, newVal in
                    scheduleSuggestions(for: newVal)
                }

            if !query.isEmpty {
                Button {
                    query = ""
                    submittedQuery = ""
                    suggestions = []
                    results = []
                } label: {
                    Image(systemName: "xmark.circle.fill")
                        .foregroundStyle(palette.muted)
                }
                .buttonStyle(.plain)
            }

            Button("搜索") {
                runSearch(query)
            }
            .font(.system(.subheadline, design: .serif, weight: .bold))
            .foregroundStyle(.white)
            .padding(.horizontal, 14)
            .padding(.vertical, 7)
            .background(palette.accent, in: Capsule())
            .buttonStyle(.plain)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 10)
        .background(palette.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .stroke(palette.outline.opacity(0.65), lineWidth: 1)
        )
    }

    @ViewBuilder
    private var recentSearchSection: some View {
        if library.recentSearches.isEmpty {
            InkEmptyState(
                icon: "text.magnifyingglass",
                title: "搜你想看的短剧",
                message: "输入剧名或关键词，支持实时热词联想",
                palette: palette
            )
        } else {
            VStack(alignment: .leading, spacing: 12) {
                SectionHeading(title: "最近搜索", palette: palette) {
                    Button("清空") { library.clearSearches() }
                        .font(.caption)
                        .foregroundStyle(palette.muted)
                }
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(library.recentSearches, id: \.self) { term in
                            InkChip(label: term, selected: false, palette: palette) {
                                runSearch(term)
                            }
                        }
                    }
                }
            }
        }
    }

    private func scheduleSuggestions(for raw: String) {
        suggestTask?.cancel()
        let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else {
            suggestions = []
            return
        }
        suggestTask = Task {
            try? await Task.sleep(for: .milliseconds(240))
            guard !Task.isCancelled else { return }
            let list = (try? await ContentAPI.shared.searchSuggestions(keyword: clean)) ?? []
            await MainActor.run {
                if query.trimmingCharacters(in: .whitespacesAndNewlines) == clean {
                    suggestions = list
                }
            }
        }
    }

    private func runSearch(_ raw: String) {
        let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        query = clean
        submittedQuery = clean
        suggestions = []
        library.rememberSearch(clean)

        Task {
            loading = true
            errorMessage = nil
            do {
                let res = try await ContentAPI.shared.search(keyword: clean, page: 1)
                results = res.items
                page = 1
                hasMore = res.hasMore
            } catch {
                errorMessage = error.localizedDescription
            }
            loading = false
        }
    }

    private func loadMore() async {
        guard hasMore, !loading, !loadingMore, !submittedQuery.isEmpty else { return }
        loadingMore = true
        let next = page + 1
        do {
            let res = try await ContentAPI.shared.search(keyword: submittedQuery, page: next)
            let existing = Set(results.map(\.id))
            let fresh = res.items.filter { !existing.contains($0.id) }
            results.append(contentsOf: fresh)
            page = next
            hasMore = res.hasMore && !fresh.isEmpty
        } catch {
            hasMore = false
        }
        loadingMore = false
    }
}
