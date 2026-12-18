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
    @State private var processingActivity:NSObjectProtocol?
    @State private var confirmRemoval = false
    @State private var tab: String? = "Studio"
    @AppStorage("aiPythonPath") private var pythonPath=""
    @AppStorage("aiCPUProfile") private var cpuProfile="baseline"
    @AppStorage("aiAssetsPath") private var assetsPath=""
    @AppStorage("mdxModelPath") private var mdxModelPath=""
    @AppStorage("aiOriginalAPK") private var originalAPK=""
    @State private var specialistRows:[SpecialistModelStatus]=[]
    @State private var stems:StemResult?
    @State private var chosenTargets: Set<String> = []
    @State private var drumsep=false
    @State private var jobToken:JobCancellation?
    @State private var jobProgress:AIProgress?
    @State private var cancelling=false
    @State private var analyses:[String:StemAnalysis]=[:]
    @State private var bpm=120.0
    @State private var midiKey=""
    @State private var detectedLabels:Set<String>=[]
    @AppStorage("synthesisHelperPath") private var helperPath=""
    @State private var replacements:[String:ReplacementRecord]=[:]
    @State private var pendingPreview:ReplacementRecord?
    @State private var groupPreviews:[String:ReplacementRecord]=[:]
    @State private var needsReplacementRender:Set<String>=[]
    @State private var replacementUndo:[ReplacementState]=[]
    @State private var replacementRedo:[ReplacementState]=[]
    @State private var replacementStateUnavailable=false
    @State private var groupSelected:Set<String>=[]
    @State private var originalGroupSelected:Set<String>=[]
    @State private var midiSelected:Set<String>=[]
    @State private var pendingMIDIBatch:MIDIBatchCheckpoint?
    @State private var activeMIDISource:String?
    @State private var groupChoices:[String:GroupAudioChoice]=[:]
    @State private var groupDirectory:URL?
    @State private var groupPlaying=false
    @State private var groupPreparationToken:JobCancellation?
    @State private var replacementSource:String?
    @State private var chosenFontPath=""
    @State private var presets:[InstrumentPreset]=[]
    @State private var selectedPreset:InstrumentPreset?
    @State private var choosingReplacement=false
    @State private var presetSearch=""
    @State private var libraryPresets:[LibraryPreset]=[]
    @State private var librarySelection:LibraryPreset?
    @State private var libraryCategory="All"
    @State private var libraryOrder:LibraryOrder = .nameAsc
    @State private var libraryVisible=30
    @State private var globalBrowser=false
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
    @State private var resetParent:String?
    @State private var confirmResetParent=false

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
            stopGroup();player?.stop(); player = try AVAudioPlayer(contentsOf: url)
            groupSelected=[];originalGroupSelected=[];midiSelected=[];groupPreviews=[:];groupChoices=[:]
            needsReplacementRender=[];replacementUndo=[];replacementRedo=[];replacementStateUnavailable=false
            current = p
            detectedLabels=[]
            bpm=p.inspection?.bpm ?? 120;midiKey=p.inspection?.key ?? ""
            lastProjectID=p.id.uuidString
            recoveryWarnings=[];targetSearch=""
            stems=nil;analyses=[:];replacements=[:];bestHistories=[:];mixExcluded=[];finalMix=nil;pendingPreview=nil;replacementSource=nil;bestStem=nil;bestMode=false;bestExhausted=false;chosenTargets=[];drumsep=false
            let root=url.deletingLastPathComponent()
            do {stems=try AIJob.load(project:root)}
            catch {recoveryWarnings.append("Separation: "+error.localizedDescription)}
            pendingMIDIBatch=nil;activeMIDISource=nil
            do {if let stems=stems{pendingMIDIBatch=try MIDIBatchStore.load(root,active:stems.active)}}catch{recoveryWarnings.append("Saved MIDI batch: "+error.localizedDescription)}
            do {analyses=try AnalysisStore.load(project:root,stems:stems)}
            catch {recoveryWarnings.append("MIDI / identification: "+error.localizedDescription)}
            do {applyReplacementState(try ReplacementStore.loadState(project:root,stems:stems,analyses:analyses))}
            catch {replacementStateUnavailable=true;recoveryWarnings.append("Replacement: "+error.localizedDescription)}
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
            if let saved=p.editingState {
                let valid=Set(stems?.active.values.map{$0} ?? [])
                let midi=Set(analyses.compactMap{$0.value.midiPath==nil ? nil:$0.key})
                let restored=saved.validated(active:valid,midi:midi,confirmed:Set(replacements.keys),previews:Set(groupPreviews.keys),targets:Set(AIJob.targets))
                bpm=restored.bpm;midiKey=restored.key;chosenTargets=restored.selectedTargets;drumsep=restored.useDrum
                originalGroupSelected=restored.originalGroup;midiSelected=restored.midiSelection
                groupSelected=restored.midiGroup;groupChoices=restored.groupChoices
                detectedLabels=(restored.detectedLabels ?? []).intersection(p.originalIdentification?.hits.map{$0.label} ?? [])
            }
            info = String(format: "%.1f s · %.0f Hz · %d channels", a.seconds,a.sampleRate,a.channels)
            status = recoveryWarnings.isEmpty ? "Project opened: "+p.name : "Project opened with recovery notices: "+p.name
        } catch { status = error.localizedDescription }
    }
    private func editingSnapshot()->ProjectEditingState {
        var snapshot=ProjectEditingState(bpm:bpm,key:midiKey,selectedTargets:chosenTargets,useDrum:drumsep,
            originalGroup:originalGroupSelected,midiSelection:midiSelected,midiGroup:groupSelected,groupChoices:groupChoices)
        snapshot.detectedLabels=detectedLabels
        return snapshot
    }
    private func saveCurrentProject() {
        guard !busy, let project = current else { return }
        let store: ProjectStore
        let location: URL
        do {
            store = try projectStore()
            location = try store.projectDirectory(project)
        } catch {
            showProjectSaveError(error)
            return
        }
        let alert = NSAlert()
        alert.messageText = "Save Project"
        let prompt = "Enter a name for this project. Your audio and processing results will remain in the same project.\n\nLocal save location:\n" + location.path
        alert.informativeText = prompt
        let input = NSTextField(string: project.name)
        input.frame = NSRect(x: 0, y: 0, width: 340, height: 24)
        alert.accessoryView = input
        alert.addButton(withTitle: "Save")
        alert.addButton(withTitle: "Cancel")
        alert.window.initialFirstResponder = input
        while alert.runModal() == .alertFirstButtonReturn {
            let name: String
            do {
                name = try ProjectStore.validatedProjectName(input.stringValue)
            } catch {
                alert.informativeText = error.localizedDescription + "\n\n" + prompt
                continue
            }
            do {
                let saved = try store.saveNamed(project, name: name, editingState: editingSnapshot())
                current = saved
                lastProjectID = saved.id.uuidString
                if !projectSearch.isEmpty && !saved.name.localizedCaseInsensitiveContains(projectSearch) {
                    projectSearch = ""
                }
                // Update the visible saved-project list immediately, without reloading audio or edits.
                projects.removeAll { $0.id == saved.id }
                projects.insert(saved, at: 0)
                status = "Project saved: " + saved.name
            } catch {
                showProjectSaveError(error)
            }
            return
        }
    }
    private func showProjectSaveError(_ error: Error) {
        status = error.localizedDescription
        let failure = NSAlert()
        failure.alertStyle = .warning
        failure.messageText = "Could not save project"
        failure.informativeText = error.localizedDescription
        failure.addButton(withTitle: "OK")
        failure.runModal()
    }
    @ViewBuilder private func projectLocation(_ project: SongProject) -> some View {
        if let location = try? projectStore().projectDirectory(project) {
            VStack(alignment: .leading, spacing: 4) {
                Text("Local project folder").font(.caption).foregroundStyle(.secondary)
                Text(location.path).font(.caption.monospaced())
                    .textSelection(.enabled)
                    .fixedSize(horizontal: false, vertical: true)
                HStack {
                    Button("Show in Finder") {
                        if !NSWorkspace.shared.open(location) {
                            status = "Could not open project folder."
                        }
                    }
                    Button("Copy Path") {
                        NSPasteboard.general.clearContents()
                        NSPasteboard.general.setString(location.path, forType: .string)
                        status = "Project path copied."
                    }
                }
            }
        } else {
            Text("Local project folder unavailable.").font(.caption).foregroundStyle(.secondary)
        }
    }
    private func inspectAudio(){
        guard !busy,let p=current else{return}
        do{
            let url=try projectStore().audioURL(p)
            let token=JobCancellation(flag:url.deletingLastPathComponent().appendingPathComponent("inspect-"+UUID().uuidString+".cancel"))
            busy=true;jobToken=token;cancelling=false;status="Inspecting audio for BPM and key…"
            Task {
                defer{busy=false;jobToken=nil;jobProgress=nil;cancelling=false}
                do{
                    let result=try await Task.detached(priority:.userInitiated){
                        try AudioInspection.inspect(url,cancelled:{token.isCancelled})
                    }.value
                    guard !token.isCancelled,current?.id==p.id else{return}
                    var next=p
                    next.inspection=result;bpm=result.bpm ?? 120;midiKey=result.key ?? ""
                    next.editingState=editingSnapshot();next.modified=Date()
                    try projectStore().save(next);current=next;refresh()
                    let tempo=result.bpm.map{String(format:"%.1f",$0)} ?? "uncertain"
                    status="Estimated BPM: "+tempo+" · Estimated key: "+(result.key ?? "uncertain")
                }catch is CancellationError{status="Audio inspection cancelled."}
                catch{status=error.localizedDescription}
            }
        }catch{status=error.localizedDescription}
    }
    private func identifyOriginal(){
        guard !busy,let p=current,analysisConfigured else{return}
        do{
            let source=try projectStore().audioURL(p),root=source.deletingLastPathComponent()
            let job=try AnalysisStore.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/desktop_transcription.py") else{throw StudioError.invalid("Missing analysis worker")}
            let python=URL(fileURLWithPath:pythonPath),assets=URL(fileURLWithPath:assetsPath),apk=originalAPK
            stopGroup();player?.stop();busy=true;jobToken=token;cancelling=false;jobProgress=nil
            status="Identifying instruments in original audio offline…"
            Task{
                let poll=Task{@MainActor in
                    while !Task.isCancelled{
                        if let data=try? Data(contentsOf:job.appendingPathComponent("progress.json")),let update=try? JSONDecoder().decode(AIProgress.self,from:data){jobProgress=update}
                        try? await Task.sleep(nanoseconds:250_000_000)
                    }
                }
                defer{poll.cancel();busy=false;jobToken=nil;jobProgress=nil;cancelling=false}
                do{
                    let result=try await Task.detached(priority:.userInitiated){
                        try OriginalIdentification.run(project:root,source:source,job:job,python:python,script:script,assets:assets,apk:apk,token:token)
                    }.value
                    guard !token.isCancelled,current?.id==p.id else{return}
                    var next=p;next.originalIdentification=result
                    detectedLabels.formIntersection(result.hits.map{$0.label})
                    next.editingState=editingSnapshot();next.modified=Date()
                    try projectStore().save(next);current=next;refresh()
                    status=result.hits.isEmpty ? "No confident instrument candidates." : "Select detected instruments for Other separation. Scores are model estimates."
                }catch is CancellationError{status="Original identification cancelled."}
                catch{status=error.localizedDescription}
            }
        }catch{status=error.localizedDescription}
    }
    private func auditionDetected(_ label:String){
        guard !busy,let result=stems else{status="Separate the six main stems first.";return}
        guard let target=DetectedInstrumentPolicy.resolve(label,targets:Set(AIJob.targets)) else{status="No individual separation model for "+label;return}
        guard let item=DetectedInstrumentPolicy.audition(target,basePaths:result.base,active:result.active) else{status="Complete the corresponding specialist or Drums separation first.";return}
        playStem(item.path)
        if item.combined{status="Playing combined Cymbals (Ride/Crash)"}
    }
    @ViewBuilder private var originalIdentificationControls:some View{
        Button("Identify Original Song Instruments",action:identifyOriginal).disabled(busy || current==nil || !analysisConfigured)
        if let result=current?.originalIdentification{
            let grouped=Dictionary(grouping:result.hits,by:{$0.label})
            Text("Detected instrument candidates").font(.headline)
            ForEach(grouped.keys.sorted(),id:\.self){label in
                HStack{
                    Toggle(InstrumentLabels.icon(InstrumentLabels.category(label))+" "+label,isOn:Binding(get:{detectedLabels.contains(label)},set:{on in
                        if on{detectedLabels.insert(label)}else{detectedLabels.remove(label)}
                    })).toggleStyle(.checkbox)
                    Text((grouped[label] ?? []).map{$0.model+": "+String(Int($0.score*100))+"%"}.joined(separator:" / ")).font(.caption)
                    Spacer()
                    Button("Play"){auditionDetected(label)}.disabled(busy || stems==nil)
                }.disabled(busy)
            }
            Text("Scores are estimates, not exact instrument recognition. Only available separated stems can be auditioned.").font(.caption)
        }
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
    private func importName(_ title:String,defaultName:String)->String? {
        let alert=NSAlert();alert.messageText=title
        let input=NSTextField(string:defaultName);input.frame=NSRect(x:0,y:0,width:300,height:24)
        alert.accessoryView=input;alert.addButton(withTitle:"Import");alert.addButton(withTitle:"Cancel")
        return alert.runModal() == .alertFirstButtonReturn ? input.stringValue:nil
    }
    private func installFontFolder() {
        let panel=NSOpenPanel();panel.canChooseDirectories=true;panel.canChooseFiles=false
        guard panel.runModal() == .OK,let folder=panel.url,
              let label=importName("Name the imported SoundFont folder",defaultName:folder.lastPathComponent) else{return}
        busy=true;status="Importing SF2 folder…"
        Task {
            defer{busy=false;refresh()}
            do {
                status=try await Task.detached(priority:.userInitiated) {
                    let store=try SoundFontStore(root:StudioPaths.root().appendingPathComponent("SoundFonts"))
                    let root=folder.resolvingSymlinksInPath()
                    guard let files=FileManager.default.enumerator(at:root,includingPropertiesForKeys:[.isSymbolicLinkKey,.isRegularFileKey],options:[.skipsHiddenFiles]) else{throw StudioError.invalid("Cannot read folder")}
                    var installed=0;var failed=0
                    for case let file as URL in files {
                        let v=try file.resourceValues(forKeys:[.isSymbolicLinkKey,.isRegularFileKey])
                        if v.isSymbolicLink==true {files.skipDescendants();continue}
                        guard v.isRegularFile==true,file.pathExtension.lowercased()=="sf2",file.path.hasPrefix(root.path+"/") else{continue}
                        let relative=String(file.path.dropFirst(root.path.count+1)).split(separator:"/").dropLast().map(String.init)
                        do{_ = try store.install(file,subfolders:[label]+relative);installed+=1}catch{failed+=1}
                    }
                    return "Folder imported: "+String(installed)+" installed, "+String(failed)+" failed."
                }.value
            } catch {status=error.localizedDescription}
        }
    }
    private func installFonts() {
        let urls = pick("Choose SF2 SoundFonts (up to 1.5 GB each)",multiple:true)
        guard !urls.isEmpty else { return }
        let rename:String?
        if urls.count==1 {guard let label=importName("Rename SoundFont",defaultName:urls[0].deletingPathExtension().lastPathComponent) else{return};rename=label}else{rename=nil}
        busy = true; status = "Installing SoundFonts…"
        Task {
            do {
                let summary = try await Task.detached(priority: .userInitiated) {
                    let store = try SoundFontStore(root: StudioPaths.root().appendingPathComponent("SoundFonts"))
                    var ok=0; var failed:[String]=[]
                    for url in urls {
                        do { _ = try store.install(url,name:rename); ok += 1 }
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
    private var effectiveTargets:Set<String>{
        DetectedInstrumentPolicy.selectOther(explicit:chosenTargets,labels:detectedLabels,targets:Set(AIJob.targets)){candidate in
            StudioWorkflow.refinementProblem(candidate,drumsep:drumsep)==nil
        }
    }
    private var specialistProblem:String? {StudioWorkflow.refinementProblem(effectiveTargets,drumsep:drumsep)}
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
            stopGroup();player?.stop();player=next;next.play()
        } catch {status=error.localizedDescription}
    }
    private func startAI(refinement:Bool,stage:SeparationStage = .advanced) {
        guard !busy,let p=current,engineConfigured else{return}
        let previous=refinement ? stems:nil
        do {
            let request=try SeparationStagePolicy.request(refinement ? stage : .base,active:stems?.active,selected:effectiveTargets,drumSelected:drumsep,pendingMIDI:pendingMIDIBatch != nil)
            let targets=request.targets,drums=request.drums
            if !targets.isEmpty && !originalAPKAvailable {status="Choose the readable pinned original release APK under AI Engines.";return}
            let source=try projectStore().audioURL(p)
            let root=source.deletingLastPathComponent()
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/desktop_job.py"),FileManager.default.fileExists(atPath:script.path) else {throw StudioError.invalid("Engine resources missing; use the packaged development app")}
            let job=try AIJob.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            let python=URL(fileURLWithPath:pythonPath),assets=URL(fileURLWithPath:assetsPath),apk=originalAPK
            let selectedProfile=cpuProfile=="tuned" ? "tuned":"baseline"
            let selectedMDX=mdxModelPath
            jobToken=token;jobProgress=nil;cancelling=false;busy=true
            stopGroup();player?.stop()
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
                        try AIJob.run(source:source,project:root,job:job,python:python,script:script,assets:assets,previous:previous,targets:targets,drumsep:drums,originalAPK:apk,token:token,runtimeProfile:selectedProfile,drumEngine:"mdx23c",mdxModel:selectedMDX)
                    }.value
                    originalGroupSelected.formIntersection(Set(result.active.values));groupSelected.formIntersection(Set(result.active.values));midiSelected.formIntersection(Set(result.active.values));groupPreviews=groupPreviews.filter{result.active.values.contains($0.key)};groupChoices=groupChoices.filter{result.active.values.contains($0.key)}
                    replacementUndo=[];replacementRedo=[];needsReplacementRender.formIntersection(result.active.values)
                    stems=result;mixExcluded.formIntersection(Set(result.active.values));finalMix=nil;analyses=analyses.filter{result.active.values.contains($0.key)};replacements=replacements.filter{result.active.values.contains($0.key)};bestHistories=bestHistories.filter{result.active.values.contains($0.key)};pendingPreview=nil;status="Completed: "+String(result.active.count)+" active stems. Saved to project."
                } catch is CancellationError {status="Cancelled. Previous project stems preserved."}
                catch {status=error.localizedDescription}
            }
        } catch {status=error.localizedDescription}
    }
    private var analysisConfigured:Bool {engineConfigured && originalAPKAvailable}
    private func analyze(_ source:String,mode:AnalysisMode) { analyzeSources([source],mode:mode) }
    private func analyzeSources(_ sources:[String],mode:AnalysisMode,resume:Bool=false) {
        guard !busy,let p=current,analysisConfigured,!sources.isEmpty else{return}
        do {
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/desktop_transcription.py"),
                  FileManager.default.fileExists(atPath:script.path) else{throw StudioError.invalid("Missing analysis worker")}
            let python=URL(fileURLWithPath:pythonPath),assets=URL(fileURLWithPath:assetsPath),apk=originalAPK
            var work=sources,tempo=bpm,key=midiKey.trimmingCharacters(in:.whitespacesAndNewlines)
            if mode == .midi {
                guard let active=try AIJob.load(project:root) else{throw StudioError.invalid("Separate audio first")}
                if let saved=try MIDIBatchStore.load(root,active:active.active) {
                    guard resume else{throw StudioError.invalid("Resume or discard the saved MIDI batch first")}
                    tempo=saved.bpm;key=saved.key;work=saved.remaining(current:try AnalysisStore.load(project:root,stems:active));pendingMIDIBatch=saved
                }else{
                    let batch=MIDIBatchCheckpoint(active:active.active,sources:sources,bpm:tempo,key:key,initialMIDI:analyses.compactMapValues{$0.midiPath})
                    try MIDIBatchStore.save(batch,root:root);pendingMIDIBatch=batch
                }
            }
            let batchSources=work,batchTempo=tempo,batchKey=key,batchID=pendingMIDIBatch?.id?.uuidString.lowercased()
            stopGroup();player?.stop();busy=true;cancelling=false;jobProgress=nil
            Task {
                defer {busy=false;jobToken=nil;jobProgress=nil;cancelling=false;activeMIDISource=nil}
                var done=0
                do {
                    for source in batchSources {
                        if mode == .midi{activeMIDISource=source}
                        let job=try AnalysisStore.makeDirectory(project:root)
                        let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
                        jobToken=token;jobProgress=nil
                        status="Preparing "+mode.rawValue+" "+String(done+1)+"/"+String(batchSources.count)+"…"
                        let poll=Task { @MainActor in
                            while !Task.isCancelled {
                                if let data=try? Data(contentsOf:job.appendingPathComponent("progress.json")),
                                   let update=try? JSONDecoder().decode(AIProgress.self,from:data) {jobProgress=update}
                                try? await Task.sleep(nanoseconds:250_000_000)
                            }
                        }
                        defer {poll.cancel()}
                        analyses=try await Task.detached(priority:.userInitiated) {
                            try AnalysisStore.run(project:root,job:job,source:source,mode:mode,python:python,script:script,assets:assets,apk:apk,bpm:batchTempo,key:batchKey,token:token,midiBatchID:batchID)
                        }.value
                        done+=1
                        if mode == .midi {
                            finalMix=nil;groupPreviews.removeValue(forKey:source);groupChoices.removeValue(forKey:source);needsReplacementRender.remove(source);replacementUndo=[];replacementRedo=[]
                        }
                        replacements=replacements.filter{analyses[$0.key]?.midiPath==$0.value.midi}
                        bestHistories=bestHistories.filter{analyses[$0.key]?.midiPath==$0.value.midi}
                        pendingPreview=nil
                        if token.isCancelled || cancelling {throw CancellationError()}
                    }
                    if mode == .midi{try MIDIBatchStore.clear(root);pendingMIDIBatch=nil}
                    status="Analysis complete: "+String(done)+"/"+String(batchSources.count)+". Results saved to project."
                } catch is CancellationError {status="Paused or cancelled. "+String(done)+" completed tracks preserved."}
                catch {status=String(done)+" completed tracks preserved. "+error.localizedDescription}
            }
        } catch {status=error.localizedDescription}
    }
    private func showMIDICheckpointStorage(){
        guard !busy,let p=current else{return}
        do{
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let inventory=try MIDICheckpointStorage.inventory(project:root)
            let alert=NSAlert()
            alert.messageText="MIDI checkpoint storage"
            let size=String(format:"%.2f MiB",Double(inventory.bytes)/1048576)
            alert.informativeText="Saved inference windows: "+String(inventory.count)+"\\nStorage: "+size+"\\n"+(inventory.pending ? "Resume or discard the pending conversion before cleanup." : "Only this project's orphaned inference windows can be removed. MIDI, stems, audio and models are retained.")
            alert.addButton(withTitle:"Close")
            if !inventory.pending && inventory.count>0{alert.addButton(withTitle:"Clear orphaned checkpoints")}
            guard alert.runModal() == .alertSecondButtonReturn,!busy,current?.id==p.id else{return}
            let count=try MIDICheckpointStorage.clearOrphans(project:root)
            status="Removed "+String(count)+" orphaned MIDI inference windows."
        }catch{status=error.localizedDescription}
    }
    private func exportMIDI(_ path:String,name:String) {
        do {
            guard let p=current else{return}
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let file=try AnalysisStore.midiURL(path,project:root)
            let panel=NSSavePanel();panel.nameFieldStringValue=name+".mid"
            guard panel.runModal() == .OK,let destination=panel.url else{return}
            let studioRoot=try StudioPaths.root()
            try VerifiedExport.copy(source:file,destination:destination,expectedSHA:VerifiedExport.sha256(file),protectedRoot:studioRoot,extension:"mid",validate:{
                try AnalysisStore.validateMIDI(file)
            })
            status="MIDI exported."
        } catch {status=error.localizedDescription}
    }
    private var replacementConfigured:Bool {engineConfigured && !helperPath.isEmpty && FileManager.default.isExecutableFile(atPath:helperPath)}
    private func applyReplacementState(_ state:ReplacementState){
        replacements=state.confirmed;groupPreviews=state.drafts;needsReplacementRender=state.needsRender
        replacementStateUnavailable=false
    }
    private func rememberReplacement(_ previous:ReplacementState){
        replacementUndo.append(previous)
        if replacementUndo.count>100{replacementUndo.removeFirst()}
        replacementRedo=[]
    }
    private func stageReplacement(_ record:ReplacementRecord,root:URL)throws{
        let previous=try ReplacementStore.currentState(project:root)
        let next=try ReplacementStore.stageDraft(record,project:root)
        rememberReplacement(previous);applyReplacementState(next)
        groupChoices.removeValue(forKey:record.source);finalMix=nil
    }
    private func changeReplacementHistory(undo:Bool){
        guard !busy,let p=current else{return}
        guard let saved=(undo ? replacementUndo.last:replacementRedo.last) else{return}
        do{
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let previous=try ReplacementStore.currentState(project:root)
            let next=try ReplacementStore.restoreHistory(saved,project:root)
            if undo{replacementUndo.removeLast();replacementRedo.append(previous)}
            else{replacementRedo.removeLast();replacementUndo.append(previous)}
            stopGroup();player?.stop();applyReplacementState(next);groupChoices=[:];pendingPreview=nil;finalMix=nil
            status="Selection restored. Render and confirm replacements again before final mix."
        }catch{status=error.localizedDescription}
    }
    private func renderSavedDraft(_ record:ReplacementRecord){
        startReplacement(record.source)
        replacementWork(render:true,libraryItem:LibraryPreset(font:record.font,preset:record.preset))
    }
    private func startReplacement(_ source:String) {
        stopGroup();bestMode=false;bestStem=nil;bestExhausted=false
        replacementSource=source;pendingPreview=needsReplacementRender.contains(source) ? nil:groupPreviews[source];presets=[];selectedPreset=nil;presetSearch="";libraryPresets=[];librarySelection=nil;libraryCategory="All";globalBrowser=false
        chosenFontPath=current?.lastPreset?.soundFont ?? ""
        choosingReplacement=true
    }
    private func startBest(_ source:String,name:String) {
        guard !busy,replacementConfigured else{return}
        stopGroup();bestMode=true;bestStem=name;replacementSource=source;pendingPreview=nil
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
            stopGroup();player?.stop();pendingPreview=nil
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
                    bestHistories=result.histories;pendingPreview=nil
                    bestExhausted=result.preview==nil || (result.histories[source]?.history.exhausted ?? false)
                    if let preview=result.preview {
                        try stageReplacement(preview,root:root);pendingPreview=preview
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
    private func loadGlobalPresets() {
        guard !busy,let p=current,engineConfigured else{return}
        do {
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let fontRoot=try StudioPaths.root().appendingPathComponent("SoundFonts")
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/desktop_replacement.py") else{throw StudioError.invalid("Missing replacement worker")}
            let python=URL(fileURLWithPath:pythonPath),assets=URL(fileURLWithPath:assetsPath),apk=originalAPK,banks=availableFonts
            libraryPresets=[];librarySelection=nil;globalBrowser=true;pendingPreview=nil;busy=true;cancelling=false
            Task {
                defer{busy=false;jobToken=nil;cancelling=false}
                var rows:[LibraryPreset]=[];var failures=0
                for font in banks {
                    do {
                        let job=try ReplacementStore.makeDirectory(project:root)
                        let token=JobCancellation(flag:job.appendingPathComponent("cancel"));jobToken=token
                        status="Reading "+font.lastPathComponent
                        let values=try await Task.detached(priority:.userInitiated) {
                            try ReplacementStore.catalog(project:root,job:job,font:font,fontRoot:fontRoot,assets:assets,apk:apk,python:python,script:script,token:token)
                        }.value
                        let attrs=try? font.resourceValues(forKeys:[.fileSizeKey,.contentModificationDateKey])
                        let bytes=UInt64(max(0,attrs?.fileSize ?? 0))
                        let modified=attrs?.contentModificationDate ?? .distantPast
                        rows += values.map{LibraryPreset(font:font.path,preset:$0,bytes:bytes,modified:modified)}
                    } catch is CancellationError {break}
                    catch {failures+=1}
                    if cancelling{break}
                }
                libraryPresets=rows;libraryVisible=LibraryBrowser.batchSize
                if let last=p.lastPreset {librarySelection=rows.first{$0.font==last.soundFont && $0.preset.bank==last.bank && $0.preset.program==last.program}}
                status="Loaded "+String(rows.count)+" presets; "+String(failures)+" banks unavailable."
            }
        } catch {status=error.localizedDescription}
    }
    private var filteredLibraryPresets:[LibraryPreset] {
        LibraryBrowser.filter(libraryPresets,query:presetSearch,category:libraryCategory=="All" ? nil : libraryCategory,order:libraryOrder)
    }
    private func replacementWork(render:Bool,libraryItem:LibraryPreset?=nil,autoplay:Bool=false,auditionOnly:Bool=false) {
        let bankPath=libraryItem?.font ?? chosenFontPath
        guard !busy,let p=current,let source=replacementSource,!bankPath.isEmpty,availableFonts.contains(where:{$0.path==bankPath}) else{return}
        do {
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let fontRoot=try StudioPaths.root().appendingPathComponent("SoundFonts")
            _=try SoundFontStore(root:fontRoot)
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/desktop_replacement.py") else{throw StudioError.invalid("Missing replacement worker")}
            let job=try ReplacementStore.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            let python=URL(fileURLWithPath:pythonPath),helper=URL(fileURLWithPath:helperPath),assets=URL(fileURLWithPath:assetsPath),font=URL(fileURLWithPath:bankPath),apk=originalAPK
            let preset=libraryItem?.preset ?? selectedPreset,midi=analyses[source]?.midiPath
            let last=p.lastPreset
            busy=true;jobToken=token;jobProgress=nil;cancelling=false
            stopGroup();player?.stop();pendingPreview=nil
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
                        if auditionOnly {
                            status="Audition only — replacement selection unchanged."
                            playReplacement(result)
                        }else{
                            try stageReplacement(result,root:root);pendingPreview=result
                            status="Preview ready. Confirm to use it, or keep original."
                            if autoplay{playReplacement(result)}
                        }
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
            stopGroup();player?.stop();player=next;next.play()
        } catch {status=error.localizedDescription}
    }
    private func compareReplacement(_ record:ReplacementRecord) {
        do {
            guard let p=current else{return}
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let original=try AIJob.safeFile(record.source,in:root)
            let replacement=try ReplacementStore.audioURL(record,project:root)
            let previous=player
            let usingReplacement=previous?.url?.standardizedFileURL==replacement.standardizedFileURL
            let next=try AVAudioPlayer(contentsOf:usingReplacement ? original : replacement)
            let time=previous?.currentTime ?? 0
            let playing=previous?.isPlaying ?? false
            stopGroup();previous?.stop();player=next
            next.currentTime=min(next.duration,max(0,time))
            if playing{next.play()}
            status=usingReplacement ? "A/B: Original" : "A/B: Replacement"
        }catch{status=error.localizedDescription}
    }
    private func confirmReplacement() {
        do {
            guard !busy,var p=current,let record=pendingPreview else{return}
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let previous=try ReplacementStore.currentState(project:root)
            guard previous.drafts[record.source]==record,!previous.needsRender.contains(record.source) else{throw StudioError.invalid("Render the current replacement before confirming")}
            stopGroup();_ = try ReplacementStore.confirm(record,project:root)
            rememberReplacement(previous);applyReplacementState(try ReplacementStore.currentState(project:root));finalMix=nil
            groupChoices.removeValue(forKey:record.source)
            pendingPreview=nil;choosingReplacement=false;status="Replacement confirmed."
            p.lastPreset=PresetSelection(soundFont:record.font,bank:record.preset.bank,program:record.preset.program);p.modified=Date()
            current=p;try projectStore().save(p);refresh()
        } catch {status=error.localizedDescription}
    }
    private func keepOriginal(_ source:String) {
        do {
            guard !busy,let p=current else{return}
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let previous=try ReplacementStore.currentState(project:root)
            stopGroup();_ = try ReplacementStore.keepOriginal(source,project:root)
            rememberReplacement(previous);applyReplacementState(try ReplacementStore.currentState(project:root));finalMix=nil
            groupChoices.removeValue(forKey:source)
            player?.stop();pendingPreview=nil;choosingReplacement=false;status="Original stem retained."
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
            HStack {
                Button("Browse All SoundFonts"){loadGlobalPresets()}.disabled(busy || !replacementConfigured)
                Button("Browse One Bank"){globalBrowser=false;pendingPreview=nil;player?.stop()}.disabled(busy)
            }
            if globalBrowser {
                let rows=filteredLibraryPresets
                let counts=Dictionary(grouping:libraryPresets,by:{$0.category}).mapValues{$0.count}
                HStack {
                    Picker("Instrument",selection:$libraryCategory){
                        Text("All").tag("All")
                        ForEach(LibraryBrowser.categories(libraryPresets,additional:AIJob.targets),id:\.self){category in
                            Text(InstrumentLabels.icon(category)+" "+category+" ("+String(counts[category] ?? 0)+")").tag(category)
                        }
                    }
                    Picker("Sort",selection:$libraryOrder){ForEach(LibraryOrder.allCases,id:\.self){Text($0.rawValue).tag($0)}}
                    TextField("Search all presets",text:$presetSearch)
                }.disabled(busy)
                if let last=current?.lastPreset,let item=libraryPresets.first(where:{$0.font==last.soundFont && $0.preset.bank==last.bank && $0.preset.program==last.program}) {
                    Button("Last Preset: "+item.preset.name){librarySelection=item;replacementWork(render:true,libraryItem:item,autoplay:true)}.disabled(busy)
                }
                List(selection:$librarySelection) {
                    ForEach(Array(rows.prefix(libraryVisible).enumerated()),id:\.element.id){index,item in
                        HStack {
                            Text(item.icon+" "+item.preset.name+" · "+item.category)
                            Spacer()
                            Text(URL(fileURLWithPath:item.font).lastPathComponent).font(.caption)
                            Button("Audition"){replacementWork(render:true,libraryItem:item,autoplay:true,auditionOnly:true)}.buttonStyle(.borderless)
                        }.tag(item).onAppear {
                            let shown=min(libraryVisible,rows.count)
                            if index<shown {libraryVisible=LibraryBrowser.nextVisibleCount(total:rows.count,shown:shown,lastVisible:index)}
                        }
                    }
                }.frame(minHeight:240).disabled(busy)
                .onChange(of:presetSearch){_,_ in libraryVisible=LibraryBrowser.batchSize}
                .onChange(of:libraryOrder){_,_ in libraryVisible=LibraryBrowser.batchSize}
                .onChange(of:libraryCategory){_,_ in libraryVisible=LibraryBrowser.batchSize}
                Text("Showing "+String(min(libraryVisible,rows.count))+" / "+String(rows.count)+" presets").font(.caption)
                .onChange(of:librarySelection){_,_ in if !busy{pendingPreview=nil;player?.stop()}}
            } else {
            Picker("SoundFont",selection:$chosenFontPath) {
                Text("Select a bank").tag("")
                ForEach(availableFonts,id:\.path){font in Text(font.lastPathComponent).tag(font.path)}
            }.disabled(busy)
            .onChange(of:chosenFontPath){_,_ in presets=[];selectedPreset=nil;pendingPreview=nil;player?.stop()}
            Button("Load Instrument Presets"){replacementWork(render:false)}.disabled(busy || chosenFontPath.isEmpty)
            TextField("Search presets",text:$presetSearch).disabled(busy)
            List(selection:$selectedPreset) {
                ForEach(presets.filter{presetSearch.isEmpty || $0.name.localizedCaseInsensitiveContains(presetSearch)},id:\.self){preset in
                    Text(preset.name+"  ·  Bank "+String(preset.bank)+" / "+String(preset.program)).tag(preset)
                }
            }.disabled(busy).frame(minHeight:220)
            .onChange(of:selectedPreset){_,_ in pendingPreview=nil;player?.stop()}
            }
            }
            if let player=player {StudioPlaybackTimeline(player:player).id(ObjectIdentifier(player))}
            HStack {
                if !bestMode {Button("Render Preview"){replacementWork(render:true,libraryItem:globalBrowser ? librarySelection:nil)}.disabled(busy || (globalBrowser ? librarySelection==nil:selectedPreset==nil) || !replacementConfigured)}
                if let preview=pendingPreview {
                    Button("Play Preview"){playReplacement(preview)}.disabled(busy)
                    Button("A/B Original / Replacement"){compareReplacement(preview)}.disabled(busy)
                    Button("Confirm"){confirmReplacement()}.disabled(busy)
                }
                Button("Play Original"){if let source=replacementSource{playStem(source)}}.disabled(busy)
                Button("Pause"){pausePlayback()}.disabled(busy)
            }
            if let update=jobProgress,busy {
                Text(update.stage)
                if update.total>0 {ProgressView(value:min(1,max(0,Double(update.done)/Double(update.total))));Text(String(format:"Remaining (stage): %.0f sec",max(0,update.eta_seconds))).font(.caption)} else {ProgressView();Text("Remaining time estimating…").font(.caption)}
            }
            if busy,let token=jobToken {
                Button(cancelling ? "Cancelling…" : "Cancel Processing"){token.cancel();cancelling=true}.disabled(cancelling)
            }
            Text(status).font(.caption).textSelection(.enabled)
            HStack {
                Button("Keep Original"){if let source=replacementSource{keepOriginal(source)}}.disabled(busy)
                Spacer()
                Button("Close"){player?.stop();pendingPreview=nil;choosingReplacement=false}.disabled(busy)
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
            stopGroup();player?.stop();status="Mix selection saved. Render final mix again."
        } catch {status=error.localizedDescription}
    }
    private func renderFinalMix() {
        guard !busy,let p=current else{return}
        do {
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let job=try FinalMixStore.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            busy=true;jobToken=token;jobProgress=nil;cancelling=false;stopGroup();player?.stop()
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
            stopGroup();player?.stop();player=next;next.play()
        } catch {status=error.localizedDescription}
    }
    private func exportFinalMix() {
        guard !busy,let p=current else{return}
        do {
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let panel=NSSavePanel();panel.nameFieldStringValue="Final Mix.wav"
            guard panel.runModal() == .OK,let destination=panel.url else{return}
            let studioRoot=try StudioPaths.root().resolvingSymlinksInPath()
            let target=destination.deletingLastPathComponent().resolvingSymlinksInPath().appendingPathComponent(destination.lastPathComponent)
            guard !target.path.hasPrefix(studioRoot.path+"/") else{throw StudioError.invalid("Choose a new WAV outside the private studio library")}
            let token=JobCancellation(flag:root.appendingPathComponent(".export-"+UUID().uuidString+".cancel"))
            jobToken=token;cancelling=false;jobProgress=nil
            busy=true;status="Exporting and verifying WAV…"
            Task {
                defer{busy=false;jobToken=nil;cancelling=false;jobProgress=nil}
                do {
                    try await Task.detached(priority:.userInitiated) {try FinalMixStore.export(project:root,destination:destination,cancelled:{token.isCancelled})}.value
                    status="Final WAV exported and checksum verified."
                } catch is CancellationError {status="Export cancelled. Approved mix retained; export again to retry."}
                catch {status=error.localizedDescription+" — approved mix retained; retry export to a new file."}
            }
        } catch {status=error.localizedDescription}
    }
    @ViewBuilder private var finalMixControls:some View {
        if let result=stems {
            Divider()
            Text("Final Audio Mix").font(.title2.bold())
            Text("Confirm every replacement or keep original before final mix. Listening is optional.").font(.caption)
            HStack{
                Button("Undo selection"){changeReplacementHistory(undo:true)}.disabled(busy || replacementUndo.isEmpty)
                Button("Redo selection"){changeReplacementHistory(undo:false)}.disabled(busy || replacementRedo.isEmpty)
            }
            if !groupPreviews.isEmpty || replacementStateUnavailable {Text("Resolve all unconfirmed replacements before rendering or exporting.").foregroundStyle(.orange).font(.caption)}
            HStack {
                Button("Include All"){setMixExcluded([])}
                Button("Exclude All"){setMixExcluded(Set(result.active.values))}
                Spacer()
                Text(String(result.active.values.filter{!mixExcluded.contains($0)}.count)+" tracks included").font(.caption)
            }
            Button("Render Final Mix"){renderFinalMix()}.disabled(busy || replacementStateUnavailable || !groupPreviews.isEmpty || result.active.values.allSatisfy{mixExcluded.contains($0)})
            if let mix=finalMix {
                Text(String(format:"%.1f seconds · stereo PCM16 · 44.1 kHz · peak scale %.3f",Double(mix.frames)/44100,mix.scale)).font(.caption)
                HStack {
                    Button("Play Final Mix"){playFinalMix()}
                    Button("Pause"){pausePlayback()}
                    Button("Export / Retry Final WAV…"){exportFinalMix()}.disabled(busy || replacementStateUnavailable || !groupPreviews.isEmpty)
                }
            } else {Text("Render after changing tracks or confirmed replacements.").font(.caption).foregroundStyle(.secondary)}
        }
    }
    private func stopGroup() {
        groupPreparationToken?.cancel()
        if let directory=groupDirectory {
            player?.stop();player=nil
            try? FileManager.default.removeItem(at:directory)
        }
        groupDirectory=nil;groupPlaying=false
    }
    private func pausePlayback() {
        player?.pause()
        if groupDirectory != nil {groupPlaying=false}
    }
    private func resumePlayback() {
        if player?.play()==true {
            if groupDirectory != nil {groupPlaying=true}
        } else if groupDirectory != nil {
            stopGroup();status="Cannot resume group audio."
        }
    }
    private func playGroup(originalOnly:Bool=false) {
        let selected=originalOnly ? originalGroupSelected:groupSelected
        guard !busy,let p=current,!selected.isEmpty else{return}
        do {
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let inputs:[URL]
            if originalOnly {
                guard let active=try AIJob.load(project:root),selected.isSubset(of:Set(active.active.values)) else{throw StudioError.invalid("Select current original stems")}
                inputs=try selected.sorted().map{try AIJob.safeFile($0,in:root)}
            } else {
                inputs=try MIDIGroupPlayback.inputs(project:root,selected:selected,previews:groupPreviews,choices:groupChoices)
            }
            stopGroup();player?.stop()
            let dir=FileManager.default.temporaryDirectory.appendingPathComponent("msp-midi-group-"+UUID().uuidString)
            try FileManager.default.createDirectory(at:dir,withIntermediateDirectories:false)
            let out=dir.appendingPathComponent("group.wav")
            let token=JobCancellation(flag:dir.appendingPathComponent("cancel"))
            busy=true;jobToken=token;groupPreparationToken=token;jobProgress=nil;cancelling=false;status="Preparing synchronized MIDI group…"
            Task {
                let poll=Task { @MainActor in
                    while !Task.isCancelled {
                        if let data=try? Data(contentsOf:dir.appendingPathComponent("progress.json")),
                           let update=try? JSONDecoder().decode(AIProgress.self,from:data){jobProgress=update}
                        try? await Task.sleep(nanoseconds:250_000_000)
                    }
                }
                defer{poll.cancel();busy=false;jobToken=nil;groupPreparationToken=nil;jobProgress=nil;cancelling=false}
                do {
                    _=try await Task.detached(priority:.userInitiated) {
                        let start=ProcessInfo.processInfo.systemUptime
                        var last=0.0
                        return try PCMFinalMixer.render(inputs:inputs,output:out,cancelled:{token.isCancelled}){done,total in
                            let now=ProcessInfo.processInfo.systemUptime
                            if now-last<0.25 && done<total{return}
                            last=now
                            let eta=(now-start)*Double(max(0,total-done))/Double(max(1,done))
                            let progress:[String:Any]=["stage":"Preparing group audio","done":done,"total":total,"eta_seconds":eta]
                            if let data=try? JSONSerialization.data(withJSONObject:progress){try? data.write(to:dir.appendingPathComponent("progress.json"),options:.atomic)}
                        }
                    }.value
                    if token.isCancelled {throw CancellationError()}
                    let next=try AVAudioPlayer(contentsOf:out)
                    guard next.prepareToPlay(),next.play() else{throw StudioError.invalid("Cannot play group audio")}
                    player=next;groupDirectory=dir;groupPlaying=true
                    status="Playing "+String(inputs.count)+(originalOnly ? " selected original tracks.":" selected MIDI tracks.")
                } catch {
                    try? FileManager.default.removeItem(at:dir)
                    status=error is CancellationError ? "Group playback cancelled.":error.localizedDescription
                }
            }
        } catch {status=error.localizedDescription}
    }
    private func groupChoice(_ path:String)->GroupAudioChoice {
        GroupChoicePolicy.resolve(explicit:groupChoices[path],hasPreview:groupPreviews[path] != nil,hasConfirmed:replacements[path] != nil)
    }
    @ViewBuilder private var groupControls:some View {
        let available=Set(analyses.compactMap{entry in entry.value.midiPath == nil ? nil:entry.key})
        Button("MIDI Checkpoint Storage",action:showMIDICheckpointStorage).disabled(busy || current==nil)
        if let saved=pendingMIDIBatch {
            HStack {
                Button("Resume Saved MIDI Conversion"){analyzeSources(saved.sources,mode:.midi,resume:true)}.disabled(busy || !analysisConfigured)
                Button("Discard Saved Batch"){if let p=current,let root=try? projectStore().audioURL(p).deletingLastPathComponent(){do{try MIDIBatchStore.clear(root);pendingMIDIBatch=nil}catch{status=error.localizedDescription}}}
            }
        }
        HStack {
            Button("Convert Selected Stems to MIDI"){analyzeSources(midiSelected.sorted(),mode:.midi)}
                .disabled(!analysisConfigured || midiSelected.isEmpty)
            Spacer()
            Text(String(midiSelected.count)+" stems selected").font(.caption)
        }
        HStack {
            Button("Select All MIDI Group"){stopGroup();groupSelected=available}.disabled(available.isEmpty)
            Button("Clear Group"){stopGroup();groupSelected=[]}.disabled(groupSelected.isEmpty)
            Button("Play Group"){playGroup()}.disabled(groupSelected.isEmpty)
            Button("Pause Group"){pausePlayback()}.disabled(groupDirectory==nil || !groupPlaying)
            Button("Resume Group"){resumePlayback()}.disabled(groupDirectory==nil || groupPlaying)
            Button("Stop Group"){stopGroup()}.disabled(groupDirectory==nil)
            Text(String(groupSelected.count)+" grouped").font(.caption)
        }
        Text("Group playback uses aligned original audio or rendered MIDI replacements. Preview choices never change confirmed audio or final mix.").font(.caption).foregroundStyle(.secondary)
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
                Toggle("Original Group",isOn:Binding(get:{originalGroupSelected.contains(path)},set:{on in stopGroup();if on{originalGroupSelected.insert(path)}else{originalGroupSelected.remove(path)}})).toggleStyle(.checkbox)
                Toggle("MIDI",isOn:Binding(get:{midiSelected.contains(path)},set:{on in if on{midiSelected.insert(path)}else{midiSelected.remove(path)}})).toggleStyle(.checkbox)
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
                    }.font(.caption)
                    HStack {
                        Picker("Group audio",selection:Binding(get:{groupChoice(path)},set:{choice in stopGroup();groupChoices[path]=choice})) {
                            Text("Original Confirmed").tag(GroupAudioChoice.original)
                            if replacements[path] != nil {Text("Replaced Confirmed").tag(GroupAudioChoice.confirmed)}
                            if groupPreviews[path] != nil {Text("Replaced Not Confirmed").tag(GroupAudioChoice.preview)}
                        }.pickerStyle(.menu)
                        if let preview=groupPreviews[path] {Text("Preview: "+preview.preset.name).font(.caption)}
                        Spacer()
                        Toggle("Group",isOn:Binding(get:{groupSelected.contains(path)},set:{on in stopGroup();if on{groupSelected.insert(path)}else{groupSelected.remove(path)}})).toggleStyle(.checkbox)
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
            if let draft=groupPreviews[path] {
                HStack{
                    Text("Not confirmed: "+draft.preset.name)
                    Button("Play Preview"){playReplacement(draft)}.disabled(draft.audio.isEmpty)
                    Button("A/B"){compareReplacement(draft)}.disabled(draft.audio.isEmpty)
                    if needsReplacementRender.contains(path) {
                        Button("Render Again"){renderSavedDraft(draft)}.disabled(busy || !replacementConfigured)
                    }else{
                        Button("Confirm"){replacementSource=path;pendingPreview=draft;confirmReplacement()}.disabled(busy)
                    }
                    Button("Keep Original"){keepOriginal(path)}.disabled(busy)
                }.font(.caption)
            }
            if let r=replacements[path] {
                HStack {Text("Confirmed: "+r.preset.name);Button("Play Replacement"){playReplacement(r)};Button("A/B"){compareReplacement(r)};Button("Keep Original"){keepOriginal(path)}}.font(.caption)
            }
            Divider()
        }
    }
    private func resetRefinement(_ parent:String) {
        guard !busy,let p=current else{return}
        guard pendingMIDIBatch==nil else{status="Resume or discard saved MIDI batch before resetting.";return}
        stopGroup();player?.stop()
        do {
            let root=try projectStore().audioURL(p).deletingLastPathComponent()
            let result=try AIJob.resetRefinement(project:root,parent:parent)
            let valid=Set(result.active.values)
            replacementUndo=[];replacementRedo=[];needsReplacementRender.formIntersection(valid)
            stems=result;analyses=analyses.filter{valid.contains($0.key)}
            replacements=replacements.filter{valid.contains($0.key)}
            bestHistories=bestHistories.filter{valid.contains($0.key)}
            groupPreviews=groupPreviews.filter{valid.contains($0.key)}
            groupChoices=groupChoices.filter{valid.contains($0.key)}
            originalGroupSelected.formIntersection(valid);groupSelected.formIntersection(valid);midiSelected.formIntersection(valid)
            mixExcluded.formIntersection(valid);finalMix=nil;pendingPreview=nil
            status=parent.capitalized+" separation reset; original restored, other tracks retained."
        } catch {status=error.localizedDescription}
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
            Text("Inspect Audio detects tempo and key offline; you can override the estimates for MIDI.").font(.caption)
            if !analysisConfigured {Text("Choose the original release APK in AI Engines to enable MIDI and identification.").foregroundStyle(.secondary)}
            HStack {
                Button("Select All Original Stems"){stopGroup();originalGroupSelected=Set(result.active.values)}
                Button("Clear Original Group"){stopGroup();originalGroupSelected=[]}.disabled(originalGroupSelected.isEmpty)
                Button("Play Original Group"){playGroup(originalOnly:true)}.disabled(originalGroupSelected.isEmpty)
                Text(String(originalGroupSelected.count)+" selected")
            }
            groupControls
            ForEach(result.active.keys.sorted(),id:\.self) {name in
                if let path=result.active[name] {analysisRow(name:name,path:path)}
            }
            DisclosureGroup("Preserved original six stems") {
                ForEach(result.base.keys.sorted(),id:\.self) {name in
                    Button("Play "+name) {if let path=result.base[name] {playStem(path)}}
                }
            }
            HStack {
                Button("Undo / Reset Other Separation"){resetParent="other";confirmResetParent=true}
                    .disabled(busy || !RefinementOwnership.refined("other",active:result.active))
                Button("Undo / Reset Drums Separation"){resetParent="drums";confirmResetParent=true}
                    .disabled(busy || !RefinementOwnership.refined("drums",active:result.active))
            }
            Text("Optional separation stages").font(.headline)
            let otherComplete=RefinementOwnership.refined("other",active:result.active)
            let drumsComplete=RefinementOwnership.refined("drums",active:result.active)
            let otherTargets=effectiveTargets.intersection(DetectedInstrumentPolicy.otherTargets)
            HStack {
                Button(otherComplete ? "Other Separation Completed" : "Continue to Other Separation (Optional)"){startAI(refinement:true,stage:.other)}
                    .disabled(busy || otherComplete || !engineConfigured || !originalAPKAvailable || otherTargets.isEmpty || StudioWorkflow.refinementProblem(otherTargets,drumsep:false) != nil)
                Button(drumsComplete ? "Drums Separation Completed" : "Continue to Drums Separation (Optional)"){startAI(refinement:true,stage:.drums)}
                    .disabled(busy || drumsComplete || !engineConfigured)
            }
            Text("MDX23C five-stem Drums and Other separation are independent. Reset a completed stage before running it again.").font(.caption)
            Text("Effective specialist targets: "+effectiveTargets.sorted().joined(separator:", ")).font(.caption)
            Toggle("MDX23C 5-Stem (Kick, Snare, Toms, Hi-Hat, Cymbals combined Ride/Crash)",isOn:$drumsep)
            DisclosureGroup("Choose specialist models ("+String(chosenTargets.count)+")") {
                TextField("Search instruments or groups",text:$targetSearch)
                Button("Clear selection"){chosenTargets=[];detectedLabels=[];drumsep=false}
                LazyVGrid(columns:[GridItem(.adaptive(minimum:170))],alignment:.leading) {
                    ForEach(AIJob.targets.filter{targetSearch.isEmpty || $0.localizedCaseInsensitiveContains(targetSearch)},id:\.self) {target in
                        Toggle(target,isOn:Binding(get:{chosenTargets.contains(target)},set:{on in
                            if on {chosenTargets.insert(target)} else {chosenTargets.remove(target)}
                        }))
                    }
                }
            }
            if let problem=specialistProblem {Text(problem).font(.caption).foregroundStyle(.orange)}
            Button("Advanced Mac Refinement") {startAI(refinement:true)}
                .disabled(!engineConfigured || (effectiveTargets.isEmpty && !drumsep) || specialistProblem != nil || (!effectiveTargets.isEmpty && !originalAPKAvailable) || (try? SeparationStagePolicy.request(.advanced,active:result.active,selected:effectiveTargets,drumSelected:drumsep,pendingMIDI:pendingMIDIBatch != nil)) == nil)
            Text("Refinement replaces the active list only on success; original stems remain. Wind is parity-tested; other specialist models still need runtime testing.").font(.caption).foregroundStyle(.secondary)
        }
        finalMixControls
    }
    private var bundledMDX:URL? {
        let url=Bundle.main.resourceURL?.appendingPathComponent("OfflineBundle/VerifiedAssets/models/"+MDXModelStore.filename)
        if let url=url,FileManager.default.isReadableFile(atPath:url.path){return url}
        return nil
    }
    private func manageMDX(_ action:String) {
        guard !busy else{return}
        let source:URL
        if action=="restore" {
            guard let bundled=bundledMDX else{status="Verified bundled MDX23C unavailable in this build.";return}
            source=bundled
        }else if action=="verify" {
            source=mdxModelPath.isEmpty ? URL(fileURLWithPath:assetsPath).appendingPathComponent("models/"+MDXModelStore.filename):URL(fileURLWithPath:mdxModelPath)
        }else{
            guard let chosen=pick("Choose verified MDX23C FP32 ONNX model").first else{return}
            source=chosen
        }
        var folder:URL?
        if action=="copy" {
            let panel=NSOpenPanel();panel.canChooseDirectories=true;panel.canChooseFiles=false
            guard panel.runModal() == .OK,let chosen=panel.url else{return}
            folder=chosen
        }else if action=="restore" {
            do{folder=try StudioPaths.root().appendingPathComponent("Models")}catch{status=error.localizedDescription;return}
        }
        let dest=folder
        busy=true;status="Verifying MDX23C model…"
        Task {
            defer{busy=false}
            do {
                let verified=try await Task.detached(priority:.userInitiated) {
                    if let folder=dest{return try MDXModelStore.restore(source:source,folder:folder)}
                    try MDXModelStore.verify(source);return source
                }.value
                if action != "verify"{mdxModelPath=verified.path}
                status="MDX23C FP32 verified: "+verified.path
            }catch{status=error.localizedDescription}
        }
    }
    private func manageSpecialists(importLocal:Bool,downloadDrive:Bool = false){
        guard !busy,engineConfigured,originalAPKAvailable else{return}
        do{
            var source:URL?
            var oauthClient:URL?
            if downloadDrive{
                let panel=NSOpenPanel();panel.message="Choose your Google Desktop OAuth client JSON";panel.canChooseDirectories=false;panel.canChooseFiles=true
                guard panel.runModal() == .OK,let selected=panel.url else{return}
                oauthClient=selected
            }
            if importLocal{
                let panel=NSOpenPanel();panel.canChooseDirectories=true;panel.canChooseFiles=false
                panel.message="Choose a folder containing specialist target subfolders"
                guard panel.runModal() == .OK,let selected=panel.url else{return}
                source=selected
            }
            guard let script=Bundle.main.resourceURL?.appendingPathComponent(downloadDrive ? "Engine/specialist_drive.py":"Engine/specialist_install.py") else{throw StudioError.invalid("Missing verified specialist installer")}
            let job=FileManager.default.temporaryDirectory.appendingPathComponent("msp-specialists-"+UUID().uuidString)
            try FileManager.default.createDirectory(at:job,withIntermediateDirectories:false)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            let python=URL(fileURLWithPath:pythonPath),assets=URL(fileURLWithPath:assetsPath),apk=URL(fileURLWithPath:originalAPK),selectedSource=source,selectedOAuth=oauthClient
            let targets=downloadDrive && !chosenTargets.isEmpty ? chosenTargets.sorted():AIJob.targets
            busy=true;jobToken=token;cancelling=false;jobProgress=nil;specialistRows=[]
            status="Checking specialist catalog and model files…"
            Task{
                let poll=Task{@MainActor in
                    while !Task.isCancelled{
                        if let data=try? Data(contentsOf:job.appendingPathComponent("progress.json")),let update=try? JSONDecoder().decode(AIProgress.self,from:data){jobProgress=update}
                        try? await Task.sleep(nanoseconds:250_000_000)
                    }
                }
                defer{poll.cancel();try? FileManager.default.removeItem(at:job);busy=false;jobToken=nil;jobProgress=nil;cancelling=false}
                do{
                    let rows=try await Task.detached(priority:.userInitiated){
                        try SpecialistModelManager.run(python:python,script:script,assets:assets,apk:apk,source:selectedSource,oauthClient:selectedOAuth,targets:targets,job:job,token:token)
                    }.value
                    specialistRows=rows
                    status="Verified specialist models: "+String(rows.filter{$0.status=="verified"}.count)+"/"+String(rows.count)+". Missing or rejected models are not approved."
                }catch is CancellationError{status="Model check cancelled. Previously verified installations retained."}
                catch{status=error.localizedDescription}
            }
        }catch{status=error.localizedDescription}
    }
    @ViewBuilder private var specialistManagerControls:some View{
        Text("53 audited specialist models").font(.headline)
        HStack{
            Button("Verify installed specialists"){manageSpecialists(importLocal:false)}
            Button("Import verified local model pairs"){manageSpecialists(importLocal:true)}
            Button("Authorize / Resume Drive downloads"){manageSpecialists(importLocal:false,downloadDrive:true)}
        }.disabled(busy || !engineConfigured || !originalAPKAvailable)
        Text("Drive downloads use read-only browser consent and your local Desktop OAuth client JSON. Select specialist targets in Studio, or leave empty for all 53. Partial downloads resume after reauthorization.").font(.caption)
        if !specialistRows.isEmpty{
            Text(String(specialistRows.filter{$0.status=="verified"}.count)+"/"+String(specialistRows.count)+" checksum verified").font(.caption)
            DisclosureGroup("Model status"){
                ForEach(specialistRows){row in
                    Text(row.target+" — "+row.status+" · "+row.detail).font(.caption)
                }
            }
        }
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
        Text("MDX23C five-stem FP32 · 437.70 MB · checksum required").font(.headline)
        Text(mdxModelPath.isEmpty ? "Using configured assets/models/"+MDXModelStore.filename:mdxModelPath).textSelection(.enabled).font(.caption)
        HStack {
            Button("Restore Bundled MDX23C"){manageMDX("restore")}.disabled(bundledMDX==nil)
            Button("Choose Verified Model"){manageMDX("choose")}
            Button("Copy Model to Storage"){manageMDX("copy")}
            Button("Verify Model"){manageMDX("verify")}
            Button("Use Default Assets"){mdxModelPath=""}
        }
        specialistManagerControls
        Text("Expected folders: models/sw, models/"+MDXModelStore.filename+", specialists/<target>/model-manifest.json and <target>-production.onnx. No fallback to the older drum model.")
        Button("Choose native FluidSynth helper"){if let u=pick("Choose compiled studio-synth executable").first{helperPath=u.path}}
        TextField("Full path to studio-synth",text:$helperPath).textFieldStyle(.roundedBorder)
        Text("The development helper needs native Homebrew FluidSynth installed. See bundled Engine README.").font(.caption)
        Picker("Separation CPU profile",selection:$cpuProfile) {
            Text("Verified baseline").tag("baseline")
            Text("Memory-bounded tuning (experimental)").tag("tuned")
        }.disabled(busy)
        Text("Tuned profile uses bounded FFT batches and RAM-based thread limits for SW and specialist separation. Real-model parity and physical M4 speed are pending. MDX23C uses verified FP32 CPU; Core ML remains experimental.").font(.caption).foregroundStyle(.secondary)
    }

    private func exportPortableProject(){
        guard !busy,var p=current else{return}
        do{
            p.editingState=editingSnapshot();p.modified=Date();try projectStore().save(p);current=p
            let panel=NSSavePanel();panel.nameFieldStringValue=p.name+".msproject"
            guard panel.runModal() == .OK,let destination=panel.url else{return}
            let studio=try StudioPaths.root().resolvingSymlinksInPath()
            guard !destination.resolvingSymlinksInPath().path.hasPrefix(studio.path+"/") else{throw StudioError.invalid("Choose a destination outside Music Studio private storage")}
            let source=try projectStore().audioURL(p),banks=availableFonts,saved=p
            let work=FileManager.default.temporaryDirectory.appendingPathComponent("portable-export-"+UUID().uuidString)
            try FileManager.default.createDirectory(at:work,withIntermediateDirectories:false)
            let token=JobCancellation(flag:work.appendingPathComponent("cancel"))
            busy=true;jobToken=token;cancelling=false;status="Preparing portable project…"
            Task{
                defer{try? FileManager.default.removeItem(at:work);busy=false;jobToken=nil;cancelling=false;jobProgress=nil}
                do{
                    try await Task.detached(priority:.userInitiated){
                        let snapshot=work.appendingPathComponent("snapshot")
                        _=try MacLegacyMigration.snapshot(project:saved,source:source,destination:snapshot,allowedFonts:banks,cancelled:{token.isCancelled})
                        try PortableProjectArchive.write(directory:snapshot,destination:destination,cancelled:{token.isCancelled})
                    }.value
                    status="Portable project exported."
                }catch is CancellationError{status="Export cancelled."}catch{status=error.localizedDescription}
            }
        }catch{status=error.localizedDescription}
    }
    private func importPortableProject(){
        guard !busy,let source=pick("Choose a Music Studio .msproject archive").first else{return}
        do{
            let work=FileManager.default.temporaryDirectory.appendingPathComponent("portable-import-"+UUID().uuidString)
            try FileManager.default.createDirectory(at:work,withIntermediateDirectories:false)
            let token=JobCancellation(flag:work.appendingPathComponent("cancel"))
            let studio=try StudioPaths.root(),banks=availableFonts
            busy=true;jobToken=token;cancelling=false;status="Verifying portable project…"
            Task{
                defer{try? FileManager.default.removeItem(at:work);busy=false;jobToken=nil;cancelling=false;jobProgress=nil}
                do{
                    let p=try await Task.detached(priority:.userInitiated){
                        let snapshot=work.appendingPathComponent("snapshot")
                        try PortableProjectArchive.read(source:source,destination:snapshot,cancelled:{token.isCancelled})
                        let store=try ProjectStore(root:studio.appendingPathComponent("Projects"))
                        var known=[String:URL]()
                        return try store.importPortable(snapshot:snapshot,resolveFont:{digest,_,_,_ in
                            if let font=known[digest]{return font}
                            for font in banks{
                                if try VerifiedExport.sha256(font,cancelled:{token.isCancelled})==digest{known[digest]=font;return font}
                            }
                            throw StudioError.invalid("Install the exact SoundFont before importing: "+digest)
                        },cancelled:{token.isCancelled})
                    }.value
                    refresh();load(p);status="Imported project: "+p.name+". Unrendered replacement choices must be rendered before confirmation."
                }catch is CancellationError{status="Import cancelled."}catch{status=error.localizedDescription}
            }
        }catch{status=error.localizedDescription}
    }

    @AppStorage("projectGooglePreferredEmail") private var projectGoogleEmail=""
    @State private var projectGoogle:ProjectGoogleSession?
    private func connectProjectGoogle(){
        guard !busy else{return}
        let email=projectGoogleEmail.trimmingCharacters(in:.whitespacesAndNewlines)
        guard email.contains("@"),!email.isEmpty,!email.contains(where:{$0.isWhitespace}) else{status="Enter your intended Project Google email.";return}
        guard !pythonPath.isEmpty,FileManager.default.isExecutableFile(atPath:pythonPath) else{status="Choose the Python runtime in AI Engines first.";return}
        guard let client=pick("Choose your Google Desktop OAuth client JSON for Project Sync").first else{return}
        do{
            let work=FileManager.default.temporaryDirectory.appendingPathComponent("project-login-"+UUID().uuidString)
            try FileManager.default.createDirectory(at:work,withIntermediateDirectories:false)
            let flag=work.appendingPathComponent("cancel"),token=JobCancellation(flag:flag)
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/project_google_login.py") else{try? FileManager.default.removeItem(at:work);throw StudioError.invalid("Missing project login worker")}
            let python=URL(fileURLWithPath:pythonPath)
            busy=true;jobToken=token;cancelling=false;projectGoogle=nil;status="Choose the intended Google account in your browser…"
            Task{
                defer{try? FileManager.default.removeItem(at:work);busy=false;jobToken=nil;cancelling=false;jobProgress=nil}
                do{
                    let session=try await Task.detached(priority:.userInitiated){
                        try ProjectGoogleSession.authorize(python:python,script:script,client:client,expected:email,cancelFlag:flag)
                    }.value
                    if token.isCancelled{throw CancellationError()}
                    projectGoogle=session;projectGoogleEmail=session.email
                    status="Project Google account connected: "+session.email+". Project sync is not enabled yet."
                }catch is CancellationError{status="Project Google authorization cancelled."}
                catch{projectGoogle=nil;status=error.localizedDescription}
            }
        }catch{status=error.localizedDescription}
    }
    @State private var cloudCatalog:[ProjectDriveStorage.CatalogEntry]=[]
    @State private var cloudCatalogSubject:String?
    @State private var cloudRestorePicker=false
    private func cloudBackupProject(){
        guard !busy,let session=projectGoogle,session.active,let selected=current else{status="Connect the project account and open a project first.";return}
        let alert=NSAlert();alert.messageText="Back up to private Google Drive?"
        alert.informativeText=selected.name+"\nAccount: "+session.email+"\nAudio, stems, MIDI and referenced SoundFont assets will be uploaded. The project becomes bound to this account. Existing cloud revisions are not overwritten."
        alert.addButton(withTitle:"Back Up");alert.addButton(withTitle:"Cancel")
        guard alert.runModal() == .alertFirstButtonReturn else{return}
        do{
            var p=selected;p.editingState=editingSnapshot();p.modified=Date()
            let store=try projectStore();try store.save(p);current=p
            let source=try store.audioURL(p),saved=p,banks=availableFonts,python=URL(fileURLWithPath:pythonPath)
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/project_drive_storage.py") else{throw StudioError.invalid("Missing Drive storage worker")}
            let work=FileManager.default.temporaryDirectory.appendingPathComponent("cloud-backup-"+UUID().uuidString)
            try FileManager.default.createDirectory(at:work,withIntermediateDirectories:false)
            let flag=work.appendingPathComponent("cancel"),token=JobCancellation(flag:flag)
            busy=true;jobToken=token;cancelling=false;status="Preparing private cloud backup…"
            Task{
                defer{try? FileManager.default.removeItem(at:work);busy=false;jobToken=nil;cancelling=false;jobProgress=nil}
                do{
                    let revision=try await Task.detached(priority:.userInitiated){
                        _=try ProjectDriveStorage.quota(session:session,python:python,script:script,cancelFlag:flag)
                        try ProjectCloudOwner.bind(directory:source.deletingLastPathComponent(),subject:session.subject)
                        let snapshot=work.appendingPathComponent("snapshot")
                        _=try MacLegacyMigration.snapshot(project:saved,source:source,destination:snapshot,allowedFonts:banks,cancelled:{token.isCancelled})
                        return try ProjectDriveStorage.publish(snapshot:snapshot,session:session,python:python,script:script,cancelFlag:flag)
                    }.value
                    status="Cloud backup complete. Revision "+String(revision.revisionId.prefix(8))+"."
                }catch is CancellationError{status="Backup cancelled. Local project preserved."}
                catch{status=error.localizedDescription}
            }
        }catch{status=error.localizedDescription}
    }
    private func showCloudRestore(){
        guard !busy,let session=projectGoogle,session.active else{status="Connect the project Google account first.";return}
        do{
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/project_drive_storage.py") else{throw StudioError.invalid("Missing Drive storage worker")}
            let python=URL(fileURLWithPath:pythonPath),work=FileManager.default.temporaryDirectory.appendingPathComponent("cloud-list-"+UUID().uuidString)
            try FileManager.default.createDirectory(at:work,withIntermediateDirectories:false)
            let flag=work.appendingPathComponent("cancel"),token=JobCancellation(flag:flag)
            busy=true;jobToken=token;cancelling=false;cloudCatalog=[];cloudCatalogSubject=nil;status="Loading cloud revisions…"
            Task{
                defer{try? FileManager.default.removeItem(at:work);busy=false;jobToken=nil;cancelling=false}
                do{
                    let rows=try await Task.detached(priority:.userInitiated){try ProjectDriveStorage.catalog(session:session,python:python,script:script,cancelFlag:flag)}.value
                    guard projectGoogle?.subject==session.subject,projectGoogle?.active==true else{return}
                    cloudCatalog=rows;cloudCatalogSubject=session.subject
                    if rows.isEmpty{status="No project backups in this Google account."}
                    else{cloudRestorePicker=true;status="Choose a cloud revision."}
                }catch{status=error.localizedDescription}
            }
        }catch{status=error.localizedDescription}
    }
    private func restoreCloudRevision(_ row:ProjectDriveStorage.CatalogEntry){
        guard !busy,let session=projectGoogle,session.active,cloudCatalogSubject==session.subject else{status="Reconnect and reload the cloud catalog.";return}
        cloudRestorePicker=false
        do{
            guard !projects.contains(where:{$0.id.uuidString.lowercased()==row.projectId}) else{throw StudioError.invalid("Project already exists locally. Restore will not overwrite it.")}
            let alert=NSAlert();alert.messageText="Restore "+row.name+"?"
            alert.informativeText="Account: "+session.email+"\nCreates a new local project. Install the exact required SoundFonts first."
            alert.addButton(withTitle:"Restore");alert.addButton(withTitle:"Cancel")
            guard alert.runModal() == .alertFirstButtonReturn else{return}
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/project_drive_storage.py") else{throw StudioError.invalid("Missing Drive storage worker")}
            let python=URL(fileURLWithPath:pythonPath),studio=try StudioPaths.root(),banks=availableFonts
            let work=FileManager.default.temporaryDirectory.appendingPathComponent("cloud-restore-"+UUID().uuidString)
            try FileManager.default.createDirectory(at:work,withIntermediateDirectories:false)
            let flag=work.appendingPathComponent("cancel"),token=JobCancellation(flag:flag)
            busy=true;jobToken=token;cancelling=false;status="Restoring private cloud project…"
            Task{
                defer{try? FileManager.default.removeItem(at:work);busy=false;jobToken=nil;cancelling=false;jobProgress=nil}
                do{
                    let p=try await Task.detached(priority:.userInitiated){
                        let snapshot=work.appendingPathComponent("snapshot")
                        _=try ProjectDriveStorage.download(project:row.projectId,revision:row.revisionId,snapshot:snapshot,session:session,python:python,script:script,cancelFlag:flag)
                        let store=try ProjectStore(root:studio.appendingPathComponent("Projects"))
                        var known=[String:URL]()
                        return try store.importPortable(snapshot:snapshot,resolveFont:{digest,_,_,_ in
                            if let font=known[digest]{return font}
                            for font in banks{if try VerifiedExport.sha256(font,cancelled:{token.isCancelled})==digest{known[digest]=font;return font}}
                            throw StudioError.invalid("Install the exact SoundFont before restoring: "+digest)
                        },cloudOwner:session.subject,cancelled:{token.isCancelled})
                    }.value
                    refresh();load(p);status="Cloud project restored: "+p.name
                }catch is CancellationError{status="Restore cancelled."}
                catch{status=error.localizedDescription}
            }
        }catch{status=error.localizedDescription}
    }
    @ViewBuilder private var cloudRevisionPicker:some View{
        VStack(alignment:.leading){
            Text("Restore a private Drive revision").font(.headline)
            Text(projectGoogle?.email ?? "").font(.caption)
            ScrollView{
                ForEach(cloudCatalog){row in
                    Button{
                        restoreCloudRevision(row)
                    }label:{
                        VStack(alignment:.leading){
                            Text(row.name)
                            Text(Date(timeIntervalSince1970:Double(row.modifiedMs)/1000).formatted()+" · "+String(row.revisionId.prefix(8))).font(.caption)
                        }
                    }.disabled(busy || projects.contains(where:{$0.id.uuidString.lowercased()==row.projectId}))
                }
            }.frame(minHeight:180,maxHeight:360)
            Text("Existing local project IDs cannot be overwritten.").font(.caption)
            Button("Close"){cloudRestorePicker=false}
        }.padding().frame(minWidth:400)
    }

    private func checkProjectDriveQuota(){
        guard !busy,let session=projectGoogle,session.active else{status="Connect the project Google account first.";return}
        do{
            let work=FileManager.default.temporaryDirectory.appendingPathComponent("project-quota-"+UUID().uuidString)
            try FileManager.default.createDirectory(at:work,withIntermediateDirectories:false)
            let flag=work.appendingPathComponent("cancel"),token=JobCancellation(flag:flag)
            guard let script=Bundle.main.resourceURL?.appendingPathComponent("Engine/project_drive_storage.py") else{try? FileManager.default.removeItem(at:work);throw StudioError.invalid("Missing Drive storage worker")}
            let python=URL(fileURLWithPath:pythonPath)
            busy=true;jobToken=token;cancelling=false;status="Checking Google Drive storage…"
            Task{
                defer{try? FileManager.default.removeItem(at:work);busy=false;jobToken=nil;cancelling=false}
                do{
                    let quota=try await Task.detached(priority:.userInitiated){try ProjectDriveStorage.quota(session:session,python:python,script:script,cancelFlag:flag)}.value
                    let used=String(format:"%.2f GiB",Double(quota.usage)/1073741824)
                    let available=quota.limit.map{String(format:"%.2f GiB available",Double(max(0,$0-quota.usage))/1073741824)} ?? "Storage limit not reported"
                    status="Google Drive: "+used+" used across services; "+available
                }catch{status=error.localizedDescription}
            }
        }catch{status=error.localizedDescription}
    }
    @ViewBuilder private var projectGoogleControls:some View{
        DisclosureGroup("Project Google Account"){
            Text("Use the same dedicated account on Android and Mac. Separate from AI model downloads; only explicit Cloud Backup uploads projects.").font(.caption)
            TextField("Project Google email",text:$projectGoogleEmail).textFieldStyle(.roundedBorder).disabled(busy)
                .onChange(of:projectGoogleEmail){_,value in
                    if let s=projectGoogle,s.email.caseInsensitiveCompare(value) != .orderedSame{projectGoogle=nil}
                }
            HStack{
                Button("Choose Google Account…",action:connectProjectGoogle).disabled(busy)
                Button("Sign Out"){projectGoogle=nil;cloudCatalog=[];cloudCatalogSubject=nil;status="Project Google account signed out locally."}.disabled(busy || projectGoogle==nil)
                Button("Check Drive Storage",action:checkProjectDriveQuota).disabled(busy || projectGoogle?.active != true)
            }
            HStack{
                Button("Cloud Backup…",action:cloudBackupProject).disabled(busy || current==nil || projectGoogle?.active != true)
                Button("Cloud Restore…",action:showCloudRestore).disabled(busy || projectGoogle?.active != true)
            }
            Text(projectGoogle?.active==true ? "Connected: "+(projectGoogle?.email ?? ""):"Not connected / session expired").font(.caption)
        }
    }

    @ViewBuilder private var studioControls:some View {
        projectGoogleControls.sheet(isPresented:$cloudRestorePicker){cloudRevisionPicker}
        if let player=player {StudioPlaybackTimeline(player:player).id(ObjectIdentifier(player))}
        HStack {
            Button("Import Audio",action:importSong).disabled(busy)
            Button("Inspect Audio (BPM / Key)",action:inspectAudio).disabled(busy || current==nil)
            Button("Save Project…",action:saveCurrentProject).disabled(current == nil || busy)
            Button("Play") { resumePlayback() }.disabled(player == nil)
            Button("Pause") { pausePlayback() }.disabled(player == nil)
        }
        HStack {
            Button("Export Project…",action:exportPortableProject).disabled(busy || current==nil)
            Button("Import Project…",action:importPortableProject).disabled(busy)
        }
        if let p=current {
            Text(p.name).font(.title2)
            projectLocation(p)
            Text(info).foregroundStyle(.secondary)
            if let inspection = p.inspection {
                let tempo = inspection.bpm.map { String(format: "%.1f", $0) } ?? "uncertain"
                let key = inspection.key ?? "uncertain"
                Text("Estimated BPM: \(tempo) · Key: \(key)").font(.caption)
            }
        }
        originalIdentificationControls
        Text("Load Project").font(.headline)
        TextField("Search saved projects",text:$projectSearch)
        ForEach(projects.filter{projectSearch.isEmpty || $0.name.localizedCaseInsensitiveContains(projectSearch)}) { p in
            Button {load(p)} label:{Label(p.name,systemImage:current?.id==p.id ? "checkmark.circle.fill":"folder")}.buttonStyle(.link).disabled(busy)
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

    }
    @ViewBuilder private var libraryControls:some View {
        HStack {
            Button("Install SoundFont",action:installFonts)
            Button("Install SF2 Folder",action:installFontFolder)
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
    }
    private var processingControls:some View {
        VStack(alignment:.leading,spacing:8) {
            Divider()
            if let p=jobProgress {
                Text(p.stage).font(.headline)
                if p.total>0 {
                    ProgressView(value:min(1,max(0,Double(p.done)/Double(p.total))))
                    Text(String(format:"%.0f%% · Stage ETA %.0f sec",100*Double(p.done)/Double(p.total),max(0,p.eta_seconds)))
                } else {ProgressView().controlSize(.small)}
            } else if busy {ProgressView().controlSize(.small);Text("Remaining time estimating…").font(.caption)}
            if let token=jobToken {
                Button(cancelling ? "Cancelling after current window…" : (activeMIDISource != nil ? "Pause MIDI Batch":"Cancel AI Job")) {token.cancel();cancelling=true}.disabled(cancelling)
            }
            if let source=activeMIDISource,busy {
                HStack {
                    Button("Preview current source"){playStem(source)}
                    Button("Pause preview"){pausePlayback()}
                    Button("Resume preview"){resumePlayback()}
                }
                if let player=player {StudioPlaybackTimeline(player:player).id(ObjectIdentifier(player))}
            }
            Text(status).textSelection(.enabled)
        }.padding(.top,8)
    }
    @ViewBuilder private var selectedTabControls:some View {
        if tab == "Studio" {
            studioControls
        } else if tab == "Instrument Library" {
            libraryControls
        } else {
            engineSetup
            Text("Logical CPUs: \(ProcessInfo.processInfo.activeProcessorCount) · Unified memory: \(ProcessInfo.processInfo.physicalMemory / (1024*1024*1024)) GiB")
        }
    }
    private var studioDetail:some View {
        ScrollView {
            VStack(alignment:.leading,spacing:18) {
                Text("Music Studio Pro").font(.largeTitle.bold())
                Text("v1.1.7 · Apple Silicon · Development preview").foregroundStyle(.secondary)
                Divider()
                selectedTabControls
            }.disabled(busy)
            processingControls
        }.padding(26)
    }
    private var navigationContent:some View {
        NavigationSplitView {
            List(selection: $tab) {
                Label("Studio",systemImage:"waveform").tag("Studio")
                Label("Instrument Library",systemImage:"pianokeys").tag("Instrument Library")
                Label("AI Engines",systemImage:"cpu").tag("AI Engines")
            }.navigationSplitViewColumnWidth(min: 190,ideal: 215)
        } detail: {
            studioDetail
        }
    }
    var body: some View {
        navigationContent
        .task {
            refresh()
            if current==nil,let id=UUID(uuidString:lastProjectID),let p=projects.first(where:{$0.id==id}) {load(p)}
        }
        .confirmationDialog("Separate this project again?",isPresented:$confirmReseparation,titleVisibility:.visible) {
            Button("Separate Again"){startAI(refinement:false)}
            Button("Cancel",role:.cancel){}
        } message:{Text("Successful separation replaces the active stem list. Existing audio files remain; MIDI, replacements and mixes tied to older stems may no longer be active.")}
        .confirmationDialog("Reset selected separation?",isPresented:$confirmResetParent,titleVisibility:.visible) {
            Button("Reset separation",role:.destructive){if let parent=resetParent{resetRefinement(parent)};resetParent=nil}
            Button("Cancel",role:.cancel){resetParent=nil}
        } message:{Text("Only the selected parent returns to original audio. Unaffected MIDI and replacements stay available.")}
        .task(id:groupDirectory) {
            guard let directory=groupDirectory else{return}
            while !Task.isCancelled && groupDirectory==directory {
                try? await Task.sleep(nanoseconds:250_000_000)
                if Task.isCancelled || groupDirectory != directory {return}
                if groupPlaying && player?.isPlaying != true {
                    stopGroup();status="Group playback ended."
                    return
                }
            }
        }
        .onChange(of:busy){_,running in
            if running,processingActivity==nil {
                processingActivity=ProcessInfo.processInfo.beginActivity(options:.userInitiated,reason:"Music Studio Pro offline processing")
            } else if !running,let activity=processingActivity {
                ProcessInfo.processInfo.endActivity(activity);processingActivity=nil
            }
        }
        .onDisappear {stopGroup()}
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
