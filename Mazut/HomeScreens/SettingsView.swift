//
//  SettingsView.swift
//  Mazut
//
//  App menu (opened from the gear button on the Songs tab): replay the intro,
//  privacy policy, app version. Add new rows/sections here as needed.
//

import SwiftUI

struct SettingsView: View {
    @Environment(\.dismiss) private var dismiss
    @State private var showIntro = false
    /// Hidden: five taps on the version row reveal the developer section.
    @State private var versionTaps = 0
    @AppStorage(TimingCoach.debugRecordingKey) private var timingDebugRecording = false

    private var versionText: String {
        let info = Bundle.main.infoDictionary
        let version = info?["CFBundleShortVersionString"] as? String ?? "–"
        let build = info?["CFBundleVersion"] as? String ?? "–"
        return "\(version) (\(build))"
    }

    var body: some View {
        NavigationStack {
            List {
                Section("Help") {
                    Button {
                        showIntro = true
                    } label: {
                        HStack(spacing: 18){
                            Image(systemName:"sparkles.rectangle.stack")
                            Text("Show intro" )
                                .foregroundStyle(.white)
                        }
                       
                    }
                }

                Section("Legal") {
                    NavigationLink {
                        PrivacyPolicyView()
                    } label: {
                        Label("Privacy Policy", systemImage: "hand.raised")
                    }
                    NavigationLink {
                        MusicCreditsView()
                    } label: {
                        Label("Music Credits", systemImage: "music.note")
                    }
                }

                Section("About") {
                    LabeledContent("Version", value: versionText)
                        .contentShape(Rectangle())
                        .onTapGesture { versionTaps += 1 }
                }

                if versionTaps >= 5 || timingDebugRecording {
                    Section {
                        Toggle("Record timing checks", isOn: $timingDebugRecording)
                    } header: {
                        Text("Developer")
                    } footer: {
                        Text("Saves the microphone of each timing check so it can be shared from the Metronome tab.")
                    }
                }
            }
            .navigationTitle("Settings")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button {
                        dismiss()
                    } label: {
                        Text("Done")
                            .foregroundStyle(.white)
                        
                    }
                }
            }
            .fullScreenCover(isPresented: $showIntro) {
                OnboardingView { showIntro = false }
            }
        }
        .preferredColorScheme(.dark)
    }
}

/// Credits for the bundled demo songs — required by their licence (CC BY),
/// including the note that the recordings were changed.
struct MusicCreditsView: View {
    var body: some View {
        List {
            ForEach(DemoSongs.all) { song in
                Section {
                    LabeledContent("Song", value: song.title)
                    LabeledContent("Artist", value: song.artist)
                    Link("Source", destination: song.sourceURL)
                    Link("License: \(song.license)", destination: song.licenseURL)
                }
            }
            Section {
                Text("The demo songs were separated into stems for Mazut. The artists don't endorse the app.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
        .navigationTitle("Music Credits")
        .navigationBarTitleDisplayMode(.inline)
    }
}

/// In-app privacy policy. Describes what the app actually does with data —
/// keep it in sync when adding anything that touches the network or user data.
struct PrivacyPolicyView: View {
    private struct Item: Identifiable {
        let id = UUID()
        let title: String
        let body: String
    }

    private let items: [Item] = [
        Item(title: "Summary",
             body: "Mazut has no accounts, no ads and no analytics. Your music stays on your device, and your Learning library is kept in your own iCloud if you use it. We do not collect, sell or share any personal data."),
        Item(title: "Your music",
             body: "Songs you import are separated into stems entirely on your device. Audio files and stems are stored only in the app's private storage and are never uploaded anywhere. Deleting a song, or the app, removes them."),
        Item(title: "Microphone",
             body: "The microphone is used only while you use the timing check in the Metronome or the Find the Note drill. Sound is analyzed in real time on your device and is never recorded to a file or sent anywhere. You can turn microphone access off at any time in Settings › Mazut."),
        Item(title: "Photos and files",
             body: "Videos, photos and documents you add to the Learning tab are copied into the app's private storage. From videos you import as songs, only the sound is used. Mazut only sees the items you pick yourself or send to it from another app."),
        Item(title: "iCloud",
             body: "If you are signed in to iCloud, your Learning folders and the files in them are stored in your own iCloud account, so they appear on your other devices. We have no access to them. You can turn this off in the iCloud section of the Settings app. Songs and stems are not synced."),
        Item(title: "YouTube",
             body: "YouTube links you add are played with YouTube's standard embedded player, and their titles and thumbnails are loaded from YouTube. When you do this, YouTube receives the request just as it would in a browser, and its own privacy policy applies (policies.google.com/privacy)."),
        Item(title: "Links to other websites",
             body: "Some links, such as the sources in Music Credits, open an external website in your browser. Mazut is not responsible for the content or privacy practices of other sites."),
        Item(title: "Children",
             body: "Mazut does not knowingly collect any data from anyone, including children."),
        Item(title: "Changes",
             body: "If this policy changes, the updated version will be shown here in the app."),
    ]

    var body: some View {
        List {
            Section {
                Text("Last updated: December 26, 2026")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
            ForEach(items) { item in
                Section(item.title) {
                    Text(item.body)
                        .font(.subheadline)
                }
            }
        }
        .navigationTitle("Privacy Policy")
        .navigationBarTitleDisplayMode(.inline)
    }
}

#Preview {
    SettingsView()
}
