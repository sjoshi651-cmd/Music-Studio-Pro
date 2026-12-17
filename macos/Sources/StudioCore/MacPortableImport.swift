import Foundation

/// Materialize the verified archive in a new project directory. All native index paths
/// are generated locally. No imported path is ever executed or used for file access.
public enum MacPortableImport {
    public static func materialize(snapshot:URL,projectRoot:URL,resolveFont:(String,URL?,Int,Int)throws->URL,
        validateSource:(URL)throws->Void,cloudOwner:String?=nil,copyAsNew:Bool=false,cancelled:()->Bool={false})throws->SongProject{
        let fm=FileManager.default
        let manifestURL=snapshot.appendingPathComponent("manifest.json")
        guard let n=try manifestURL.resourceValues(forKeys:[.fileSizeKey]).fileSize,n>0,n<=4*1024*1024 else{throw StudioError.invalid("Invalid portable manifest size")}
        let manifest=try PortableProjectManifest.decode(Data(contentsOf:manifestURL))
        try manifest.verifyAssets(in:snapshot,cancelled:cancelled)
        let p=try JSONSerialization.jsonObject(with:manifest.data) as! [String:Any]
        let id=copyAsNew ? UUID() : UUID(uuidString:manifest.projectID)!
        let root=projectRoot.resolvingSymlinksInPath().standardizedFileURL,final=root.appendingPathComponent(id.uuidString)
        guard !fm.fileExists(atPath:final.path),(try? final.resourceValues(forKeys:[.isSymbolicLinkKey]).isSymbolicLink) != true else{throw StudioError.invalid("Project already exists; manual import never overwrites")}
        let stage=root.appendingPathComponent(".portable-"+UUID().uuidString)
        try fm.createDirectory(at:stage,withIntermediateDirectories:false)
        defer{try? fm.removeItem(at:stage)}
        func blob(_ digest:String)throws->URL{guard manifest.assets[digest] != nil else{throw StudioError.invalid("Missing asset")};return snapshot.appendingPathComponent(try PortableProjectManifest.assetRelativePath(digest))}
        func copy(_ digest:String,_ path:String)throws->URL{
            if cancelled(){throw CancellationError()}
            let url=stage.appendingPathComponent(path),src=try blob(digest)
            try fm.createDirectory(at:url.deletingLastPathComponent(),withIntermediateDirectories:true)
            guard !fm.fileExists(atPath:url.path),fm.createFile(atPath:url.path,contents:nil) else{throw StudioError.invalid("Duplicate imported file")}
            let input=try FileHandle(forReadingFrom:src),out=try FileHandle(forWritingTo:url)
            defer{try? input.close();try? out.close()}
            var size:Int64=0
            while let chunk=try input.read(upToCount:1024*1024),!chunk.isEmpty{
                if cancelled(){throw CancellationError()};size+=Int64(chunk.count)
                guard size<=manifest.assets[digest]! else{throw StudioError.invalid("Asset changed")}
                try out.write(contentsOf:chunk)
            }
            try out.synchronize()
            guard size==manifest.assets[digest]!,try VerifiedExport.sha256(url,cancelled:cancelled)==digest else{throw StudioError.invalid("Imported asset checksum mismatch")}
            return url
        }
        func write<T:Encodable>(_ value:T,_ path:String)throws{try JSONEncoder().encode(value).write(to:stage.appendingPathComponent(path),options:.atomic)}
        func hits(_ value:Any?)throws->Identification?{
            guard let rows=value as? [[String:Any]],!rows.isEmpty else{return nil}
            let items=try JSONDecoder().decode([InstrumentHit].self,from:JSONSerialization.data(withJSONObject:rows))
            var result=Identification(hits:items,models:[:]);result.importedHits=true;try result.validate();return result
        }
        func preset(_ v:[String:Any])throws->RankedInstrument{
            let digest=v["font"] as! String,bank=v["bank"] as! Int,program=v["program"] as! Int
            let url=try resolveFont(digest,manifest.assets[digest] == nil ? nil:try blob(digest),bank,program)
            guard url.pathExtension.lowercased()=="sf2",digest != SoundFontStore.reservedSHA,try VerifiedExport.sha256(url,cancelled:cancelled)==digest else{throw StudioError.invalid("Required SoundFont identity mismatch")}
            return RankedInstrument(font:url.path,sha256:digest,preset:InstrumentPreset(name:v["name"] as! String,bank:bank,program:program))
        }
        let source=p["source"] as! [String:Any],name=source["name"] as! String
        let ext=URL(fileURLWithPath:name).pathExtension.lowercased()
        let audioFile=ext.count<=12 && !ext.isEmpty && ext.allSatisfy({$0.isASCII && ($0.isLetter || $0.isNumber)}) ? "source."+ext:"source.audio"
        let original=try copy(source["blob"] as! String,audioFile);try validateSource(original)
        var base=[String:String](),active=[String:String](),frames:Int64=0
        if let sep=p["separation"] as? [String:Any]{
            frames=(sep["frames"] as! NSNumber).int64Value
            let b=sep["base"] as! [String:String],a=sep["active"] as! [String:String]
            for (name,digest) in b{
                let path="AIJobs/portable/base-"+name+".wav"
                let url=try copy(digest,path)
                guard try PCMFinalMixer.frames(url)==frames else{throw StudioError.invalid("Unaligned base stem")};base[name]=path
            }
            for (name,digest) in a{
                if b[name]==digest{active[name]=base[name]!}
                else{
                    let path="AIJobs/portable/active-"+name+".wav"
                    let url=try copy(digest,path)
                    guard try PCMFinalMixer.frames(url)==frames else{throw StudioError.invalid("Unaligned active stem")};active[name]=path
                }
            }
            let result=StemResult(base:base,active:active);try AIJob.validate(result,project:stage);try write(result,"ai-result.json")
        }
        let inspect=p["inspection"] as! [String:Any]
        var project=SongProject(id:id,name:p["name"] as! String,sourceName:name,audioFile:audioFile,
            modified:Date(timeIntervalSince1970:(p["modifiedMs"] as! NSNumber).doubleValue/1000),lastPreset:nil,replacementHistory:[:])
        if copyAsNew{project.name=String(project.name.prefix(86))+" (cloud copy)"}
        project.inspection=MusicEstimate(bpm:inspect["estimatedBpm"] as? Double,key:inspect["estimatedKey"] as? String,tempoScore:0,keyScore:0)
        project.originalIdentification=try hits(p["hits"])
        if let v=p["lastPreset"] as? [String:Any]{let r=try preset(v);project.lastPreset=PresetSelection(soundFont:r.font,bank:r.preset.bank,program:r.preset.program)}
        var editing=ProjectEditingState(bpm:inspect["bpm"] as! Double,key:inspect["key"] as! String,selectedTargets:Set(p["selectedTargets"] as! [String]),useDrum:p["useDrums"] as! Bool,originalGroup:[],midiSelection:[],midiGroup:[],groupChoices:[:])
        editing.detectedLabels=Set(p["selectedInstruments"] as! [String])
        let tracks=p["tracks"] as! [String:[String:Any]]
        var analyses=[String:StemAnalysis](),replacements=ReplacementState(),histories=[String:BestTrackHistory](),excluded=Set<String>()
        replacements.revision=UUID()
        for (name,path) in active{
            let t=tracks[name]!
            var row=StemAnalysis()
            if let m=t["midi"] as? [String:Any]{
                let relative="AnalysisJobs/"+UUID().uuidString+"/stem.mid"
                let url=try copy(m["blob"] as! String,relative);try AnalysisStore.validateMIDI(url)
                row.midiPath=relative
                row.midi=MIDIResult(noteCount:try PortableMIDINotes.count(url),bpm:m["bpm"] as! Double,key:m["key"] as! String)
            }
            row.identification=try hits(t["hits"])
            if row.midiPath != nil || row.identification != nil{analyses[path]=row}
            let r=t["replacement"] as! [String:Any],state=r["state"] as! String
            if state != "original"{
                let rank=try preset(r["preset"] as! [String:Any])
                var audio=""
                if let digest=r["audio"] as? String{
                    audio="ReplacementJobs/"+UUID().uuidString+"/preview.wav"
                    let url=try copy(digest,audio)
                    guard try PCMFinalMixer.frames(url)==frames else{throw StudioError.invalid("Unaligned replacement")}
                }
                let record=ReplacementRecord(source:path,midi:row.midiPath!,audio:audio,font:rank.font,preset:rank.preset)
                if state=="confirmed" && r["requiresRender"] as! Bool==false && !audio.isEmpty{replacements.confirmed[path]=record}
                else{replacements.drafts[path]=record;if audio.isEmpty || r["requiresRender"] as! Bool{replacements.needsRender.insert(path)}}
            }
            let h=t["history"] as! [String:Any],ranked=try (h["ranked"] as! [[String:Any]]).map{try preset($0)}
            if !ranked.isEmpty{histories[path]=BestTrackHistory(midi:row.midiPath!,history:BestHistory(ranked:ranked,tried:h["tried"] as! [String]))}
            if t["originalGroup"] as! Bool{editing.originalGroup.insert(path)}
            if t["midiSelected"] as! Bool{editing.midiSelection.insert(path)}
            if t["midiGroup"] as! Bool{editing.midiGroup.insert(path)}
            let choice=t["groupChoice"] as! String
            editing.groupChoices[path] = choice=="confirmed" && replacements.confirmed[path]==nil ? .preview:GroupAudioChoice(rawValue:choice)!
            if !(t["included"] as! Bool){excluded.insert(path)}
        }
        project.editingState=editing
        try write(analyses,"stem-analysis.json");try write(replacements,"replacements.json");try write(histories,"best-instruments.json");try write(excluded,"mix-excluded.json")
        if let b=p["pendingMidi"] as? [String:Any]{
            let targets=b["targets"] as! [String:String],initial=b["initialMidi"] as! [String:String]
            var sources=[String](),initialMIDI=[String:String]()
            for name in targets.keys.sorted(){
                let path=active[name]!
                if let hash=initial[name]{
                    let relative="AnalysisJobs/"+UUID().uuidString+"/initial.mid"
                    _=try copy(hash,relative);_=try AnalysisStore.midiURL(relative,project:stage)
                    initialMIDI[path]=relative
                }
                if analyses[path]?.midiPath==nil || initial[name] != nil{sources.append(path)}
            }
            if !sources.isEmpty{
                var batch=MIDIBatchCheckpoint(active:active,sources:sources,bpm:b["bpm"] as! Double,key:b["key"] as! String,initialMIDI:initialMIDI)
                batch.id=UUID(uuidString:b["id"] as! String)
                try MIDIBatchStore.save(batch,root:stage)
            }
        }
        if let f=p["finalMix"] as? [String:Any]{
            let digest=f["blob"] as! String,relative="MixJobs/"+UUID().uuidString+"/mix.wav"
            let audio=try copy(digest,relative)
            guard try PCMFinalMixer.frames(audio)==frames else{throw StudioError.invalid("Unaligned final mix")}
            let mix=FinalMixRecord(tracks:try FinalMixStore.snapshot(project:stage),audio:relative,frames:frames,scale:1,replacementRevision:replacements.revision,sha256:digest)
            try write(mix,"final-mix.json")
            guard try FinalMixStore.load(project:stage)==mix else{throw StudioError.invalid("Final mix validation failed")}
        }
        let stored=try AIJob.load(project:stage),checked=try AnalysisStore.load(project:stage,stems:stored)
        guard checked==analyses,try ReplacementStore.loadState(project:stage,stems:stored,analyses:checked)==replacements || active.isEmpty else{throw StudioError.invalid("Imported project validation failed")}
        _=try BestInstrumentStore.load(project:stage,stems:stored,analyses:checked)
        try write(project,"project.json")
        try manifest.data.write(to:stage.appendingPathComponent("portable-import.json"),options:.withoutOverwriting)
        if cancelled(){throw CancellationError()}
        if let owner=cloudOwner{try ProjectCloudOwner.bind(directory:stage,subject:owner)}
        try fm.moveItem(at:stage,to:final)
        return project
    }
}

/// Count real MIDI note-on events instead of inventing note metadata for legacy Android files.
public enum PortableMIDINotes {
    public static func count(_ url:URL)throws->Int{
        try AnalysisStore.validateMIDI(url)
        let data=try Data(contentsOf:url);var i=22,status:UInt8=0,notes=0
        func read()throws->UInt8{guard i<data.count else{throw StudioError.invalid("Truncated MIDI")};defer{i+=1};return data[i]}
        func vlq()throws->Int{
            var value=0
            for _ in 0..<4{let byte=try read();value=(value<<7)|Int(byte&127);if byte&128==0{return value}}
            throw StudioError.invalid("Invalid MIDI variable length")
        }
        func skip(_ count:Int)throws{guard count>=0,count<=data.count-i else{throw StudioError.invalid("Truncated MIDI event")};i+=count}
        while i<data.count{
            _=try vlq();let first=try read()
            if first>=128{status=first}else{guard status>=128 && status<240 else{throw StudioError.invalid("Invalid running status")};i-=1}
            if status==255{_=try read();try skip(vlq());status=0;continue}
            if status==240 || status==247{try skip(vlq());status=0;continue}
            guard status<240 else{throw StudioError.invalid("Unsupported MIDI event")}
            let a=try read();guard a<128 else{throw StudioError.invalid("Invalid MIDI data")}
            let type=status&240
            if type != 192 && type != 208{let b=try read();guard b<128 else{throw StudioError.invalid("Invalid MIDI data")};if type==144 && b>0{notes+=1}}
        }
        return notes
    }
}
