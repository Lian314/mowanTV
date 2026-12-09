// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

struct EpisodeSheetView: View {
    let seriesTitle: String
    let totalEpisodes: Int
    let currentIndex: Int
    let palette: InkPalette
    let onSelect: (Int) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var selectedGroup: Int

    init(
        seriesTitle: String,
        totalEpisodes: Int,
        currentIndex: Int,
        palette: InkPalette,
        onSelect: @escaping (Int) -> Void
    ) {
        self.seriesTitle = seriesTitle
        self.totalEpisodes = totalEpisodes
        self.currentIndex = currentIndex
        self.palette = palette
        self.onSelect = onSelect
        self._selectedGroup = State(initialValue: max(0, currentIndex / 20))
    }

    private var groupCount: Int { max(1, (totalEpisodes + 19) / 20) }

    var body: some View {
        NavigationStack {
            VStack(spacing: 12) {
                if groupCount > 1 {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(0..<groupCount, id: \.self) { g in
                                let start = g * 20 + 1
                                let end = min(totalEpisodes, (g + 1) * 20)
                                let active = g == selectedGroup
                                Button {
                                    selectedGroup = g
                                } label: {
                                    Text("\(start)–\(end)")
                                        .font(.system(.subheadline, design: .serif, weight: active ? .bold : .regular))
                                        .foregroundStyle(active ? .white : palette.text)
                                        .padding(.horizontal, 14)
                                        .padding(.vertical, 7)
                                        .background(active ? palette.accent : palette.surface, in: Capsule())
                                        .overlay(Capsule().stroke(active ? Color.clear : palette.outline, lineWidth: 1))
                                }
                            }
                        }
                        .padding(.horizontal, 16)
                    }
                    .padding(.top, 8)
                }

                ScrollView {
                    let startIdx = selectedGroup * 20
                    let endIdx = min(totalEpisodes, startIdx + 20)
                    let cols = [GridItem(.adaptive(minimum: 72, maximum: 96), spacing: 10)]
                    LazyVGrid(columns: cols, spacing: 10) {
                        ForEach(startIdx..<endIdx, id: \.self) { idx in
                            let playing = idx == currentIndex
                            Button {
                                onSelect(idx)
                                dismiss()
                            } label: {
                                Text("第 \(idx + 1) 集")
                                    .font(.system(.subheadline, design: .serif, weight: playing ? .bold : .medium))
                                    .foregroundStyle(playing ? .white : palette.text)
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 12)
                                    .background(playing ? palette.accent : palette.surface, in: RoundedRectangle(cornerRadius: 10))
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 10)
                                            .stroke(playing ? palette.accentSecondary : palette.outline, lineWidth: playing ? 1.5 : 1)
                                    )
                            }
                        }
                    }
                    .padding(16)
                }
            }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle("选集 · \(seriesTitle)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("关闭") { dismiss() }
                        .foregroundStyle(palette.accentSecondary)
                }
            }
        }
        .presentationDetents([.medium, .large])
    }
}

struct CommentsSheetView: View {
    let seriesId: String
    let episodeId: String
    let episodeNumber: Int
    let palette: InkPalette
    @Environment(\.dismiss) private var dismiss

    @State private var items: [CommentItem] = []
    @State private var total: Int64 = 0
    @State private var cursor = ""
    @State private var hasMore = false
    @State private var loading = false
    @State private var errorMessage: String?

    var body: some View {
        NavigationStack {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 12) {
                    if let errorMessage, items.isEmpty {
                        VStack(spacing: 10) {
                            Text(errorMessage)
                                .font(.system(.subheadline, design: .serif))
                                .foregroundStyle(palette.muted)
                            Button("重试") { Task { await loadPage(reset: true) } }
                                .buttonStyle(.bordered)
                                .tint(palette.accent)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 40)
                    } else if items.isEmpty && loading {
                        ProgressView("正在加载评论…")
                            .tint(palette.accentSecondary)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 48)
                    } else if items.isEmpty {
                        Text("本集暂无评论")
                            .font(.system(.subheadline, design: .serif))
                            .foregroundStyle(palette.muted)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 48)
                    } else {
                        ForEach(items) { item in
                            VStack(alignment: .leading, spacing: 6) {
                                HStack {
                                    Text(item.author)
                                        .font(.system(.subheadline, design: .serif, weight: .semibold))
                                        .foregroundStyle(palette.accentSecondary)
                                    Spacer()
                                    if item.likes > 0 {
                                        Label("\(item.likes)", systemImage: "hand.thumbsup")
                                            .font(.caption)
                                            .foregroundStyle(palette.muted)
                                    }
                                }
                                Text(item.content)
                                    .font(.system(.body, design: .serif))
                                    .foregroundStyle(palette.text)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                            .padding(14)
                            .background(palette.surface, in: RoundedRectangle(cornerRadius: 12))
                            .overlay(RoundedRectangle(cornerRadius: 12).stroke(palette.outline, lineWidth: 1))
                        }
                        if hasMore {
                            Button {
                                Task { await loadPage(reset: false) }
                            } label: {
                                HStack {
                                    if loading { ProgressView().tint(palette.accentSecondary) }
                                    Text(loading ? "加载中…" : "加载更多评论")
                                }
                                .font(.system(.subheadline, design: .serif, weight: .semibold))
                                .foregroundStyle(palette.accentSecondary)
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 12)
                                .background(palette.raised, in: RoundedRectangle(cornerRadius: 12))
                            }
                            .disabled(loading)
                        }
                    }
                }
                .padding(16)
            }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle("第 \(episodeNumber) 集评论" + (total > 0 ? " (\(total))" : ""))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("关闭") { dismiss() }
                        .foregroundStyle(palette.accentSecondary)
                }
            }
            .task { await loadPage(reset: true) }
        }
        .presentationDetents([.medium, .large])
    }

    private func loadPage(reset: Bool) async {
        guard !loading else { return }
        loading = true
        if reset {
            errorMessage = nil
            cursor = ""
        }
        defer { loading = false }
        do {
            let page = try await ContentAPI.shared.episodeComments(seriesId: seriesId, episodeId: episodeId, cursor: reset ? "" : cursor)
            total = page.total
            cursor = page.nextCursor
            hasMore = page.hasMore
            if reset {
                items = page.items
            } else {
                let existing = Set(items.map(\.id))
                items.append(contentsOf: page.items.filter { !existing.contains($0.id) })
            }
        } catch {
            if items.isEmpty { errorMessage = error.localizedDescription }
        }
    }
}
