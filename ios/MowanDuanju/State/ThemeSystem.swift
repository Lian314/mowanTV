// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

struct InkPalette: Identifiable, Equatable, Sendable {
    let id: String
    let label: String
    let isLight: Bool
    let background: Color
    let surface: Color
    let raised: Color
    let accent: Color
    let accentSecondary: Color
    let text: Color
    let muted: Color
    let outline: Color
    let backdropAsset: String
    let heroAsset: String

    static let obsidian = InkPalette(
        id: "obsidian", label: "玄墨鎏金（深色）", isLight: false,
        background: Color(hex: 0x07080C),
        surface: Color(hex: 0x11141B, opacity: 0.84),
        raised: Color(hex: 0x1B202B, opacity: 0.94),
        accent: Color(hex: 0xD64234),
        accentSecondary: Color(hex: 0xE0BA6E),
        text: Color(hex: 0xF5F0E6),
        muted: Color(hex: 0xA49D90),
        outline: Color(hex: 0xE0BA6E, opacity: 0.36),
        backdropAsset: "InkBackdropDark",
        heroAsset: "HeroDark"
    )

    static let xuan = InkPalette(
        id: "xuan", label: "宣纸山水（浅色）", isLight: true,
        background: Color(hex: 0xEFE7D8),
        surface: Color(hex: 0xFAF5EA, opacity: 0.88),
        raised: Color(hex: 0xFFFDF6, opacity: 0.96),
        accent: Color(hex: 0xB82E26),
        accentSecondary: Color(hex: 0xA87D38),
        text: Color(hex: 0x1B1916),
        muted: Color(hex: 0x635B4E),
        outline: Color(hex: 0xA87D38, opacity: 0.36),
        backdropAsset: "InkBackdropLight",
        heroAsset: "HeroLight"
    )

    static let dark = InkPalette(
        id: "dark", label: "徽墨夜山（深色）", isLight: false,
        background: Color(hex: 0x0E1116),
        surface: Color(hex: 0x171C24, opacity: 0.84),
        raised: Color(hex: 0x242C37, opacity: 0.94),
        accent: Color(hex: 0xC83E2F),
        accentSecondary: Color(hex: 0xD4AF6A),
        text: Color(hex: 0xF4EFE4),
        muted: Color(hex: 0x9FA5AE),
        outline: Color(hex: 0xD4AF6A, opacity: 0.36),
        backdropAsset: "InkBackdropDark",
        heroAsset: "HeroDark"
    )

    static let ocean = InkPalette(
        id: "ocean", label: "青绿千里（深色）", isLight: false,
        background: Color(hex: 0x09151A),
        surface: Color(hex: 0x10232B, opacity: 0.84),
        raised: Color(hex: 0x193440, opacity: 0.94),
        accent: Color(hex: 0x3AB5A5),
        accentSecondary: Color(hex: 0xD4A556),
        text: Color(hex: 0xEFF7F5),
        muted: Color(hex: 0x95B5B2),
        outline: Color(hex: 0x3AB5A5, opacity: 0.36),
        backdropAsset: "InkBackdropDark",
        heroAsset: "HeroDark"
    )

    static let forest = InkPalette(
        id: "forest", label: "墨竹松烟（深色）", isLight: false,
        background: Color(hex: 0x0A1410),
        surface: Color(hex: 0x13241D, opacity: 0.84),
        raised: Color(hex: 0x1D362C, opacity: 0.94),
        accent: Color(hex: 0x68BE94),
        accentSecondary: Color(hex: 0xD68356),
        text: Color(hex: 0xEFF6F1),
        muted: Color(hex: 0x97B2A3),
        outline: Color(hex: 0x68BE94, opacity: 0.36),
        backdropAsset: "InkBackdropDark",
        heroAsset: "HeroDark"
    )

    static let light = InkPalette(
        id: "light", label: "月白素笺（浅色）", isLight: true,
        background: Color(hex: 0xF3F4F0),
        surface: Color(hex: 0xFCFCF9, opacity: 0.88),
        raised: Color(hex: 0xFFFFFF, opacity: 0.96),
        accent: Color(hex: 0xA82A23),
        accentSecondary: Color(hex: 0x5A6672),
        text: Color(hex: 0x1A1D20),
        muted: Color(hex: 0x5F6872),
        outline: Color(hex: 0x5A6672, opacity: 0.32),
        backdropAsset: "InkBackdropLight",
        heroAsset: "HeroLight"
    )

    static let all: [InkPalette] = [obsidian, xuan, dark, ocean, forest, light]

    static func resolve(themeId: String, systemScheme: ColorScheme) -> InkPalette {
        if themeId == "system" {
            return systemScheme == .light ? .xuan : .obsidian
        }
        return all.first(where: { $0.id == themeId }) ?? (systemScheme == .light ? .xuan : .obsidian)
    }
}

extension Color {
    init(hex: UInt32, opacity: Double = 1.0) {
        let r = Double((hex >> 16) & 0xFF) / 255.0
        let g = Double((hex >> 8) & 0xFF) / 255.0
        let b = Double(hex & 0xFF) / 255.0
        self.init(.sRGB, red: r, green: g, blue: b, opacity: opacity)
    }
}

extension View {
    /// Applies native iOS 26 Liquid Glass when compiled with Xcode 26 / running on iOS 26+,
    /// with a seamless frosted ultraThinMaterial fallback on earlier SDKs.
    @ViewBuilder
    func mowanGlass<S: Shape>(in shape: S, interactive: Bool = false, tint: Color? = nil) -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *) {
            if let tint {
                if interactive {
                    self.glassEffect(.regular.tint(tint).interactive(), in: shape)
                } else {
                    self.glassEffect(.regular.tint(tint), in: shape)
                }
            } else {
                if interactive {
                    self.glassEffect(.regular.interactive(), in: shape)
                } else {
                    self.glassEffect(.regular, in: shape)
                }
            }
        } else {
            self.background(.ultraThinMaterial, in: shape)
        }
        #else
        self.background(.ultraThinMaterial, in: shape)
        #endif
    }
}
