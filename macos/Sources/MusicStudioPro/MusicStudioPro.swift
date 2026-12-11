import SwiftUI
import AppKit
import AVFoundation
import StudioCore

@main struct MusicStudioProApp: App {
    var body: some Scene {
        Window("Music Studio Pro — Apple Silicon", id: "studio") { StudioView() }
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
    @AppStorage("aiPythonPath") private var pythonPath=""
    @AppStorage("aiAssetsPath") private var assetsPath=""
    @AppStorage("aiOriginalAPK") private var originalAPK=""
    @State private var stems:StemResult?
    @State private var chosenTargets: Set<String> = []
    @State private var drumsep=false
    @State private var jobToken:JobCancellation?
    @State private var jobProgress:AIProgress?
    @State private var cancelling=false
    @State private var analyses:[String:StemAnalysis]=[:]
    @State private var bpm=120.0
    @State private var midiKey=""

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
            stems=nil;analyses=[:];chosenTargets=[];drumsep=false
            do {stems=try AIJob.load(project:url.deletingLastPathComponent());analyses=try AnalysisStore.load(project:url.deletingLastPathComponent(),stems:stems)}
            catch {status="Saved AI stems unavailable: "+error.localizedDescription;return}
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

    private var engineConfigured:Bool { !pythonPath.isEmpty && !assetsPath.isEmpty }
    private func pickFolder() {
        let p=NSOpenPanel();p.message="Choose verified AI assets directory";p.canChooseDirectories=true;p.canChooseFiles=false
        if p.runModal() == .OK,let url=p.url {assetsPath=url.path}
    }
    private func playStem(_ path:String) {
        do {
            guard let p=current else{return}
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let url=try AIJob.safeFile(path,in:root)
            let next=try AVAudioPlayer(contentsOf:url)
            player?.stop();player=next;next.play()
        } catch {status=error.localizedDescription}
    }
    private func startAI(refinement:Bool) {
        guard !busy,let p=current,engineConfigured else{return}
        let previous=refinement ? stems:nil
        let targets=refinement ? chosenTargets.sorted():[]
        let drums=refinement && drumsep
        if refinement && (previous==nil || (targets.isEmpty && !drums)) {return}
        if !targets.isEmpty && originalAPK.isEmpty {status="Choose the pinned original release APK under AI Engines.";return}
        do {
            let source=try projectStore().audioURL(p)
            let root=source.deletingLastPathComponent()
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/desktop_job.py"),FileManager.default.fileExists(atPath:script.path) else {throw StudioError.invalid("Engine resources missing; use the packaged development app")}
            let job=try AIJob.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            let python=URL(fileURLWithPath:pythonPath),assets=URL(fileURLWithPath:assetsPath),apk=originalAPK
            jobToken=token;jobProgress=nil;cancelling=false;busy=true
            player?.stop()
            status=refinement ? "Preparing refinement…" : "Converting audio to stereo 44.1 kHz…"
            Task {
                let poll=Task { @MainActor in
                    while !Task.isCancelled {
                        if let data=try? Data(contentsOf:job.appendingPathComponent("progress.json")),
                           let update=try? JSONDecoder().decode(AIProgress.self,from:data) {
                            jobProgress=update
                        }
                        try? await Task.sleep(nanoseconds:250_000_000)
                    }
                }
                defer {poll.cancel();busy=false;jobToken=nil;jobProgress=nil;cancelling=false}
                do {
                    let result=try await Task.detached(priority:.userInitiated) {
                        try AIJob.run(source:source,project:root,job:job,python:python,script:script,assets:assets,previous:previous,targets:targets,drumsep:drums,originalAPK:apk,token:token)
                    }.value
                    stems=result;analyses=analyses.filter{result.active.values.contains($0.key)};status="Completed: "+String(result.active.count)+" active stems. Saved to project."
                } catch is CancellationError {status="Cancelled. Previous project stems preserved."}
                catch {status=error.localizedDescription}
            }
        } catch {status=error.localizedDescription}
    }
    private var analysisConfigured:Bool {engineConfigured && !originalAPK.isEmpty}
    private func analyze(_ source:String,mode:AnalysisMode) {
        guard !busy,let p=current,analysisConfigured else{return}
        do {
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/desktop_transcription.py"),
                  FileManager.default.fileExists(atPath:script.path) else{throw StudioError.invalid("Missing analysis worker")}
            let job=try AnalysisStore.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            let python=URL(fileURLWithPath:pythonPath),assets=URL(fileURLWithPath:assetsPath),apk=originalAPK,tempo=bpm,key=midiKey.trimmingCharacters(in:.whitespacesAndNewlines)
            jobToken=token;jobProgress=nil;cancelling=false;busy=true;player?.stop()
            status="Preparing "+mode.rawValue+"…"
            Task {
                let poll=Task { @MainActor in
                    while !Task.isCancelled {
                        if let data=try? Data(contentsOf:job.appendingPathComponent("progress.json")),
                           let update=try? JSONDecoder().decode(AIProgress.self,from:data) {jobProgress=update}
                        try? await Task.sleep(nanoseconds:250_000_000)
                    }
                }
                defer {poll.cancel();busy=false;jobToken=nil;jobProgress=nil;cancelling=false}
                do {
                    analyses=try await Task.detached(priority:.userInitiated) {
                        try AnalysisStore.run(project:root,job:job,source:source,mode:mode,python:python,script:script,assets:assets,apk:apk,bpm:tempo,key:key,token:token)
                    }.value
                    status="Analysis complete. Result saved to project."
                } catch is CancellationError {status="Cancelled. Previous results preserved."}
                catch {status=error.localizedDescription}
            }
        } catch {status=error.localizedDescription}
    }
    private func exportMIDI(_ path:String,name:String) {
        do {
            guard let p=current else{return}
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let file=try AnalysisStore.midiURL(path,project:root)
            let panel=NSSavePanel();panel.nameFieldStringValue=name+".mid"
            guard panel.runModal() == .OK,let destination=panel.url else{return}
            if destination.resolvingSymlinksInPath().path.hasPrefix(root.resolvingSymlinksInPath().path+"/") {
                throw StudioError.invalid("Choose a location outside the private project")
            }
            try Data(contentsOf:file).write(to:destination,options:.atomic)
            status="MIDI exported."
        } catch {status=error.localizedDescription}
    }
    @ViewBuilder private func analysisRow(name:String,path:String)->some View {
        VStack(alignment:.leading,spacing:6) {
            HStack {
                Text(name).font(.headline)
                Spacer()
                Button("Play"){playStem(path)}
                Button("Convert to MIDI"){analyze(path,mode:.midi)}.disabled(!analysisConfigured)
                Button("Identify Instruments"){analyze(path,mode:.identify)}.disabled(!analysisConfigured)
            }
            if let record=analyses[path] {
                if let midi=record.midi,let file=record.midiPath {
                    HStack {
                        Text(String(midi.noteCount)+" notes · "+String(format:"%.0f BPM",midi.bpm)+(midi.key.isEmpty ? "" : " · "+midi.key))
                        Button("Export MIDI…"){exportMIDI(file,name:name)}
                    }.font(.caption)
                }
                if let identified=record.identification {
                    DisclosureGroup("Instrument estimates ("+String(identified.hits.count)+")") {
                        if identified.hits.isEmpty {Text("No instrument scores reached the reporting threshold.")}
                        ForEach(Array(identified.hits.enumerated()),id:\.offset) {entry in
                            Text(entry.element.label+" · "+entry.element.model+" · "+String(format:"%.1f%%",entry.element.score*100))
                        }
                        Text("Model scores are estimates, not calibrated probabilities of correct identification.").font(.caption)
                    }
                }
            }
            Divider()
        }
    }
    @ViewBuilder private var separationControls:some View {
        if !engineConfigured {
            Text("Set up the native ARM64 Python environment and verified assets under AI Engines.").foregroundStyle(.secondary)
        }
        Button("Separate Six Main Stems") {startAI(refinement:false)}.disabled(current==nil || !engineConfigured)
        if let result=stems {
            Text("Active stems").font(.headline)
            HStack {
                Text("MIDI tempo")
                Stepper(String(format:"%.0f BPM",bpm),value:$bpm,in:20...300,step:1)
                TextField("Optional key (C major)",text:$midiKey)
            }
            Text("Tempo and key are user-entered metadata, not detected automatically.").font(.caption)
            if !analysisConfigured {Text("Choose the original release APK in AI Engines to enable MIDI and identification.").foregroundStyle(.secondary)}
            ForEach(result.active.keys.sorted(),id:\.self) {name in
                if let path=result.active[name] {analysisRow(name:name,path:path)}
            }
            DisclosureGroup("Preserved original six stems") {
                ForEach(result.base.keys.sorted(),id:\.self) {name in
                    Button("Play "+name) {if let path=result.base[name] {playStem(path)}}
                }
            }
            Text("Refine from the original six stems").font(.headline)
            Toggle("DrumSep (kick, snare, cymbals, toms)",isOn:$drumsep)
            DisclosureGroup("Choose specialist models ("+String(chosenTargets.count)+")") {
                LazyVGrid(columns:[GridItem(.adaptive(minimum:170))],alignment:.leading) {
                    ForEach(AIJob.targets,id:\.self) {target in
                        Toggle(target,isOn:Binding(get:{chosenTargets.contains(target)},set:{on in
                            if on {chosenTargets.insert(target)} else {chosenTargets.remove(target)}
                        }))
                    }
                }
            }
            Button("Refine Selected Stems") {startAI(refinement:true)}
                .disabled(!engineConfigured || (chosenTargets.isEmpty && !drumsep))
            Text("Refinement replaces the active list only on success; original stems remain. Wind is parity-tested; other specialist models still need runtime testing.").font(.caption).foregroundStyle(.secondary)
        }
        Text("Instrument replacement and final mix remain under development.").foregroundStyle(.secondary)
    }
    @ViewBuilder private var engineSetup:some View {
        Text("Offline development runtime").font(.title2)
        Text("Install native ARM64 Python 3.11, NumPy 2.2.6 and ONNX Runtime 1.32.0 in a local virtual environment. The DMG includes worker scripts, not Python or model binaries.")
        Button("Choose Python executable") {if let u=pick("Choose your virtual environment bin/python").first {pythonPath=u.path}}
        TextField("Full path to venv/bin/python",text:$pythonPath).textFieldStyle(.roundedBorder)
        Button("Choose verified assets folder",action:pickFolder)
        Text(assetsPath.isEmpty ? "Not configured":assetsPath).textSelection(.enabled).font(.caption)
        Button("Choose pinned original release APK (specialists, MIDI, identification)") {if let u=pick("Choose exact original-release.apk").first {originalAPK=u.path}}
        Text(originalAPK.isEmpty ? "Not configured":originalAPK).textSelection(.enabled).font(.caption)
        Text("Expected folders: models/sw, models/drumsep_v2.onnx, specialists/<target>/model-manifest.json and <target>-production.onnx. The worker checks pinned checksums before inference.")
        Text("CPU-only baseline. Core ML acceleration and physical M4 benchmarks are pending.").foregroundStyle(.secondary)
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
                        separationControls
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
                        engineSetup
                        Text("Logical CPUs: \(ProcessInfo.processInfo.activeProcessorCount) · Unified memory: \(ProcessInfo.processInfo.physicalMemory / (1024*1024*1024)) GiB")
                    }
                }.disabled(busy)
                VStack(alignment:.leading,spacing:8) {
                    Divider()
                    if let p=jobProgress {
                        Text(p.stage).font(.headline)
                        if p.total>0 {
                            ProgressView(value:min(1,max(0,Double(p.done)/Double(p.total))))
                            Text(String(format:"%.0f%% · Stage ETA %.0f sec",100*Double(p.done)/Double(p.total),max(0,p.eta_seconds)))
                        } else {ProgressView().controlSize(.small)}
                    } else if busy {ProgressView().controlSize(.small)}
                    if let token=jobToken {
                        Button(cancelling ? "Cancelling after current window…" : "Cancel AI Job") {token.cancel();cancelling=true}.disabled(cancelling)
                    }
                    Text(status).textSelection(.enabled)
                }.padding(.top,8)
            }.padding(26)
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
