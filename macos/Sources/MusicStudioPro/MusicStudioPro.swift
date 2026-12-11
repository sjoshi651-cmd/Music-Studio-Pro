import SwiftUI
import AppKit
import AVFoundation
import StudioCore

@main struct MusicStudioProApp: App {
    var body: some Scene {
        WindowGroup("Music Studio Pro — Apple Silicon") { StudioView() }
            .defaultSize(width: 950, height: 680)
    }
}

@MainActor struct StudioView: View {
    @State private var current: SongProject?
    @State private var projects: [SongProject] = []
    @State private var fonts: [InstalledSoundFont] = []
    @State private var selectedFonts: Set<String> = []
    @State private var player: AVAudioPlayer?
    @State private var info = ""
    @State private var status = "Import audio to begin."
    @State private var busy = false
    @State private var confirmRemoval = false
    @State private var tab: String? = "Studio"

    private func projectStore() throws -> ProjectStore {
        try ProjectStore(root: StudioPaths.root().appendingPathComponent("Projects"))
    }
    private func fontStore() throws -> SoundFontStore {
        try SoundFontStore(root: StudioPaths.root().appendingPathComponent("SoundFonts"))
    }
    private func refresh() {
        do { projects = try projectStore().list(); fonts = try fontStore().list()
            selectedFonts.formIntersection(Set(fonts.map(\.id)))
        } catch { status = error.localizedDescription }
    }
    private func pick(_ message: String, multiple: Bool = false) -> [URL] {
        let p = NSOpenPanel(); p.message = message; p.canChooseDirectories = false
        p.allowsMultipleSelection = multiple
        return p.runModal() == .OK ? p.urls : []
    }
    private func load(_ p: SongProject) {
        do {
            let url = try projectStore().audioURL(p)
            let a = try AudioInfo(url: url)
            player?.stop(); player = try AVAudioPlayer(contentsOf: url)
            current = p
            info = String(format: "%.1f s · %.0f Hz · %d channels", a.seconds,a.sampleRate,a.channels)
            status = "Project opened: " + p.name
        } catch { status = error.localizedDescription }
    }
    private func importSong() {
        guard let source = pick("Choose an audio file").first else { return }
        busy = true
        Task {
            do {
                let p = try await Task.detached(priority: .userInitiated) {
                    try ProjectStore(root: StudioPaths.root().appendingPathComponent("Projects"))
                        .importAudio(source,name:String(source.deletingPathExtension().lastPathComponent.prefix(100)))
                }.value
                load(p); refresh()
            } catch { status = error.localizedDescription }
            busy = false
        }
    }
    private func installFonts() {
        let urls = pick("Choose SF2 SoundFonts (up to 1.5 GB each)",multiple:true)
        guard !urls.isEmpty else { return }
        busy = true; status = "Installing SoundFonts…"
        Task {
            do {
                let summary = try await Task.detached(priority: .userInitiated) {
                    let store = try SoundFontStore(root: StudioPaths.root().appendingPathComponent("SoundFonts"))
                    var ok=0; var failed:[String]=[]
                    for url in urls {
                        do { _ = try store.install(url); ok += 1 }
                        catch { failed.append(url.lastPathComponent+": "+error.localizedDescription) }
                    }
                    return "Installed \(ok)/\(urls.count)" + (failed.isEmpty ? "" : "\n"+failed.joined(separator:"\n"))
                }.value
                status=summary;refresh()
            } catch { status=error.localizedDescription }
            busy=false
        }
    }
    var body: some View {
        NavigationSplitView {
            List(selection: $tab) {
                Label("Studio",systemImage:"waveform").tag("Studio")
                Label("Instrument Library",systemImage:"pianokeys").tag("Instrument Library")
                Label("AI Engines",systemImage:"cpu").tag("AI Engines")
            }.navigationSplitViewColumnWidth(min: 190,ideal: 215)
        } detail: {
            ScrollView {
                VStack(alignment:.leading,spacing:18) {
                    Text("Music Studio Pro").font(.largeTitle.bold())
                    Text("v1.1.7 · Apple Silicon · Development preview").foregroundStyle(.secondary)
                    Divider()
                    if tab == "Studio" {
                        HStack {
                            Button("Import Audio",action:importSong)
                            Button("Save Project") {
                                guard var p=current else {return}
                                do { p.modified=Date();try projectStore().save(p);current=p;refresh();status="Project saved." }
                                catch {status=error.localizedDescription}
                            }.disabled(current == nil)
                            Button("Play") { player?.play() }.disabled(player == nil)
                            Button("Pause") { player?.pause() }.disabled(player == nil)
                        }
                        if let p=current {
                            Text(p.name).font(.title2)
                            Text(info).foregroundStyle(.secondary)
                        }
                        Text("Load Project").font(.headline)
                        ForEach(projects) { p in Button(p.name) { load(p) }.buttonStyle(.link) }
                        Divider()
                        Text("AI processing stages").font(.headline)
                        Text("Separation, MIDI conversion, AI replacement and final mix are not enabled in this foundation build. They require the verified macOS inference and synthesis ports.").foregroundStyle(.secondary)
                    } else if tab == "Instrument Library" {
                        HStack {
                            Button("Install SoundFont",action:installFonts)
                            Button("Select All") { selectedFonts=Set(fonts.map(\.id)) }
                            Button("Clear All") { selectedFonts=[] }
                            Button("Uninstall Selected (\(selectedFonts.count))") { confirmRemoval=true }.disabled(selectedFonts.isEmpty)
                        }
                        Text("Maximum 1.5 GB per SF2 · original imported files are preserved").foregroundStyle(.secondary)
                        ForEach(fonts) { font in
                            Toggle(isOn:Binding(get:{selectedFonts.contains(font.id)},set:{value in
                                if value { selectedFonts.insert(font.id) } else { selectedFonts.remove(font.id) }
                            })) { Text(font.name) }
                        }
                    } else {
                        Text("Native runtime roadmap").font(.title2)
                        Text("BS-RoFormer SW • 53 specialist models • DrumSep • Basic Pitch • PANNs/YAMNet")
                        Text("Model weights remain pinned to the verified Android release. CPU inference must pass numerical parity before Core ML acceleration is evaluated. No AI stage is advertised as ready yet.").foregroundStyle(.secondary)
                        Text("Logical CPUs: \(ProcessInfo.processInfo.activeProcessorCount) · Unified memory: \(ProcessInfo.processInfo.physicalMemory / (1024*1024*1024)) GiB")
                    }
                    Divider()
                    if busy { ProgressView().controlSize(.small) }
                    Text(status).textSelection(.enabled)
                }.padding(26).disabled(busy)
            }
        }.task { refresh() }
        .confirmationDialog("Remove selected installed SoundFonts?",isPresented:$confirmRemoval,titleVisibility:.visible) {
            Button("Uninstall",role:.destructive) {
                do {
                    let result=try fontStore().uninstallSelected(selectedFonts)
                    status="Removed \(result.removed) SoundFonts" + (result.failed.isEmpty ? "" : "\n"+result.failed.joined(separator:"\n"))
                    refresh()
                } catch {status=error.localizedDescription}
            }
            Button("Cancel",role:.cancel) {}
        } message: { Text("Only private installed copies are removed. Original files are retained.") }
    }
}
