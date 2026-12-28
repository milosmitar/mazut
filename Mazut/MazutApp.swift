//
//  MazutApp.swift
//  Mazut
//
//  Created by Milos Mitrovic on 23. 6. 2026..
//

import SwiftUI

@main
struct MazutApp: App {
    /// Set once the user skips or finishes the intro; the intro never shows again.
    @AppStorage("hasSeenIntro") private var hasSeenIntro = false

    init() {
        UpdateBackup.runIfNeeded()   // before any store is read
        ForegroundGate.shared.start()
    }

    var body: some Scene {
        WindowGroup {
            Group {
                if hasSeenIntro {
                    ContentView()
                } else {
                    OnboardingView {
                        withAnimation(.easeInOut) { hasSeenIntro = true }
                    }
                    .transition(.opacity)
                }
            }
            // "Open in Mazut" from another app; ContentView picks it up.
            .onOpenURL { SongInbox.shared.add($0) }
        }
    }
}
