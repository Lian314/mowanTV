// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI
import UIKit

enum AppTab: String, CaseIterable, Identifiable {
    case home
    case discovery
    case ranking
    case search
    case mine

    var id: String { rawValue }

    var title: String {
        switch self {
        case .home: return "首页"
        case .discovery: return "找剧"
        case .ranking: return "榜单"
        case .search: return "搜索"
        case .mine: return "我的"
        }
    }

    var systemImage: String {
        switch self {
        case .home: return "house.fill"
        case .discovery: return "square.grid.2x2.fill"
        case .ranking: return "flame.fill"
        case .search: return "magnifyingglass"
        case .mine: return "person.crop.circle.fill"
        }
    }
}

struct RootShellView: View {
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.horizontalSizeClass) private var hSize
    @State private var library = LibraryStore.shared
    @State private var orientation = OrientationManager.shared

    @State private var activeTab: AppTab = .home
    @State private var splitSelection: AppTab? = .home
    @State private var navPaths: [AppTab: NavigationPath] = [:]

    private var palette: InkPalette {
        InkPalette.resolve(themeId: library.themeId, systemScheme: colorScheme)
    }

    private var useIPadSidebar: Bool {
        UIDevice.current.userInterfaceIdiom == .pad && hSize == .regular
    }

    var body: some View {
        GeometryReader { geo in
            Group {
                if useIPadSidebar {
                    iPadSplitShell
                } else {
                    iPhoneTabShell
                }
            }
            .tint(palette.accent)
            .onAppear {
                orientation.syncFromGeometry(size: geo.size)
            }
            .onChange(of: geo.size) { _, newSize in
                orientation.syncFromGeometry(size: newSize)
            }
        }
    }

    // MARK: - iPhone Floating Liquid Glass TabView

    private var iPhoneTabShell: some View {
        TabView(selection: $activeTab) {
            ForEach(AppTab.allCases) { tab in
                tabStack(for: tab)
                    .tabItem {
                        Label(tab.title, systemImage: tab.systemImage)
                    }
                    .tag(tab)
            }
        }
    }

    // MARK: - iPad Native NavigationSplitView Sidebar

    private var iPadSplitShell: some View {
        NavigationSplitView {
            List(selection: $splitSelection) {
                Section {
                    ForEach(AppTab.allCases) { tab in
                        HStack(spacing: 10) {
                            Image(systemName: tab.systemImage)
                                .foregroundStyle(splitSelection == tab ? palette.accent : palette.accentSecondary)
                            Text(tab.title)
                                .font(.system(.body, design: .serif, weight: splitSelection == tab ? .bold : .medium))
                                .foregroundStyle(palette.text)
                            Spacer()
                            if tab == .mine && !library.favorites.isEmpty {
                                Text("\(library.favorites.count)")
                                    .font(.caption2.weight(.bold))
                                    .foregroundStyle(palette.muted)
                            }
                        }
                        .tag(tab)
                        .listRowBackground(
                            RoundedRectangle(cornerRadius: 10, style: .continuous)
                                .fill(splitSelection == tab ? palette.accent.opacity(0.16) : Color.clear)
                        )
                    }
                } header: {
                    HStack(spacing: 10) {
                        Image("BrandMark")
                            .resizable()
                            .scaledToFit()
                            .frame(width: 30, height: 30)
                            .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                        Image(palette.isLight ? "BrandTitleLight" : "BrandTitleDark")
                            .resizable()
                            .scaledToFit()
                            .frame(height: 22)
                    }
                    .padding(.vertical, 8)
                }
            }
            .scrollContentBackground(.hidden)
            .listStyle(.sidebar)
            .background { InkBackdropView(palette: palette) }
            .navigationTitle("魔丸短剧")
            .navigationBarTitleDisplayMode(.inline)
        } detail: {
            tabStack(for: splitSelection ?? .home)
        }
        .navigationSplitViewStyle(.balanced)
    }

    // MARK: - Shared Per-Tab NavigationStack

    private func tabStack(for tab: AppTab) -> some View {
        NavigationStack(path: pathBinding(for: tab)) {
            tabContent(for: tab)
                .background { InkBackdropView(palette: palette) }
                .navigationTitle(tab.title)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    if !useIPadSidebar {
                        ToolbarItem(placement: .principal) {
                            HStack(spacing: 6) {
                                Image("BrandMark")
                                    .resizable()
                                    .scaledToFit()
                                    .frame(width: 22, height: 22)
                                    .clipShape(RoundedRectangle(cornerRadius: 5, style: .continuous))
                                Text(tab == .home ? "魔丸短剧" : tab.title)
                                    .font(.system(.headline, design: .serif, weight: .bold))
                                    .foregroundStyle(palette.text)
                            }
                        }
                    }
                    ToolbarItemGroup(placement: .topBarTrailing) {
                        Button {
                            _ = library.toggleDarkLight(currentIsLight: palette.isLight)
                        } label: {
                            Image(systemName: palette.isLight ? "moon.stars.fill" : "sun.max.fill")
                                .foregroundStyle(palette.accentSecondary)
                        }
                        .accessibilityLabel(palette.isLight ? "切换深色模式" : "切换浅色模式")

                        Button {
                            orientation.toggleManualOrientation(allowSoftFallback: false)
                        } label: {
                            Image(systemName: "rectangle.portrait.rotate")
                                .foregroundStyle(palette.accentSecondary)
                        }
                        .accessibilityLabel(orientation.rotateButtonLabel)
                    }
                }
                .navigationDestination(for: Series.self) { chosen in
                    SeriesDetailView(series: chosen, palette: palette) { nextSeries in
                        pushSeries(nextSeries, on: tab)
                    }
                }
        }
    }

    @ViewBuilder
    private func tabContent(for tab: AppTab) -> some View {
        switch tab {
        case .home:
            HomeView(palette: palette) { pushSeries($0, on: tab) }
        case .discovery:
            DiscoveryView(palette: palette) { pushSeries($0, on: tab) }
        case .ranking:
            RankingView(palette: palette) { pushSeries($0, on: tab) }
        case .search:
            SearchView(palette: palette) { pushSeries($0, on: tab) }
        case .mine:
            MineView(palette: palette) { pushSeries($0, on: tab) }
        }
    }

    private func pathBinding(for tab: AppTab) -> Binding<NavigationPath> {
        Binding(
            get: { navPaths[tab] ?? NavigationPath() },
            set: { navPaths[tab] = $0 }
        )
    }

    private func pushSeries(_ series: Series, on tab: AppTab) {
        var path = navPaths[tab] ?? NavigationPath()
        path.append(series)
        navPaths[tab] = path
    }
}
