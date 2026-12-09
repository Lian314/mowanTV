// SPDX-License-Identifier: GPL-3.0-only
import SwiftUI

@main
struct MowanApp: App {
    @UIApplicationDelegateAdaptor(MowanAppDelegate.self) private var appDelegate
    @State private var library = LibraryStore.shared

    var body: some Scene {
        WindowGroup {
            RootShellView()
                .preferredColorScheme(preferredScheme)
        }
    }

    private var preferredScheme: ColorScheme? {
        if library.themeId == "system" { return nil }
        if let palette = InkPalette.all.first(where: { $0.id == library.themeId }) {
            return palette.isLight ? .light : .dark
        }
        return nil
    }
}
