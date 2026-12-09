// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

struct RankingView: View {
    let palette: InkPalette
    let onSelectSeries: (Series) -> Void

    @Environment(\.horizontalSizeClass) private var hSize
    @State private var board: RankBoard = .all
    @State private var selectedTopic: String = ""
    @State private var snapshot: RankSnapshot?
    @State private var loading = false
    @State private var errorMessage: String?

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 16) {
                boardHeader

                if let snapshot, !snapshot.topics.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            InkChip(label: "全部题材", selected: selectedTopic.isEmpty, palette: palette) {
                                selectedTopic = ""
                            }
                            ForEach(snapshot.topics.prefix(16), id: \.self) { topic in
                                InkChip(label: topic, selected: selectedTopic == topic, palette: palette) {
                                    selectedTopic = topic
                                }
                            }
                        }
                    }
                }

                if loading && snapshot == nil {
                    ProgressView("正在拉取热榜…")
                        .tint(palette.accentSecondary)
                        .foregroundStyle(palette.muted)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 60)
                } else if let errorMessage, snapshot == nil {
                    InkEmptyState(
                        icon: "flame.slash",
                        title: "榜单加载失败",
                        message: errorMessage,
                        actionTitle: "重试",
                        palette: palette
                    ) {
                        Task { await loadBoard(force: true) }
                    }
                } else if let snapshot {
                    let rows = snapshot.filtered(topic: selectedTopic)
                    let cols = hSize == .regular
                        ? [GridItem(.flexible(), spacing: 14), GridItem(.flexible(), spacing: 14)]
                        : [GridItem(.flexible())]

                    LazyVGrid(columns: cols, spacing: 12) {
                        ForEach(Array(rows.enumerated()), id: \.element.id) { idx, item in
                            let pos = snapshot.meta.positions[item.id]
                            let displayRank = selectedTopic.isEmpty ? (pos?.rank ?? (idx + 1)) : (idx + 1)
                            rankRow(item: item, rank: displayRank, position: pos)
                        }
                    }
                }
            }
            .padding(.horizontal, hSize == .regular ? 24 : 16)
            .padding(.top, 10)
            .padding(.bottom, 32)
        }
        .refreshable {
            await loadBoard(force: true)
        }
        .task(id: board) {
            selectedTopic = ""
            await loadBoard(force: false)
        }
    }

    private var boardHeader: some View {
        VStack(alignment: .leading, spacing: 12) {
            SectionHeading(
                title: "风云热榜",
                subtitle: snapshot?.meta.updatedText ?? "",
                palette: palette
            )
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 10) {
                    ForEach(RankBoard.allCases) { b in
                        InkChip(label: b.label, selected: board == b, palette: palette) {
                            board = b
                        }
                    }
                }
            }
        }
    }

    private func rankRow(item: Series, rank: Int, position: RankPosition?) -> some View {
        Button {
            onSelectSeries(item)
        } label: {
            HStack(spacing: 12) {
                // Rank seal
                Text("\(rank)")
                    .font(.system(.headline, design: .serif, weight: .bold).monospacedDigit())
                    .foregroundStyle(rank <= 3 ? .white : palette.text)
                    .frame(width: 34, height: 34)
                    .background(rankColor(rank), in: RoundedRectangle(cornerRadius: 10, style: .continuous))

                CachedCoverImage(urlString: item.cover, palette: palette, cornerRadius: 10)
                    .frame(width: 68, height: 94)

                VStack(alignment: .leading, spacing: 5) {
                    Text(item.title)
                        .font(.system(.headline, design: .serif, weight: .bold))
                        .foregroundStyle(palette.text)
                        .lineLimit(2)
                        .multilineTextAlignment(.leading)

                    if let pos = position, !pos.heat.isEmpty {
                        HStack(spacing: 4) {
                            Image(systemName: "flame.fill")
                                .font(.caption2)
                            Text(pos.heat)
                                .font(.caption.weight(.semibold))
                        }
                        .foregroundStyle(palette.accent)
                    }

                    if !item.tags.isEmpty {
                        Text(item.tags)
                            .font(.caption)
                            .foregroundStyle(palette.muted)
                            .lineLimit(1)
                    }

                    if !item.description.isEmpty {
                        Text(item.description)
                            .font(.caption2)
                            .foregroundStyle(palette.muted.opacity(0.85))
                            .lineLimit(2)
                            .multilineTextAlignment(.leading)
                    }
                }
                Spacer(minLength: 4)
            }
            .padding(12)
            .background(palette.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 16, style: .continuous)
                    .stroke(rank <= 3 ? palette.accentSecondary.opacity(0.55) : palette.outline.opacity(0.45), lineWidth: 0.9)
            )
        }
        .buttonStyle(.plain)
    }

    private func rankColor(_ rank: Int) -> Color {
        switch rank {
        case 1: return Color(hex: 0xC83228)
        case 2: return Color(hex: 0xC88A2E)
        case 3: return Color(hex: 0x7A8C99)
        default: return palette.raised
        }
    }

    private func loadBoard(force: Bool) async {
        loading = true
        errorMessage = nil
        do {
            snapshot = try await ContentAPI.shared.rankSnapshot(board: board, force: force)
        } catch {
            errorMessage = error.localizedDescription
        }
        loading = false
    }
}
