// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI
import UIKit

// MARK: - In-Memory Image Cache (120Hz Smooth Poster Scrolling)

final class PosterImageCache: @unchecked Sendable {
    static let shared = PosterImageCache()
    private let cache: NSCache<NSString, UIImage> = {
        let c = NSCache<NSString, UIImage>()
        c.countLimit = 260
        c.totalCostLimit = 90 * 1024 * 1024
        return c
    }()

    private let session: URLSession = {
        let cfg = URLSessionConfiguration.default
        cfg.urlCache = URLCache(memoryCapacity: 40 * 1024 * 1024, diskCapacity: 150 * 1024 * 1024)
        cfg.requestCachePolicy = .returnCacheDataElseLoad
        cfg.timeoutIntervalForRequest = 15
        return URLSession(configuration: cfg)
    }()

    func cached(_ urlString: String) -> UIImage? {
        cache.object(forKey: urlString as NSString)
    }

    func fetch(_ urlString: String) async -> UIImage? {
        if let hit = cached(urlString) { return hit }
        guard let url = URL(string: urlString) else { return nil }
        var req = URLRequest(url: url)
        req.setValue(VendorConstants.browserUA, forHTTPHeaderField: "User-Agent")
        guard let (data, resp) = try? await session.data(for: req),
              let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode),
              let img = UIImage(data: data) else {
            return nil
        }
        cache.setObject(img, forKey: urlString as NSString, cost: data.count)
        return img
    }
}

struct CachedCoverImage: View {
    let urlString: String
    let palette: InkPalette
    var cornerRadius: CGFloat = 12

    @State private var image: UIImage?

    var body: some View {
        Color.clear
            .overlay {
                ZStack {
                    LinearGradient(
                        colors: [palette.raised, palette.surface],
                        startPoint: .topLeading,
                        endPoint: .bottomTrailing
                    )
                    if let image {
                        Image(uiImage: image)
                            .resizable()
                            .scaledToFill()
                            .transition(.opacity.animation(.easeOut(duration: 0.18)))
                    } else {
                        Image(systemName: "film")
                            .font(.title3)
                            .foregroundStyle(palette.muted.opacity(0.35))
                    }
                }
            }
            .clipped()
            .clipShape(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous))
            .task(id: urlString) {
                if let hit = PosterImageCache.shared.cached(urlString) {
                    image = hit
                } else {
                    image = await PosterImageCache.shared.fetch(urlString)
                }
            }
    }
}

// MARK: - Ink-Wash Backdrop

struct InkBackdropView: View {
    let palette: InkPalette

    var body: some View {
        GeometryReader { geo in
            ZStack {
                palette.background
                Image(palette.backdropAsset)
                    .resizable()
                    .scaledToFill()
                    .frame(width: geo.size.width, height: geo.size.height)
                    .clipped()
                    .opacity(palette.isLight ? 0.30 : 0.44)
                LinearGradient(
                    colors: [
                        palette.background.opacity(palette.isLight ? 0.35 : 0.42),
                        palette.background.opacity(palette.isLight ? 0.62 : 0.72),
                        palette.background.opacity(palette.isLight ? 0.85 : 0.90),
                    ],
                    startPoint: .top,
                    endPoint: .bottom
                )
            }
        }
        .ignoresSafeArea()
        .allowsHitTesting(false)
    }
}

// MARK: - Section Heading & Chips

struct SectionHeading<Trailing: View>: View {
    let title: String
    var subtitle: String = ""
    let palette: InkPalette
    @ViewBuilder var trailing: () -> Trailing

    init(
        title: String,
        subtitle: String = "",
        palette: InkPalette,
        @ViewBuilder trailing: @escaping () -> Trailing = { EmptyView() }
    ) {
        self.title = title
        self.subtitle = subtitle
        self.palette = palette
        self.trailing = trailing
    }

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 8) {
            RoundedRectangle(cornerRadius: 2)
                .fill(palette.accent)
                .frame(width: 4, height: 18)
                .alignmentGuide(.firstTextBaseline) { d in d[VerticalAlignment.bottom] - 2 }

            Text(title)
                .font(.system(.title3, design: .serif, weight: .bold))
                .foregroundStyle(palette.text)

            if !subtitle.isEmpty {
                Text(subtitle)
                    .font(.caption)
                    .foregroundStyle(palette.muted)
                    .lineLimit(1)
            }

            Spacer(minLength: 8)
            trailing()
        }
    }
}

struct InkChip: View {
    let label: String
    let selected: Bool
    let palette: InkPalette
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Text(label)
                .font(.system(.subheadline, design: .serif, weight: selected ? .bold : .medium))
                .foregroundStyle(selected ? Color.white : palette.text)
                .padding(.horizontal, 13)
                .padding(.vertical, 7)
                .background(
                    Capsule()
                        .fill(selected ? palette.accent : palette.raised.opacity(0.86))
                )
                .overlay(
                    Capsule()
                        .stroke(selected ? palette.accentSecondary.opacity(0.75) : palette.outline.opacity(0.65), lineWidth: 0.9)
                )
        }
        .buttonStyle(.plain)
    }
}

// MARK: - Poster Card (Adaptive iPhone & iPad)

struct InkPosterCard: View {
    let series: Series
    let palette: InkPalette
    var badgeOverride: String? = nil
    var footerNote: String? = nil
    let onTap: () -> Void

    var body: some View {
        Button(action: onTap) {
            VStack(alignment: .leading, spacing: 7) {
                ZStack(alignment: .topTrailing) {
                    Color.clear
                        .aspectRatio(0.72, contentMode: .fit)
                        .overlay {
                            CachedCoverImage(urlString: series.cover, palette: palette, cornerRadius: 12)
                        }
                        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                        .overlay(
                            RoundedRectangle(cornerRadius: 12, style: .continuous)
                                .stroke(palette.outline.opacity(0.55), lineWidth: 0.8)
                        )

                    let badgeText = badgeOverride ?? series.badge
                    if !badgeText.isEmpty {
                        Text(badgeText)
                            .font(.system(size: 10, weight: .bold, design: .serif))
                            .foregroundStyle(.white)
                            .padding(.horizontal, 7)
                            .padding(.vertical, 3)
                            .background(Color.black.opacity(0.66), in: Capsule())
                            .overlay(Capsule().stroke(palette.accentSecondary.opacity(0.55), lineWidth: 0.6))
                            .padding(6)
                    }

                    if let footerNote, !footerNote.isEmpty {
                        VStack {
                            Spacer()
                            HStack {
                                Text(footerNote)
                                    .font(.system(size: 10, weight: .semibold))
                                    .foregroundStyle(.white)
                                    .lineLimit(1)
                                    .padding(.horizontal, 7)
                                    .padding(.vertical, 3)
                                    .background(palette.accent.opacity(0.90), in: Capsule())
                                Spacer()
                            }
                            .padding(6)
                        }
                    }
                }

                Text(series.title)
                    .font(.system(.subheadline, design: .serif, weight: .semibold))
                    .foregroundStyle(palette.text)
                    .lineLimit(2)
                    .multilineTextAlignment(.leading)
                    .frame(maxWidth: .infinity, alignment: .leading)

                if !series.tags.isEmpty {
                    Text(series.tags)
                        .font(.caption2)
                        .foregroundStyle(palette.muted)
                        .lineLimit(1)
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

// MARK: - Empty / Error View & Adaptive Grid Helper

struct InkEmptyState: View {
    let icon: String
    let title: String
    var message: String = ""
    var actionTitle: String? = nil
    let palette: InkPalette
    var action: (() -> Void)? = nil

    var body: some View {
        VStack(spacing: 12) {
            Image(systemName: icon)
                .font(.system(size: 34))
                .foregroundStyle(palette.accentSecondary)
            Text(title)
                .font(.system(.headline, design: .serif, weight: .bold))
                .foregroundStyle(palette.text)
            if !message.isEmpty {
                Text(message)
                    .font(.subheadline)
                    .foregroundStyle(palette.muted)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 20)
            }
            if let actionTitle, let action {
                Button(actionTitle, action: action)
                    .font(.system(.subheadline, design: .serif, weight: .bold))
                    .foregroundStyle(.white)
                    .padding(.horizontal, 20)
                    .padding(.vertical, 10)
                    .background(palette.accent, in: Capsule())
                    .padding(.top, 4)
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 44)
    }
}

enum AdaptiveLayout {
    static func posterColumns(for horizontalSizeClass: UserInterfaceSizeClass?) -> [GridItem] {
        let minWidth: CGFloat = horizontalSizeClass == .regular ? 156 : 112
        return [GridItem(.adaptive(minimum: minWidth, maximum: 210), spacing: 14, alignment: .top)]
    }
}
