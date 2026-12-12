import SwiftUI
import AppKit
import AVFoundation
import Combine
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
    @State private var groupPlayer: AVAudioPlayer?
    @State private var groupSelected:Set<String>=[]
    @State private var groupPending:[String:ReplacementRecord]=[:]
    @State private var groupFolder:URL?
    @State private var groupPosition:Double=0
    @State private var groupDuration:Double=0
    @State private var groupPlaying=false
    @State private var groupDragging=false
    @State private var info = ""
    @State private var status = "Import audio to begin."
    @State private var busy = false
    @State private var confirmRemoval = false
    @State private var tab: String? = "Studio"
    @AppStorage("aiPythonPath") private var pythonPath=""
    @AppStorage("aiCPUProfile") private var cpuProfile="baseline"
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
    @AppStorage("synthesisHelperPath") private var helperPath=""
    @State private var replacements:[String:ReplacementRecord]=[:]
    @State private var pendingPreview:ReplacementRecord?
    @State private var replacementSource:String?
    @State private var chosenFontPath=""
    @State private var presets:[InstrumentPreset]=[]
    @State private var selectedPreset:InstrumentPreset?
    @State private var choosingReplacement=false
    @State private var presetSearch=""
    @State private var bestHistories:[String:BestTrackHistory]=[:]
    @State private var mixExcluded:Set<String>=[]
    @State private var finalMix:FinalMixRecord?
    @State private var bestStem:String?
    @State private var bestMode=false
    @State private var bestExhausted=false
    @State private var confirmBestReset=false
    @AppStorage("lastOpenedProject") private var lastProjectID=""
    @State private var projectSearch=""
    @State private var targetSearch=""
    @State private var recoveryWarnings:[String]=[]
    @State private var confirmReseparation=false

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
            invalidateGroup();player?.stop(); player = try AVAudioPlayer(contentsOf: url)
            current = p
            groupSelected=[];groupPending=[:]
            lastProjectID=p.id.uuidString
            recoveryWarnings=[];targetSearch=""
            stems=nil;analyses=[:];replacements=[:];bestHistories=[:];mixExcluded=[];finalMix=nil;pendingPreview=nil;replacementSource=nil;bestStem=nil;bestMode=false;bestExhausted=false;chosenTargets=[];drumsep=false
            let root=url.deletingLastPathComponent()
            do {stems=try AIJob.load(project:root)}
            catch {recoveryWarnings.append("Separation: "+error.localizedDescription)}
            do {analyses=try AnalysisStore.load(project:root,stems:stems)}
            catch {recoveryWarnings.append("MIDI / identification: "+error.localizedDescription)}
            do {replacements=try ReplacementStore.load(project:root,stems:stems,analyses:analyses)}
            catch {recoveryWarnings.append("Replacement: "+error.localizedDescription)}
            do {bestHistories=try BestInstrumentStore.load(project:root,stems:stems,analyses:analyses)}
            catch {recoveryWarnings.append("Best-instrument history: "+error.localizedDescription)}
            do {mixExcluded=try FinalMixStore.excluded(project:root,stems:stems)}
            catch {recoveryWarnings.append("Mix selection: "+error.localizedDescription)}
            do {finalMix=try FinalMixStore.load(project:root)}
            catch {recoveryWarnings.append("Final mix: "+error.localizedDescription)}
            if let files=try? FileManager.default.contentsOfDirectory(at:root,includingPropertiesForKeys:nil),
               files.contains(where:{$0.lastPathComponent.contains(".damaged-")}) {
                recoveryWarnings.append("A damaged metadata index was preserved; a previous valid snapshot may have been restored. Check saved results before continuing.")
            }
            info = String(format: "%.1f s · %.0f Hz · %d channels", a.seconds,a.sampleRate,a.channels)
            status = recoveryWarnings.isEmpty ? "Project opened: "+p.name : "Project opened with recovery notices: "+p.name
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

    private var engineConfigured:Bool {
        var directory:ObjCBool=false
        return !pythonPath.isEmpty && FileManager.default.isExecutableFile(atPath:pythonPath) &&
               !assetsPath.isEmpty && FileManager.default.fileExists(atPath:assetsPath,isDirectory:&directory) && directory.boolValue
    }
    private var specialistProblem:String? {StudioWorkflow.refinementProblem(chosenTargets,drumsep:drumsep)}
    private var originalAPKAvailable:Bool {
        !originalAPK.isEmpty && FileManager.default.isReadableFile(atPath:originalAPK)
    }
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
            invalidateGroup();player?.stop();player=next;next.play()
        } catch {status=error.localizedDescription}
    }
    private func startAI(refinement:Bool) {
        guard !busy,let p=current,engineConfigured else{return}
        let previous=refinement ? stems:nil
        let targets=refinement ? chosenTargets.sorted():[]
        let drums=refinement && drumsep
        if refinement && (previous==nil || (targets.isEmpty && !drums)) {return}
        if refinement,let problem=specialistProblem {status=problem;return}
        if !targets.isEmpty && !originalAPKAvailable {status="Choose the readable pinned original release APK under AI Engines.";return}
        do {
            let source=try projectStore().audioURL(p)
            let root=source.deletingLastPathComponent()
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/desktop_job.py"),FileManager.default.fileExists(atPath:script.path) else {throw StudioError.invalid("Engine resources missing; use the packaged development app")}
            let job=try AIJob.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            let python=URL(fileURLWithPath:pythonPath),assets=URL(fileURLWithPath:assetsPath),apk=originalAPK
            let selectedProfile=cpuProfile=="tuned" ? "tuned":"baseline"
            jobToken=token;jobProgress=nil;cancelling=false;busy=true
            invalidateGroup();player?.stop()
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
                        try AIJob.run(source:source,project:root,job:job,python:python,script:script,assets:assets,previous:previous,targets:targets,drumsep:drums,originalAPK:apk,token:token,runtimeProfile:selectedProfile)
                    }.value
                    groupSelected.formIntersection(Set(result.active.values));groupPending=groupPending.filter{result.active.values.contains($0.key)}
                    stems=result;mixExcluded.formIntersection(Set(result.active.values));finalMix=nil;analyses=analyses.filter{result.active.values.contains($0.key)};replacements=replacements.filter{result.active.values.contains($0.key)};bestHistories=bestHistories.filter{result.active.values.contains($0.key)};pendingPreview=nil;status="Completed: "+String(result.active.count)+" active stems. Saved to project."
                } catch is CancellationError {status="Cancelled. Previous project stems preserved."}
                catch {status=error.localizedDescription}
            }
        } catch {status=error.localizedDescription}
    }
    private var analysisConfigured:Bool {engineConfigured && originalAPKAvailable}
    private func analyze(_ source:String,mode:AnalysisMode) {
        guard !busy,let p=current,analysisConfigured else{return}
        do {
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/desktop_transcription.py"),
                  FileManager.default.fileExists(atPath:script.path) else{throw StudioError.invalid("Missing analysis worker")}
            let job=try AnalysisStore.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            let python=URL(fileURLWithPath:pythonPath),assets=URL(fileURLWithPath:assetsPath),apk=originalAPK,tempo=bpm,key=midiKey.trimmingCharacters(in:.whitespacesAndNewlines)
            jobToken=token;jobProgress=nil;cancelling=false;busy=true;invalidateGroup();player?.stop()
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
                    if mode == .midi {finalMix=nil}
                    groupSelected=groupSelected.filter{analyses[$0]?.midiPath != nil}
                    groupPending=groupPending.filter{analyses[$0.key]?.midiPath==$0.value.midi}
                    replacements=replacements.filter{analyses[$0.key]?.midiPath==$0.value.midi};bestHistories=bestHistories.filter{analyses[$0.key]?.midiPath==$0.value.midi};pendingPreview=nil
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
    private var replacementConfigured:Bool {engineConfigured && !helperPath.isEmpty && FileManager.default.isExecutableFile(atPath:helperPath)}
    private func startReplacement(_ source:String) {
        bestMode=false;bestStem=nil;bestExhausted=false
        replacementSource=source;pendingPreview=nil;presets=[];selectedPreset=nil;presetSearch=""
        chosenFontPath=current?.lastPreset?.soundFont ?? ""
        choosingReplacement=true
    }
    private func startBest(_ source:String,name:String) {
        guard !busy,replacementConfigured else{return}
        bestMode=true;bestStem=name;replacementSource=source;pendingPreview=nil
        bestExhausted=bestHistories[source]?.history.exhausted ?? false
        choosingReplacement=true
        if bestExhausted {confirmBestReset=true}
        else {bestWork(reset:false)}
    }
    private func bestWork(reset:Bool) {
        guard !busy,let p=current,let source=replacementSource,let name=bestStem,replacementConfigured else{return}
        do {
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let fontRoot=try StudioPaths.root().appendingPathComponent("SoundFonts")
            _=try SoundFontStore(root:fontRoot)
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/desktop_replacement.py") else{throw StudioError.invalid("Missing replacement worker")}
            let job=try ReplacementStore.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            let python=URL(fileURLWithPath:pythonPath),helper=URL(fileURLWithPath:helperPath),assets=URL(fileURLWithPath:assetsPath),apk=originalAPK
            busy=true;jobToken=token;jobProgress=nil;cancelling=false
            invalidateGroup();player?.stop();pendingPreview=nil
            status="Finding the best available instrument…"
            Task {
                let poll=Task { @MainActor in
                    while !Task.isCancelled {
                        if let data=try? Data(contentsOf:job.appendingPathComponent("progress.json")),
                           let update=try? JSONDecoder().decode(AIProgress.self,from:data){jobProgress=update}
                        try? await Task.sleep(nanoseconds:250_000_000)
                    }
                }
                defer{poll.cancel();busy=false;jobToken=nil;jobProgress=nil;cancelling=false}
                do {
                    let result=try await Task.detached(priority:.userInitiated) {
                        try BestInstrumentStore.next(project:root,job:job,source:source,stem:name,reset:reset,fontRoot:fontRoot,assets:assets,apk:apk,helper:helper,python:python,script:script,token:token)
                    }.value
                    bestHistories=result.histories;pendingPreview=result.preview
                    bestExhausted=result.preview==nil || (result.histories[source]?.history.exhausted ?? false)
                    if let preview=result.preview {
                        groupPending[source]=preview
                        status="Matched: "+preview.preset.name+". Confirm to use it."
                        playReplacement(preview)
                    } else {status="No more available ranked presets. Start again to rebuild the shortlist."}
                } catch is CancellationError {status="Cancelled. Previous confirmed replacement and history preserved."}
                catch {status=error.localizedDescription}
            }
        } catch {status=error.localizedDescription}
    }
    private var availableFonts:[URL] {
        var urls=fonts.map(\.url)
        if !assetsPath.isEmpty && !originalAPK.isEmpty {
            let folder=URL(fileURLWithPath:assetsPath).appendingPathComponent("soundfonts")
            urls += ((try? FileManager.default.contentsOfDirectory(at:folder,includingPropertiesForKeys:nil)) ?? []).filter{$0.pathExtension.lowercased()=="sf2"}
        }
        return urls.filter{!$0.lastPathComponent.lowercased().filter{$0.isLetter || $0.isNumber}.contains("sscanindia")}
    }
    private func replacementWork(render:Bool) {
        guard !busy,let p=current,let source=replacementSource,!chosenFontPath.isEmpty,availableFonts.contains(where:{$0.path==chosenFontPath}) else{return}
        do {
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let fontRoot=try StudioPaths.root().appendingPathComponent("SoundFonts")
            _=try SoundFontStore(root:fontRoot)
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/desktop_replacement.py") else{throw StudioError.invalid("Missing replacement worker")}
            let job=try ReplacementStore.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            let python=URL(fileURLWithPath:pythonPath),helper=URL(fileURLWithPath:helperPath),assets=URL(fileURLWithPath:assetsPath),font=URL(fileURLWithPath:chosenFontPath),apk=originalAPK
            let preset=selectedPreset,midi=analyses[source]?.midiPath
            let last=p.lastPreset
            busy=true;jobToken=token;jobProgress=nil;cancelling=false
            invalidateGroup();player?.stop();pendingPreview=nil
            if !render {presets=[];selectedPreset=nil}
            status=render ? "Rendering preview…":"Reading presets…"
            Task {
                let poll=Task { @MainActor in
                    while !Task.isCancelled {
                        if let data=try? Data(contentsOf:job.appendingPathComponent("progress.json")),
                           let update=try? JSONDecoder().decode(AIProgress.self,from:data){jobProgress=update}
                        try? await Task.sleep(nanoseconds:250_000_000)
                    }
                }
                defer{poll.cancel();busy=false;jobToken=nil;jobProgress=nil;cancelling=false}
                do {
                    if render,let preset=preset,let midi=midi {
                        let result=try await Task.detached(priority:.userInitiated) {
                            try ReplacementStore.preview(project:root,job:job,source:source,midi:midi,font:font,fontRoot:fontRoot,assets:assets,apk:apk,preset:preset,helper:helper,python:python,script:script,token:token)
                        }.value
                        groupPending[source]=result
                        pendingPreview=result;status="Preview ready. Confirm to use it, or keep original."
                    } else if !render {
                        let result=try await Task.detached(priority:.userInitiated) {
                            try ReplacementStore.catalog(project:root,job:job,font:font,fontRoot:fontRoot,assets:assets,apk:apk,python:python,script:script,token:token)
                        }.value
                        presets=result
                        selectedPreset=result.first{last?.soundFont==font.path && last?.bank==$0.bank && last?.program==$0.program}
                        status=result.isEmpty ? "No standard presets available in this bank.":"Choose a preset."
                    } else {try? FileManager.default.removeItem(at:job);status="Select a preset and valid MIDI."}
                } catch is CancellationError {status="Cancelled. Previous confirmed replacement preserved."}
                catch {status=error.localizedDescription}
            }
        } catch {status=error.localizedDescription}
    }
    private func playReplacement(_ record:ReplacementRecord) {
        do {
            guard let p=current else{return}
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let next=try AVAudioPlayer(contentsOf:ReplacementStore.audioURL(record,project:root))
            invalidateGroup();player?.stop();player=next;next.play()
        } catch {status=error.localizedDescription}
    }
    private func confirmReplacement() {
        do {
            guard !busy,var p=current,let record=pendingPreview else{return}
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            replacements=try ReplacementStore.confirm(record,project:root);finalMix=nil
            invalidateGroup();groupPending.removeValue(forKey:record.source)
            pendingPreview=nil;choosingReplacement=false;status="Replacement confirmed."
            p.lastPreset=PresetSelection(soundFont:record.font,bank:record.preset.bank,program:record.preset.program);p.modified=Date()
            current=p;try projectStore().save(p);refresh()
        } catch {status=error.localizedDescription}
    }
    private func keepOriginal(_ source:String) {
        do {
            guard !busy,let p=current else{return}
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            replacements=try ReplacementStore.keepOriginal(source,project:root);finalMix=nil
            groupPending.removeValue(forKey:source)
            invalidateGroup();player?.stop();pendingPreview=nil;choosingReplacement=false;status="Original stem retained."
        } catch {status=error.localizedDescription}
    }
    private var replacementSheet:some View {
        VStack(alignment:.leading,spacing:12) {
            Text(bestMode ? "Replace with Best Instrument" : "Choose Instrument Preset").font(.title2.bold())
            if bestMode {
                if let source=replacementSource,let history=bestHistories[source]?.history {
                    Text("\(history.tried.count) / \(history.ranked.count) ranked presets tried").font(.caption)
                }
                if let preview=pendingPreview {Text(preview.preset.name).font(.title3);Text(URL(fileURLWithPath:preview.font).lastPathComponent).font(.caption)}
                Text("Offline similarity matching of a three-second MIDI excerpt. Results are estimates, not exact instrument recognition.").font(.caption)
                Button(bestExhausted ? "Start Again…" : "Next Best Instrument") {
                    if bestExhausted {confirmBestReset=true} else {bestWork(reset:false)}
                }.disabled(busy)
            } else {
            Picker("SoundFont",selection:$chosenFontPath) {
                Text("Select a bank").tag("")
                ForEach(availableFonts,id:\.path){font in Text(font.lastPathComponent).tag(font.path)}
            }.disabled(busy)
            .onChange(of:chosenFontPath){_,_ in presets=[];selectedPreset=nil;pendingPreview=nil;invalidateGroup();player?.stop()}
            Button("Load Instrument Presets"){replacementWork(render:false)}.disabled(busy || chosenFontPath.isEmpty)
            TextField("Search presets",text:$presetSearch).disabled(busy)
            List(selection:$selectedPreset) {
                ForEach(presets.filter{presetSearch.isEmpty || $0.name.localizedCaseInsensitiveContains(presetSearch)},id:\.self){preset in
                    Text(preset.name+"  ·  Bank "+String(preset.bank)+" / "+String(preset.program)).tag(preset)
                }
            }.disabled(busy).frame(minHeight:220)
            .onChange(of:selectedPreset){_,_ in pendingPreview=nil;invalidateGroup();player?.stop()}
            }
            HStack {
                if !bestMode {Button("Render Preview"){replacementWork(render:true)}.disabled(busy || selectedPreset==nil || !replacementConfigured)}
                if let preview=pendingPreview {
                    Button("Play Preview"){playReplacement(preview)}.disabled(busy)
                    Button("Confirm"){confirmReplacement()}.disabled(busy)
                }
                Button("Play Original"){if let source=replacementSource{playStem(source)}}.disabled(busy)
                Button("Pause"){player?.pause()}.disabled(busy)
            }
            if let update=jobProgress,busy {Text(update.stage);ProgressView()}
            if busy,let token=jobToken {
                Button(cancelling ? "Cancelling…" : "Cancel Processing"){token.cancel();cancelling=true}.disabled(cancelling)
            }
            Text(status).font(.caption).textSelection(.enabled)
            Text("Rendered previews remain available for Group playback in this project session, even if you close without confirming.").font(.caption).foregroundStyle(.secondary)
            HStack {
                Button("Keep Original"){if let source=replacementSource{keepOriginal(source)}}.disabled(busy)
                Spacer()
                Button("Close"){invalidateGroup();player?.stop();pendingPreview=nil;choosingReplacement=false}.disabled(busy)
            }
        }.padding(24).frame(minWidth:660,minHeight:480).interactiveDismissDisabled(busy)
        .confirmationDialog("Restart best-instrument matching?",isPresented:$confirmBestReset,titleVisibility:.visible) {
            Button("Start Again"){bestWork(reset:true)}
            Button("Cancel",role:.cancel){}
        } message:{Text("This resets the ranked preset history for this MIDI track only. Confirmed audio is unchanged.")}
    }
    private func setMixExcluded(_ value:Set<String>) {
        guard !busy,let p=current else{return}
        do {
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            try FinalMixStore.saveExcluded(value,project:root)
            mixExcluded=value;finalMix=nil
            invalidateGroup();player?.stop();status="Mix selection saved. Render final mix again."
        } catch {status=error.localizedDescription}
    }
    private func renderFinalMix() {
        guard !busy,let p=current else{return}
        do {
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let job=try FinalMixStore.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            busy=true;jobToken=token;jobProgress=nil;cancelling=false;invalidateGroup();player?.stop()
            status="Rendering final audio mix…"
            Task {
                let poll=Task { @MainActor in
                    while !Task.isCancelled {
                        if let data=try? Data(contentsOf:job.appendingPathComponent("progress.json")),
                           let update=try? JSONDecoder().decode(AIProgress.self,from:data){jobProgress=update}
                        try? await Task.sleep(nanoseconds:250_000_000)
                    }
                }
                defer{poll.cancel();busy=false;jobToken=nil;jobProgress=nil;cancelling=false}
                do {
                    let result=try await Task.detached(priority:.userInitiated) {
                        let start=Date()
                        var last=Date.distantPast
                        return try FinalMixStore.render(project:root,job:job,token:token){done,total in
                            let now=Date()
                            if now.timeIntervalSince(last)<0.25 && done<total{return}
                            last=now
                            let eta=now.timeIntervalSince(start)*Double(max(0,total-done))/Double(max(1,done))
                            let json:[String:Any]=["stage":"Mixing selected tracks","done":done,"total":total,"eta_seconds":eta]
                            if let data=try? JSONSerialization.data(withJSONObject:json){try? data.write(to:job.appendingPathComponent("progress.json"),options:.atomic)}
                        }
                    }.value
                    finalMix=result
                    status="Final WAV ready: "+String(result.tracks.count)+" tracks."
                } catch is CancellationError {status="Mix cancelled. Previous valid mix preserved."}
                catch {status=error.localizedDescription}
            }
        } catch {status=error.localizedDescription}
    }
    private func playFinalMix() {
        do {
            guard let p=current else{return}
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            guard let record=try FinalMixStore.load(project:root) else{throw StudioError.invalid("Render the current mix first")}
            let next=try AVAudioPlayer(contentsOf:FinalMixStore.audioURL(record,project:root))
            invalidateGroup();player?.stop();player=next;next.play()
        } catch {status=error.localizedDescription}
    }
    private func exportFinalMix() {
        guard !busy,let p=current else{return}
        do {
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let panel=NSSavePanel();panel.nameFieldStringValue="Final Mix.wav"
            guard panel.runModal() == .OK,let destination=panel.url else{return}
            busy=true;status="Exporting WAV…"
            Task {
                defer{busy=false}
                do {
                    try await Task.detached(priority:.userInitiated) {try FinalMixStore.export(project:root,destination:destination)}.value
                    status="Final WAV exported."
                } catch {status=error.localizedDescription}
            }
        } catch {status=error.localizedDescription}
    }
    @ViewBuilder private var finalMixControls:some View {
        if let result=stems {
            Divider()
            Text("Final Audio Mix").font(.title2.bold())
            Text("Include only selected active stems. Confirmed replacements take precedence over original audio.").font(.caption)
            HStack {
                Button("Include All"){setMixExcluded([])}
                Button("Exclude All"){setMixExcluded(Set(result.active.values))}
                Spacer()
                Text(String(result.active.values.filter{!mixExcluded.contains($0)}.count)+" tracks included").font(.caption)
            }
            Button("Render Final Mix"){renderFinalMix()}.disabled(result.active.values.allSatisfy{mixExcluded.contains($0)})
            if let mix=finalMix {
                Text(String(format:"%.1f seconds · stereo PCM16 · 44.1 kHz · peak scale %.3f",Double(mix.frames)/44100,mix.scale)).font(.caption)
                HStack {
                    Button("Play Final Mix"){playFinalMix()}
                    Button("Pause"){player?.pause()}
                    Button("Export Final WAV…"){exportFinalMix()}
                }
            } else {Text("Render after changing tracks or confirmed replacements.").font(.caption).foregroundStyle(.secondary)}
        }
    }
    private func invalidateGroup() {
        groupPlayer?.stop();groupPlayer=nil
        groupPosition=0;groupDuration=0;groupPlaying=false;groupDragging=false
        if let folder=groupFolder {try? FileManager.default.removeItem(at:folder)}
        groupFolder=nil
    }
    private func playGroup() {
        guard !busy,let project=current,!groupSelected.isEmpty else{return}
        invalidateGroup();player?.stop()
        do {
            let root=try projectStore().audioURL(project).deletingLastPathComponent()
            let inputs=try MIDIGroupPreview.inputs(project:root,selected:groupSelected,pending:groupPending)
            let folder=FileManager.default.temporaryDirectory.appendingPathComponent("MusicStudioGroup-"+UUID().uuidString)
            try FileManager.default.createDirectory(at:folder,withIntermediateDirectories:false)
            let output=folder.appendingPathComponent("group.wav")
            let token=JobCancellation(flag:folder.appendingPathComponent("cancel"))
            jobToken=token;jobProgress=nil;cancelling=false;busy=true;status="Preparing synchronized MIDI group…"
            Task {
                var success=false
                defer {
                    busy=false;jobToken=nil;jobProgress=nil;cancelling=false
                    if !success {try? FileManager.default.removeItem(at:folder)}
                }
                do {
                    _=try await Task.detached(priority:.userInitiated) {
                        try PCMFinalMixer.render(inputs:inputs,output:output,cancelled:{token.isCancelled})
                    }.value
                    if token.isCancelled {throw CancellationError()}
                    let next=try AVAudioPlayer(contentsOf:output)
                    guard next.prepareToPlay(),next.play() else {throw StudioError.invalid("Group playback could not start")}
                    groupPlayer=next;groupFolder=folder;groupDuration=next.duration;groupPosition=0;groupPlaying=true
                    success=true;status="MIDI group ready. Seek, pause or stop all selected tracks together."
                } catch is CancellationError {status="Group preview cancelled. Confirmed choices are unchanged."}
                catch {status=error.localizedDescription}
            }
        } catch {status=error.localizedDescription}
    }
    private func groupClock(_ seconds:Double)->String {
        let n=Int(max(0,seconds))
        return String(format:"%02d:%02d",n/60,n%60)
    }
    private var midiGroupControls:some View {
        VStack(alignment:.leading,spacing:8) {
            Text("MIDI Group Playback").font(.headline)
            Text("Select Group on any converted MIDI row. Original, confirmed and unconfirmed rendered replacements can play together. Final mix choices are unchanged.").font(.caption)
            Button("Play Group (\\(groupSelected.count))"){playGroup()}.disabled(groupSelected.isEmpty || busy)
            if let active=groupPlayer {
                HStack {
                    Button(groupPlaying ? "Pause Group":"Resume Group") {
                        if active.isPlaying {active.pause()} else {
                            if active.currentTime >= active.duration {active.currentTime=0}
                            _=active.play()
                        }
                        groupPlaying=active.isPlaying
                    }
                    Button("Stop Group") {active.stop();active.currentTime=0;groupPosition=0;groupPlaying=false}
                }
                Slider(value:Binding(get:{groupPosition},set:{value in
                    groupPosition=value;active.currentTime=value
                }),in:0...max(0.001,groupDuration),onEditingChanged:{groupDragging=$0})
                Text(groupClock(groupPosition)+" / "+groupClock(groupDuration)).font(.caption.monospacedDigit())
            }
        }
    }
    @ViewBuilder private func analysisRow(name:String,path:String)->some View {
        VStack(alignment:.leading,spacing:6) {
            HStack {
                Toggle(isOn:Binding(get:{!mixExcluded.contains(path)},set:{included in
                    var next=mixExcluded
                    if included{next.remove(path)}else{next.insert(path)}
                    setMixExcluded(next)
                })){Text(name).font(.headline)}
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
                        Button("Choose Instrument Preset"){startReplacement(path)}.disabled(!replacementConfigured || midi.noteCount==0)
                        Button(bestHistories[path]==nil ? "Replace with Best Instrument" : "Next Best Instrument"){startBest(path,name:name)}.disabled(!replacementConfigured || midi.noteCount==0)
                        Spacer()
                        Toggle("Group",isOn:Binding(get:{groupSelected.contains(path)},set:{selected in
                            invalidateGroup()
                            if selected {groupSelected.insert(path)} else {groupSelected.remove(path)}
                        })).toggleStyle(.checkbox)
                    }.font(.caption)
                    Text(groupPending[path] != nil ? "Replaced Not Confirmed" : (replacements[path] != nil ? "Replaced Confirmed" : "Original Confirmed")).font(.caption)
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
            if let r=replacements[path] {
                HStack {Text("Confirmed: "+r.preset.name);Button("Play Replacement"){playReplacement(r)};Button("Keep Original"){keepOriginal(path)}}.font(.caption)
            }
            Divider()
        }
    }
    @ViewBuilder private var separationControls:some View {
        if !engineConfigured {
            Text("Set up the native ARM64 Python environment and verified assets under AI Engines.").foregroundStyle(.secondary)
        }
        Button(stems==nil ? "Separate Six Main Stems" : "Separate Again…") {
            if stems==nil {startAI(refinement:false)} else {confirmReseparation=true}
        }.disabled(current==nil || !engineConfigured)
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
            if result.active.values.contains(where:{analyses[$0]?.midiPath != nil}) {midiGroupControls}
            DisclosureGroup("Preserved original six stems") {
                ForEach(result.base.keys.sorted(),id:\.self) {name in
                    Button("Play "+name) {if let path=result.base[name] {playStem(path)}}
                }
            }
            Text("Refine from the original six stems").font(.headline)
            Toggle("DrumSep (kick, snare, cymbals, toms)",isOn:$drumsep)
            DisclosureGroup("Choose specialist models ("+String(chosenTargets.count)+")") {
                TextField("Search instruments or groups",text:$targetSearch)
                Button("Clear selection"){chosenTargets=[];drumsep=false}
                LazyVGrid(columns:[GridItem(.adaptive(minimum:170))],alignment:.leading) {
                    ForEach(AIJob.targets.filter{targetSearch.isEmpty || $0.localizedCaseInsensitiveContains(targetSearch)},id:\.self) {target in
                        Toggle(target,isOn:Binding(get:{chosenTargets.contains(target)},set:{on in
                            if on {chosenTargets.insert(target)} else {chosenTargets.remove(target)}
                        }))
                    }
                }
            }
            if let problem=specialistProblem {Text(problem).font(.caption).foregroundStyle(.orange)}
            Button("Refine Selected Stems") {startAI(refinement:true)}
                .disabled(!engineConfigured || (chosenTargets.isEmpty && !drumsep) || specialistProblem != nil || (!chosenTargets.isEmpty && !originalAPKAvailable))
            Text("Refinement replaces the active list only on success; original stems remain. Wind is parity-tested; other specialist models still need runtime testing.").font(.caption).foregroundStyle(.secondary)
        }
        finalMixControls
    }
    @ViewBuilder private var engineSetup:some View {
        Text("Offline development runtime").font(.title2)
        Label(engineConfigured ? "Runtime paths available (model integrity checked at execution)" : "Runtime paths missing or invalid",systemImage:engineConfigured ? "checkmark.circle":"exclamationmark.triangle").foregroundStyle(engineConfigured ? Color.green:Color.orange)
        Text("Install native ARM64 Python 3.11, NumPy 2.2.6 and ONNX Runtime 1.32.0 in a local virtual environment. The DMG includes worker scripts, not Python or model binaries.")
        Button("Choose Python executable") {if let u=pick("Choose your virtual environment bin/python").first {pythonPath=u.path}}
        TextField("Full path to venv/bin/python",text:$pythonPath).textFieldStyle(.roundedBorder)
        Button("Choose verified assets folder",action:pickFolder)
        Text(assetsPath.isEmpty ? "Not configured":assetsPath).textSelection(.enabled).font(.caption)
        Button("Choose pinned original release APK (specialists, MIDI, identification)") {if let u=pick("Choose exact original-release.apk").first {originalAPK=u.path}}
        Text(originalAPK.isEmpty ? "Not configured":originalAPK).textSelection(.enabled).font(.caption)
        Text("Expected folders: models/sw, models/drumsep_v2.onnx, specialists/<target>/model-manifest.json and <target>-production.onnx. The worker checks pinned checksums before inference.")
        Button("Choose native FluidSynth helper"){if let u=pick("Choose compiled studio-synth executable").first{helperPath=u.path}}
        TextField("Full path to studio-synth",text:$helperPath).textFieldStyle(.roundedBorder)
        Text("The development helper needs native Homebrew FluidSynth installed. See bundled Engine README.").font(.caption)
        Picker("Separation CPU profile",selection:$cpuProfile) {
            Text("Verified baseline").tag("baseline")
            Text("Memory-bounded tuning (experimental)").tag("tuned")
        }.disabled(busy)
        Text("Tuned profile uses bounded FFT batches and RAM-based thread limits for SW and specialist separation. Real-model parity and physical M4 speed are pending. DrumSep and Core ML defaults are unchanged.").font(.caption).foregroundStyle(.secondary)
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
                            Button("Play") { invalidateGroup();player?.play() }.disabled(player == nil)
                            Button("Pause") { player?.pause() }.disabled(player == nil)
                        }
                        if let p=current {
                            Text(p.name).font(.title2)
                            Text(info).foregroundStyle(.secondary)
                        }
                        Text("Load Project").font(.headline)
                        TextField("Search saved projects",text:$projectSearch)
                        ForEach(projects.filter{projectSearch.isEmpty || $0.name.localizedCaseInsensitiveContains(projectSearch)}) { p in
                            Button {load(p)} label:{Label(p.name,systemImage:current?.id==p.id ? "checkmark.circle.fill":"folder")}.buttonStyle(.link)
                        }
                        if !recoveryWarnings.isEmpty {
                            DisclosureGroup("Recovery notices ("+String(recoveryWarnings.count)+")") {
                                ForEach(Array(recoveryWarnings.enumerated()),id:\.offset){entry in Text(entry.element).font(.caption).textSelection(.enabled)}
                                Button("Show project files") {
                                    if let p=current,let url=try? projectStore().audioURL(p) {NSWorkspace.shared.activateFileViewerSelecting([url])}
                                }
                            }.foregroundStyle(.orange)
                        }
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
        }.task {
            refresh()
            if current==nil,let id=UUID(uuidString:lastProjectID),let p=projects.first(where:{$0.id==id}) {load(p)}
        }
        .onReceive(Timer.publish(every:0.1,on:.main,in:.common).autoconnect()) { _ in
            if let active=groupPlayer {
                if !groupDragging {groupPosition=active.currentTime}
                groupPlaying=active.isPlaying
            }
        }
        .onDisappear {invalidateGroup()}
        .confirmationDialog("Separate this project again?",isPresented:$confirmReseparation,titleVisibility:.visible) {
            Button("Separate Again"){startAI(refinement:false)}
            Button("Cancel",role:.cancel){}
        } message:{Text("Successful separation replaces the active stem list. Existing audio files remain; MIDI, replacements and mixes tied to older stems may no longer be active.")}
        .sheet(isPresented:$choosingReplacement){replacementSheet}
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
