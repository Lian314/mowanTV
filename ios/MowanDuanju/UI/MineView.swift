// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

struct MineView: View {
    let palette: InkPalette
    let onSelectSeries: (Series) -> Void

    @Environment(\.horizontalSizeClass) private var hSize
    @State private var library = LibraryStore.shared
    @State private var showDanmakuSettings = false
    @State private var confirmClearHistory = false

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 22) {
                favoritesSection
                historySection
                themeSection
                playbackSettingsSection
                aboutCard
            }
            .padding(.horizontal, hSize == .regular ? 24 : 16)
            .padding(.top, 10)
            .padding(.bottom, 36)
        }
        .sheet(isPresented: $showDanmakuSettings) {
            DanmakuSettingsSheet(settings: $library.danmaku, palette: palette)
        }
        .alert("清空观看历史？", isPresented: $confirmClearHistory) {
            Button("清空", role: .destructive) { library.clearHistory() }
            Button("取消", role: .cancel) {}
        } message: {
            Text("清空后将不再显示最近观看进度，收藏列表不受影响。")
        }
    }

    // MARK: - Favorites

    private var favoritesSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            SectionHeading(
                title: "我的收藏",
                subtitle: library.favorites.isEmpty ? "暂无" : "\(library.favorites.count) 部",
                palette: palette
            )

            if library.favorites.isEmpty {
                Text("在剧集详情页或播放页点击「收藏」，即可把想追的剧收进书架。")
                    .font(.subheadline)
                    .foregroundStyle(palette.muted)
                    .padding(16)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(palette.surface, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            } else {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 14) {
                        ForEach(library.favorites) { item in
                            InkPosterCard(series: item, palette: palette) {
                                onSelectSeries(item)
                            }
                            .frame(width: hSize == .regular ? 140 : 114)
                        }
                    }
                    .padding(.vertical, 2)
                }
            }
        }
    }

    // MARK: - History

    private var historySection: some View {
        VStack(alignment: .leading, spacing: 12) {
            SectionHeading(
                title: "观看历史",
                subtitle: library.history.isEmpty ? "暂无" : "\(library.history.count) 条",
                palette: palette
            ) {
                if !library.history.isEmpty {
                    Button("清空") { confirmClearHistory = true }
                        .font(.caption)
                        .foregroundStyle(palette.accent)
                }
            }

            if library.history.isEmpty {
                Text("开始看剧后，这里会自动记录你看到的集数和进度。")
                    .font(.subheadline)
                    .foregroundStyle(palette.muted)
                    .padding(16)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(palette.surface, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            } else {
                let cols = hSize == .regular
                    ? [GridItem(.flexible(), spacing: 12), GridItem(.flexible(), spacing: 12)]
                    : [GridItem(.flexible())]
                LazyVGrid(columns: cols, spacing: 10) {
                    ForEach(library.history.prefix(20)) { entry in
                        Button {
                            onSelectSeries(entry.series)
                        } label: {
                            HStack(spacing: 12) {
                                CachedCoverImage(urlString: entry.series.cover, palette: palette, cornerRadius: 8)
                                    .frame(width: 52, height: 72)

                                VStack(alignment: .leading, spacing: 4) {
                                    Text(entry.series.title)
                                        .font(.system(.subheadline, design: .serif, weight: .bold))
                                        .foregroundStyle(palette.text)
                                        .lineLimit(1)
                                    Text(progressText(entry))
                                        .font(.caption)
                                        .foregroundStyle(palette.accentSecondary)
                                    if !entry.series.tags.isEmpty {
                                        Text(entry.series.tags)
                                            .font(.caption2)
                                            .foregroundStyle(palette.muted)
                                            .lineLimit(1)
                                    }
                                }
                                Spacer()
                                Button {
                                    library.removeHistory(entry.id)
                                } label: {
                                    Image(systemName: "xmark")
                                        .font(.caption)
                                        .foregroundStyle(palette.muted)
                                        .padding(8)
                                }
                                .buttonStyle(.plain)
                            }
                            .padding(10)
                            .background(palette.surface, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                            .overlay(
                                RoundedRectangle(cornerRadius: 14, style: .continuous)
                                    .stroke(palette.outline.opacity(0.45), lineWidth: 0.8)
                            )
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
        }
    }

    // MARK: - Theme Selector

    private var themeSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            SectionHeading(title: "水墨主题", subtitle: "适配深浅色模式与 iOS 26 液态玻璃", palette: palette)

            let cols = [GridItem(.adaptive(minimum: hSize == .regular ? 175 : 145), spacing: 10)]
            LazyVGrid(columns: cols, spacing: 10) {
                themeCard(
                    id: "system",
                    label: "跟随系统",
                    bg: palette.background,
                    accent: palette.accent,
                    secondary: palette.accentSecondary
                )

                ForEach(InkPalette.all) { theme in
                    themeCard(
                        id: theme.id,
                        label: theme.label,
                        bg: theme.background,
                        accent: theme.accent,
                        secondary: theme.accentSecondary
                    )
                }
            }
        }
    }

    private func themeCard(id: String, label: String, bg: Color, accent: Color, secondary: Color) -> some View {
        let active = library.themeId == id
        return Button {
            library.selectTheme(id)
        } label: {
            HStack(spacing: 10) {
                ZStack {
                    Circle().fill(bg).frame(width: 28, height: 28)
                    Circle().stroke(secondary, lineWidth: 1.5).frame(width: 28, height: 28)
                    Circle().fill(accent).frame(width: 10, height: 10)
                }
                Text(label)
                    .font(.system(.caption, design: .serif, weight: active ? .bold : .medium))
                    .foregroundStyle(palette.text)
                    .lineLimit(1)
                Spacer(minLength: 0)
                if active {
                    Image(systemName: "checkmark.circle.fill")
                        .foregroundStyle(palette.accent)
                        .font(.subheadline)
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 11)
            .background(palette.surface, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .stroke(active ? palette.accent : palette.outline.opacity(0.45), lineWidth: active ? 1.5 : 0.8)
            )
        }
        .buttonStyle(.plain)
    }

    // MARK: - Playback Settings

    private var playbackSettingsSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            SectionHeading(title: "播放与弹幕设置", palette: palette)

            VStack(spacing: 0) {
                settingRow(title: "默认清晰度") {
                    Picker("", selection: $library.maxQuality) {
                        ForEach(PlaybackPolicy.qualityOptions, id: \.self) { q in
                            Text("\(q)P").tag(q)
                        }
                    }
                    .pickerStyle(.menu)
                    .tint(palette.accentSecondary)
                }

                Divider().overlay(palette.outline.opacity(0.3))

                settingRow(title: "默认播放倍速") {
                    Picker("", selection: $library.playbackSpeed) {
                        ForEach(PlaybackPolicy.speedOptions, id: \.self) { sp in
                            Text(PlaybackPolicy.speedLabel(sp)).tag(sp)
                        }
                    }
                    .pickerStyle(.menu)
                    .tint(palette.accentSecondary)
                }

                Divider().overlay(palette.outline.opacity(0.3))

                settingRow(title: "默认画面比例") {
                    Picker("", selection: $library.frameMode) {
                        ForEach(VideoFrameMode.allCases) { mode in
                            Text(mode.label).tag(mode)
                        }
                    }
                    .pickerStyle(.menu)
                    .tint(palette.accentSecondary)
                }

                Divider().overlay(palette.outline.opacity(0.3))

                settingRow(title: "播完自动连播下一集") {
                    Toggle("", isOn: $library.autoNext)
                        .labelsHidden()
                        .tint(palette.accent)
                }

                Divider().overlay(palette.outline.opacity(0.3))

                settingRow(title: "后台声音播放（后台听剧）") {
                    Toggle("", isOn: $library.backgroundAudio)
                        .labelsHidden()
                        .tint(palette.accent)
                }

                Divider().overlay(palette.outline.opacity(0.3))

                Button {
                    showDanmakuSettings = true
                } label: {
                    HStack {
                        Text("弹幕外观与密度设置")
                            .font(.system(.subheadline, design: .serif, weight: .semibold))
                            .foregroundStyle(palette.text)
                        Spacer()
                        Text(library.danmaku.enabled ? "已开启" : "已关闭")
                            .font(.caption)
                            .foregroundStyle(palette.muted)
                        Image(systemName: "chevron.right")
                            .font(.caption)
                            .foregroundStyle(palette.muted)
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 13)
                }
                .buttonStyle(.plain)
            }
            .background(palette.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 16, style: .continuous)
                    .stroke(palette.outline.opacity(0.5), lineWidth: 0.9)
            )
        }
    }

    private func settingRow<Control: View>(title: String, @ViewBuilder control: () -> Control) -> some View {
        HStack {
            Text(title)
                .font(.system(.subheadline, design: .serif, weight: .semibold))
                .foregroundStyle(palette.text)
            Spacer()
            control()
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 10)
    }

    // MARK: - About Card

    private var aboutCard: some View {
        HStack(spacing: 14) {
            Image("BrandMark")
                .resizable()
                .scaledToFit()
                .frame(width: 48, height: 48)
                .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))

            VStack(alignment: .leading, spacing: 4) {
                Text("魔丸短剧 · iOS / iPadOS 26")
                    .font(.system(.headline, design: .serif, weight: .bold))
                    .foregroundStyle(palette.text)
                Text("v0.16.37 · 东方水墨主题 · 原生 AVPlayer 硬件解码")
                    .font(.caption)
                    .foregroundStyle(palette.muted)
                Text("手势：长按画面 2×/3× 倍速 · 上滑下一集 · 下滑上一集 · 横滑快进")
                    .font(.caption2)
                    .foregroundStyle(palette.muted.opacity(0.9))
            }
            Spacer()
        }
        .padding(14)
        .background(palette.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .stroke(palette.outline.opacity(0.5), lineWidth: 0.9)
        )
    }

    private func progressText(_ entry: WatchProgress) -> String {
        let ep = "第 \(entry.episodeIndex + 1) 集"
        if entry.completed { return "\(ep) · 已播完" }
        let sec = Int(entry.positionMs / 1000)
        return String(format: "%@ · 看到 %02d:%02d", ep, sec / 60, sec % 60)
    }
}
