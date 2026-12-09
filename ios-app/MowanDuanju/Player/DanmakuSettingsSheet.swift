// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

/// Touch-first danmaku settings sheet with dual − / + (‹ / ›) buttons for every adjustable option.
struct DanmakuSettingsSheet: View {
    @Binding var settings: DanmakuSettings
    let palette: InkPalette
    var onReload: (() -> Void)? = nil
    @Environment(\.dismiss) private var dismiss
    @State private var showMore = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 10) {
                    toggleRow(title: "弹幕开关", isOn: $settings.enabled)

                    stepperRow(
                        title: "显示区域",
                        valueText: settings.area.label,
                        minusSymbol: "‹",
                        plusSymbol: "›",
                        canMinus: true,
                        canPlus: true,
                        onMinus: { stepArea(-1) },
                        onPlus: { stepArea(1) }
                    )

                    stepperRow(
                        title: "行数上限",
                        valueText: settings.maxLanes == 0 ? "自动" : "\(settings.maxLanes) 行",
                        canMinus: settings.maxLanes > 0,
                        canPlus: settings.maxLanes < 12,
                        onMinus: { settings.maxLanes = max(0, settings.maxLanes - 1) },
                        onPlus: { settings.maxLanes = min(12, settings.maxLanes + 1) }
                    )

                    // 密度：− 更稀疏，+ 更密集
                    stepperRow(
                        title: "密度",
                        valueText: settings.density.label,
                        canMinus: settings.density != .sparse,
                        canPlus: settings.density != .standard,
                        onMinus: { stepDensity(sparser: true) },
                        onPlus: { stepDensity(sparser: false) }
                    )

                    stepperRow(
                        title: "字号",
                        valueText: "\(settings.fontSize)",
                        canMinus: settings.fontSize > (DanmakuSettings.fontSteps.first ?? 12),
                        canPlus: settings.fontSize < (DanmakuSettings.fontSteps.last ?? 36),
                        onMinus: { stepInt(&settings.fontSize, in: DanmakuSettings.fontSteps, delta: -1) },
                        onPlus: { stepInt(&settings.fontSize, in: DanmakuSettings.fontSteps, delta: 1) }
                    )

                    stepperRow(
                        title: "不透明度",
                        valueText: "\(settings.opacity)%",
                        canMinus: settings.opacity > (DanmakuSettings.opacitySteps.first ?? 20),
                        canPlus: settings.opacity < (DanmakuSettings.opacitySteps.last ?? 100),
                        onMinus: { stepInt(&settings.opacity, in: DanmakuSettings.opacitySteps, delta: -1) },
                        onPlus: { stepInt(&settings.opacity, in: DanmakuSettings.opacitySteps, delta: 1) }
                    )

                    stepperRow(
                        title: "滚动时长",
                        valueText: "\(settings.travelSeconds) 秒",
                        canMinus: settings.travelSeconds > (DanmakuSettings.travelSteps.first ?? 5),
                        canPlus: settings.travelSeconds < (DanmakuSettings.travelSteps.last ?? 15),
                        onMinus: { stepInt(&settings.travelSeconds, in: DanmakuSettings.travelSteps, delta: -1) },
                        onPlus: { stepInt(&settings.travelSeconds, in: DanmakuSettings.travelSteps, delta: 1) }
                    )

                    toggleRow(title: "防重叠", isOn: $settings.avoidOverlap)

                    DisclosureGroup(isExpanded: $showMore) {
                        VStack(spacing: 10) {
                            stepperRow(
                                title: "弹幕行高",
                                valueText: String(format: "%.1f×", Double(settings.lineHeightTenths) / 10.0),
                                canMinus: settings.lineHeightTenths > (DanmakuSettings.lineHeightSteps.first ?? 12),
                                canPlus: settings.lineHeightTenths < (DanmakuSettings.lineHeightSteps.last ?? 20),
                                onMinus: { stepInt(&settings.lineHeightTenths, in: DanmakuSettings.lineHeightSteps, delta: -1) },
                                onPlus: { stepInt(&settings.lineHeightTenths, in: DanmakuSettings.lineHeightSteps, delta: 1) }
                            )
                            stepperRow(
                                title: "描边粗细",
                                valueText: settings.strokeWidth == 0 ? "关" : "\(settings.strokeWidth)",
                                canMinus: settings.strokeWidth > 0,
                                canPlus: settings.strokeWidth < 3,
                                onMinus: { settings.strokeWidth = max(0, settings.strokeWidth - 1) },
                                onPlus: { settings.strokeWidth = min(3, settings.strokeWidth + 1) }
                            )
                            toggleRow(title: "相同弹幕合并", isOn: $settings.mergeDuplicates)
                            if let onReload {
                                Button {
                                    onReload()
                                } label: {
                                    HStack {
                                        Image(systemName: "arrow.clockwise")
                                        Text("重新读取本集弹幕")
                                    }
                                    .font(.system(.subheadline, design: .serif, weight: .semibold))
                                    .foregroundStyle(palette.accentSecondary)
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 12)
                                    .background(palette.raised, in: RoundedRectangle(cornerRadius: 12))
                                    .overlay(RoundedRectangle(cornerRadius: 12).stroke(palette.outline, lineWidth: 1))
                                }
                            }
                        }
                        .padding(.top, 8)
                    } label: {
                        Text("更多设置")
                            .font(.system(.subheadline, design: .serif, weight: .semibold))
                            .foregroundStyle(palette.text)
                    }
                    .tint(palette.accentSecondary)
                    .padding(14)
                    .background(palette.surface, in: RoundedRectangle(cornerRadius: 14))
                    .overlay(RoundedRectangle(cornerRadius: 14).stroke(palette.outline, lineWidth: 1))
                }
                .padding(16)
            }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle("弹幕设置")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("完成") { dismiss() }
                        .foregroundStyle(palette.accentSecondary)
                }
            }
        }
        .presentationDetents([.medium, .large])
    }

    private func toggleRow(title: String, isOn: Binding<Bool>) -> some View {
        Toggle(isOn: isOn) {
            Text(title)
                .font(.system(.body, design: .serif))
                .foregroundStyle(palette.text)
        }
        .tint(palette.accent)
        .padding(.horizontal, 14)
        .padding(.vertical, 11)
        .background(palette.surface, in: RoundedRectangle(cornerRadius: 14))
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(palette.outline, lineWidth: 1))
    }

    private func stepperRow(
        title: String,
        valueText: String,
        minusSymbol: String = "−",
        plusSymbol: String = "+",
        canMinus: Bool,
        canPlus: Bool,
        onMinus: @escaping () -> Void,
        onPlus: @escaping () -> Void
    ) -> some View {
        HStack(spacing: 10) {
            HStack(spacing: 6) {
                Text(title)
                    .font(.system(.body, design: .serif))
                    .foregroundStyle(palette.text)
                Text(valueText)
                    .font(.system(.subheadline, design: .serif, weight: .semibold))
                    .foregroundStyle(palette.accentSecondary)
            }
            Spacer(minLength: 8)
            Button(action: onMinus) {
                Text(minusSymbol)
                    .font(.system(size: 18, weight: .bold))
                    .foregroundStyle(palette.accentSecondary)
                    .frame(width: 40, height: 34)
                    .background(palette.raised, in: RoundedRectangle(cornerRadius: 9))
                    .overlay(RoundedRectangle(cornerRadius: 9).stroke(palette.outline, lineWidth: 1))
            }
            .disabled(!canMinus)
            .opacity(canMinus ? 1.0 : 0.32)

            Button(action: onPlus) {
                Text(plusSymbol)
                    .font(.system(size: 18, weight: .bold))
                    .foregroundStyle(palette.accentSecondary)
                    .frame(width: 40, height: 34)
                    .background(palette.raised, in: RoundedRectangle(cornerRadius: 9))
                    .overlay(RoundedRectangle(cornerRadius: 9).stroke(palette.outline, lineWidth: 1))
            }
            .disabled(!canPlus)
            .opacity(canPlus ? 1.0 : 0.32)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 9)
        .background(palette.surface, in: RoundedRectangle(cornerRadius: 14))
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(palette.outline, lineWidth: 1))
    }

    private func stepArea(_ dir: Int) {
        let all = DanmakuArea.allCases
        let idx = all.firstIndex(of: settings.area) ?? 0
        settings.area = all[(idx + dir + all.count) % all.count]
    }

    private func stepDensity(sparser: Bool) {
        // Order: standard -> relaxed -> sparse
        let all = DanmakuDensity.allCases
        let idx = all.firstIndex(of: settings.density) ?? 0
        let target = max(0, min(all.count - 1, idx + (sparser ? 1 : -1)))
        settings.density = all[target]
    }

    private func stepInt(_ value: inout Int, in steps: [Int], delta: Int) {
        let idx = steps.firstIndex(of: value) ?? 0
        let next = max(0, min(steps.count - 1, idx + delta))
        value = steps[next]
    }
}
