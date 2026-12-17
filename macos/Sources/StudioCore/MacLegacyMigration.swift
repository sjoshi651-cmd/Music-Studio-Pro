import Foundation

/// Uses the existing validated Mac project indexes, not raw path guesses.
public enum MacLegacyMigration {
    public static func snapshot(project:SongProject,source:URL,destination:URL,allowedFonts:[URL],cancelled:@escaping ()->Bool={false})throws->PortableProjectManifest{
        let fm=FileManager.default,root=source.deletingLastPathComponent().resolvingSymlinksInPath()
        guard !fm.fileExists(atPath:destination.path),destination.deletingLastPathComponent().resolvingSymlinksInPath().path != root.path else{throw StudioError.invalid("Choose a new staging directory outside the project")}
        let target=destination.deletingLastPathComponent().resolvingSymlinksInPath().appendingPathComponent(destination.lastPathComponent)
        guard !target.path.hasPrefix(root.path+"/") else{throw StudioError.invalid("Staging must be outside source project")}
        let stems=try AIJob.load(project:root)
        let analyses=try AnalysisStore.load(project:root,stems:stems)
        let replacements=try ReplacementStore.loadState(project:root,stems:stems,analyses:analyses)
        let histories=try BestInstrumentStore.load(project:root,stems:stems,analyses:analyses)
        let excluded=try FinalMixStore.excluded(project:root,stems:stems)
        let mix=try FinalMixStore.load(project:root)
        let pendingURL=MIDIBatchStore.url(root)
        let pending: MIDIBatchCheckpoint? = fm.fileExists(atPath:pendingURL.path) ? try JSONDecoder().decode(MIDIBatchCheckpoint.self,from:Data(contentsOf:pendingURL)) : nil
        if let pending=pending{guard pending.active==stems?.active,Set(pending.sources).isSubset(of:Set(pending.active.values)) else{throw StudioError.invalid("Stale MIDI batch")}}
        let local=project.editingState
        let editing=local?.validated(active:Set(stems?.active.values.map{$0} ?? []),midi:Set(analyses.filter{$0.value.midiPath != nil}.keys),confirmed:Set(replacements.confirmed.keys),previews:Set(replacements.drafts.keys),targets:Set(AIJob.targets))
        let bpm=editing?.bpm ?? project.inspection?.bpm ?? 120,key=editing?.key ?? project.inspection?.key ?? ""
        let fontSet=Set(allowedFonts.map{$0.resolvingSymlinksInPath().path})
        try fm.createDirectory(at:target,withIntermediateDirectories:false)
        var success=false
        defer{if !success{try? fm.removeItem(at:target)}}
        let stage=try PortableBlobStaging(directory:target,cancelled:cancelled)
        let nilValue=NSNull()
        var fontCache=[String:String]()
        func preset(_ font:String,_ bank:Int,_ program:Int,_ name:String="")throws->[String:Any]{
            let path=URL(fileURLWithPath:font).resolvingSymlinksInPath()
            guard fontSet.contains(path.path),path.pathExtension.lowercased()=="sf2" else{throw StudioError.invalid("Required SoundFont unavailable: "+path.lastPathComponent)}
            let digest:String
            if let saved=fontCache[path.path]{digest=saved}else{digest=try stage.add(path);fontCache[path.path]=digest}
            guard digest != SoundFontStore.reservedSHA,!path.lastPathComponent.lowercased().filter({$0.isLetter || $0.isNumber}).contains("sscanindia") else{throw StudioError.invalid("Reserved SoundFont")}
            return ["font":digest,"name":name,"bank":bank,"program":program]
        }
        func hits(_ value:Identification?) -> [[String:Any]] {
            value?.hits.map{["model":$0.model,"label":$0.label,"score":$0.score]} ?? []
        }
        let active=stems?.active ?? [:],base=stems?.base ?? [:]
        var activeHashes=[String:String](),baseHashes=[String:String]()
        for (name,path) in active{activeHashes[name]=try stage.add(AIJob.safeFile(path,in:root))}
        for (name,path) in base{baseHashes[name]=try stage.add(AIJob.safeFile(path,in:root))}
        let frames=try base.values.first.map{try PCMFinalMixer.frames(AIJob.safeFile($0,in:root))} ?? 0
        var tracks=[String:Any](),midiHashes=[String:String](),inputs=[String:String]()
        for (name,path) in active{
            let analysis=analyses[path]
            var midi:Any=nilValue
            if let relative=analysis?.midiPath,let info=analysis?.midi{
                let digest=try stage.add(AnalysisStore.midiURL(relative,project:root))
                midiHashes[name]=digest;midi=["blob":digest,"bpm":info.bpm,"key":info.key,"noteCount":info.noteCount]
            }
            let record=replacements.confirmed[path] ?? replacements.drafts[path]
            var audio=activeHashes[name]!,replacement:[String:Any]=["state":"original","preset":nilValue,"audio":nilValue,"requiresRender":false]
            if let record=record{
                let render:Any
                if record.audio.isEmpty{render=nilValue}else{audio=try stage.add(ReplacementStore.audioURL(record,project:root));render=audio}
                replacement=["state":replacements.confirmed[path] != nil ? "confirmed":"draft","preset":try preset(record.font,record.preset.bank,record.preset.program,record.preset.name),"audio":render,"requiresRender":replacements.needsRender.contains(path)]
            }
            var ranked=[[String:Any]](),tried=[String]()
            if let h=histories[path]?.history{
                for r in h.ranked{
                    let p=try preset(r.font,r.preset.bank,r.preset.program,r.preset.name)
                    guard p["font"] as? String==r.sha256 else{throw StudioError.invalid("SoundFont history identity changed")}
                    ranked.append(p)
                }
                tried=h.tried
            }
            let choice=editing?.groupChoices[path]?.rawValue ?? (replacements.drafts[path] != nil ? "preview":(replacements.confirmed[path] != nil ? "confirmed":"original"))
            tracks[name]=["source":activeHashes[name]!,"midi":midi,"hits":hits(analysis?.identification),"replacement":replacement,
                "history":["ranked":ranked,"tried":tried],"originalGroup":editing?.originalGroup.contains(path) ?? false,
                "midiSelected":editing?.midiSelection.contains(path) ?? false,"midiGroup":editing?.midiGroup.contains(path) ?? false,
                "groupChoice":choice,"included":!excluded.contains(path)]
            if !excluded.contains(path){inputs[name]=audio}
        }
        var batch:Any=nilValue
        if let p=pending{
            var targets=[String:String](),initial=[String:String]()
            for (name,path) in active where p.sources.contains(path){
                targets[name]=activeHashes[name]!
                if let relative=p.initialMIDI[path]{initial[name]=try stage.add(AnalysisStore.midiURL(relative,project:root))}
            }
            batch=["id":(p.id ?? UUID()).uuidString.lowercased(),"targets":targets,"bpm":p.bpm,"key":p.key,"initialMidi":initial,"checkpoints":[]]
        }
        var last:Any=nilValue
        if let p=project.lastPreset{last=try preset(p.soundFont,p.bank,p.program)}
        var final:Any=nilValue
        if let mix=mix{
            guard mix.frames==frames else{throw StudioError.invalid("Final mix frame mismatch")}
            final=["blob":try stage.add(FinalMixStore.audioURL(mix,project:root)),"frames":frames,"inputs":inputs]
        }
        let separation:Any=stems == nil ? nilValue : ["frames":frames,"base":baseHashes,"active":activeHashes] as [String:Any]
        let manifest:[String:Any]=["format":"music-studio-project","version":1,"projectId":project.id.uuidString.lowercased(),
            "revisionId":UUID().uuidString.lowercased(),"parents":[],"modifiedMs":Int64(project.modified.timeIntervalSince1970*1000),"name":project.name,
            "source":["blob":try stage.add(source.resolvingSymlinksInPath()),"name":project.sourceName],
            "inspection":["bpm":bpm,"key":key,"estimatedBpm":project.inspection?.bpm as Any? ?? nilValue,"estimatedKey":project.inspection?.key as Any? ?? nilValue,"report":""],
            "hits":hits(project.originalIdentification),"selectedInstruments":(editing?.detectedLabels ?? []).sorted(),
            "selectedTargets":(editing?.selectedTargets ?? []).sorted(),"useDrums":editing?.useDrum ?? false,
            "separation":separation,"tracks":tracks,"pendingMidi":batch,"lastPreset":last,"finalMix":final]
        let result=try stage.publish(manifest);success=true;return result
    }
}
