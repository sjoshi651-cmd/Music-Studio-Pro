import Foundation
import AVFoundation

public struct InstrumentPreset: Codable, Hashable, Identifiable {
    public let name:String
    public let bank:Int
    public let program:Int
    public var id:String {"\(bank):\(program)"}
    public init(name:String,bank:Int,program:Int){self.name=name;self.bank=bank;self.program=program}
}
public struct PresetCatalog:Codable {public let presets:[InstrumentPreset]}
public struct ReplacementRecord:Codable,Equatable {
    public let source:String
    public let midi:String
    public let audio:String
    public let font:String
    public let preset:InstrumentPreset
    public init(source:String,midi:String,audio:String,font:String,preset:InstrumentPreset){
        self.source=source;self.midi=midi;self.audio=audio;self.font=font;self.preset=preset
    }
}
struct RenderResult:Codable {let preset:InstrumentPreset;let font:String;let frames:Int64}

/// Versioned, atomic replacement selection. Existing confirmed-only indexes decode as v1.
public struct ReplacementState:Codable,Equatable {
    public var version:Int = 2
    public var revision:UUID? = nil
    public var confirmed:[String:ReplacementRecord] = [:]
    public var drafts:[String:ReplacementRecord] = [:]
    public var needsRender:Set<String> = []
    public init(){}
    public var readyForFinalMix:Bool {drafts.isEmpty && needsRender.isEmpty}
    public mutating func stage(_ record:ReplacementRecord){
        confirmed.removeValue(forKey:record.source)
        drafts[record.source]=record;needsRender.remove(record.source);revision=UUID()
    }
    public mutating func approve(_ record:ReplacementRecord)throws{
        guard !needsRender.contains(record.source),
              drafts[record.source]==nil || drafts[record.source]==record else{throw StudioError.invalid("Render the current replacement before confirming")}
        confirmed[record.source]=record;drafts.removeValue(forKey:record.source);revision=UUID()
    }
    public mutating func keepOriginal(_ source:String){
        confirmed.removeValue(forKey:source);drafts.removeValue(forKey:source);needsRender.remove(source);revision=UUID()
    }
    /// Android undo/redo invalidates replacement approvals and requires a fresh render.
    public func restoredForHistory()->ReplacementState{
        var next=self
        for (source,record) in confirmed{next.drafts[source]=record}
        next.confirmed=[:];next.needsRender=Set(next.drafts.keys);next.revision=UUID()
        return next
    }
}

public enum ReplacementStore {
    private static func index(_ project:URL)->URL {project.appendingPathComponent("replacements.json")}
    public static func makeDirectory(project:URL) throws -> URL {
        let job=project.appendingPathComponent("ReplacementJobs").appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at:job,withIntermediateDirectories:true)
        return job
    }
    public static func audioURL(_ record:ReplacementRecord,project:URL) throws -> URL {
        let root=project.resolvingSymlinksInPath().standardizedFileURL
        let parts=record.audio.split(separator:"/")
        guard parts.count==3,parts[0]=="ReplacementJobs",UUID(uuidString:String(parts[1])) != nil,parts[2]=="preview.wav" else{throw StudioError.invalid("Invalid replacement path")}
        let file=root.appendingPathComponent(record.audio).resolvingSymlinksInPath().standardizedFileURL
        guard file.path.hasPrefix(root.path+"/ReplacementJobs/"),(try file.resourceValues(forKeys:[.isRegularFileKey])).isRegularFile==true else{throw StudioError.invalid("Replacement audio missing")}
        let original=try AVAudioFile(forReading:AIJob.safeFile(record.source,in:project))
        let audio=try AVAudioFile(forReading:file)
        guard audio.length==original.length,audio.length>0,audio.fileFormat.sampleRate==44100,audio.fileFormat.channelCount==2 else{throw StudioError.invalid("Replacement alignment failed")}
        return file
    }
    private static func validated(_ state:ReplacementState,project:URL,stems:StemResult?,analyses:[String:StemAnalysis])throws->ReplacementState{
        guard state.version==2,Set(state.confirmed.keys).isDisjoint(with:state.drafts.keys),
              state.needsRender.isSubset(of:Set(state.drafts.keys)) else{throw StudioError.invalid("Invalid replacement state")}
        var next=state
        func records(_ input:[String:ReplacementRecord])throws->[String:ReplacementRecord]{
            var valid:[String:ReplacementRecord]=[:]
            for (source,r) in input where stems?.active.values.contains(source)==true && analyses[source]?.midiPath==r.midi {
                guard source==r.source,r.preset.bank != 128,(0...16383).contains(r.preset.bank),(0...127).contains(r.preset.program) else{throw StudioError.invalid("Invalid replacement record")}
                // A portable recipe may have no rendered audio yet. Only a draft requiring render can be empty.
                if r.audio.isEmpty {guard state.drafts[source]==r,state.needsRender.contains(source) else{throw StudioError.invalid("Missing replacement render")}}
                else{_=try audioURL(r,project:project)}
                valid[source]=r
            }
            return valid
        }
        next.confirmed=try records(state.confirmed);next.drafts=try records(state.drafts)
        next.needsRender.formIntersection(next.drafts.keys)
        return next
    }
    public static func loadState(project:URL,stems:StemResult?,analyses:[String:StemAnalysis])throws->ReplacementState{
        guard stems != nil,FileManager.default.fileExists(atPath:index(project).path) else{return ReplacementState()}
        return try RecoverableIndex.read(index(project)) {data in
            let object=try JSONSerialization.jsonObject(with:data)
            guard let fields=object as? [String:Any] else{throw StudioError.invalid("Invalid replacement index")}
            let state:ReplacementState
            if fields["version"] != nil {state=try JSONDecoder().decode(ReplacementState.self,from:data)}
            else {
                var legacy=ReplacementState()
                legacy.confirmed=try JSONDecoder().decode([String:ReplacementRecord].self,from:data)
                state=legacy
            }
            return try validated(state,project:project,stems:stems,analyses:analyses)
        }
    }
    public static func load(project:URL,stems:StemResult?,analyses:[String:StemAnalysis]) throws -> [String:ReplacementRecord] {
        try loadState(project:project,stems:stems,analyses:analyses).confirmed
    }
    public static func currentState(project:URL)throws->ReplacementState{
        let stems=try AIJob.load(project:project)
        let analyses=try AnalysisStore.load(project:project,stems:stems)
        return try loadState(project:project,stems:stems,analyses:analyses)
    }
    private static func publish(_ state:ReplacementState,project:URL)throws->ReplacementState{
        let stems=try AIJob.load(project:project)
        let analyses=try AnalysisStore.load(project:project,stems:stems)
        let checked=try validated(state,project:project,stems:stems,analyses:analyses)
        guard checked==state else{throw StudioError.invalid("Replacement inputs changed; reload project")}
        try RecoverableIndex.write(JSONEncoder().encode(state),to:index(project))
        return state
    }
    public static func stageDraft(_ record:ReplacementRecord,project:URL)throws->ReplacementState{
        var state=try currentState(project:project)
        state.stage(record)
        return try publish(state,project:project)
    }
    public static func restoreHistory(_ saved:ReplacementState,project:URL)throws->ReplacementState{
        try publish(saved.restoredForHistory(),project:project)
    }
    public static func confirm(_ record:ReplacementRecord,project:URL) throws -> [String:ReplacementRecord] {
        var state=try currentState(project:project)
        try state.approve(record)
        return try publish(state,project:project).confirmed
    }
    public static func keepOriginal(_ source:String,project:URL) throws -> [String:ReplacementRecord] {
        guard try AIJob.load(project:project)?.active.values.contains(source)==true else{throw StudioError.invalid("Original stem is stale")}
        var state=try currentState(project:project);state.keepOriginal(source)
        return try publish(state,project:project).confirmed
    }
    static func execute(config:[String:Any],job:URL,python:URL,script:URL,token:JobCancellation) throws -> Data {
        guard FileManager.default.isExecutableFile(atPath:python.path),FileManager.default.fileExists(atPath:script.path) else{throw StudioError.invalid("Configure Python and worker")}
        let file=job.appendingPathComponent("job.json")
        try JSONSerialization.data(withJSONObject:config).write(to:file,options:.atomic)
        try AIJob.executeWorker(python:python,script:script,config:file,job:job,token:token)
        if token.isCancelled{throw CancellationError()}
        return try Data(contentsOf:job.appendingPathComponent("result.json"))
    }
    public static func catalog(project:URL,job:URL,font:URL,fontRoot:URL,assets:URL,apk:String,python:URL,script:URL,token:JobCancellation) throws -> [InstrumentPreset] {
        defer{try? FileManager.default.removeItem(at:job)}
        let data=try execute(config:["mode":"catalog","project":project.path,"font":font.path,"font_root":fontRoot.path,"assets":assets.path,"original_apk":apk],job:job,python:python,script:script,token:token)
        let presets=try JSONDecoder().decode(PresetCatalog.self,from:data).presets
        guard presets.count<=65535,presets.allSatisfy({$0.bank != 128 && (0...16383).contains($0.bank) && (0...127).contains($0.program)}) else{throw StudioError.invalid("Invalid preset list")}
        return presets
    }
    public static func preview(project:URL,job:URL,source:String,midi:String,font:URL,fontRoot:URL,assets:URL,apk:String,preset:InstrumentPreset,helper:URL,python:URL,script:URL,token:JobCancellation) throws -> ReplacementRecord {
        var success=false
        defer{if !success{try? FileManager.default.removeItem(at:job)}}
        let stems=try AIJob.load(project:project)
        let analyses=try AnalysisStore.load(project:project,stems:stems)
        guard stems?.active.values.contains(source)==true,analyses[source]?.midiPath==midi,FileManager.default.isExecutableFile(atPath:helper.path) else{throw StudioError.invalid("Select valid MIDI and native helper")}
        let data=try execute(config:["mode":"render","project":project.path,"source":source,"midi":midi,"font":font.path,"font_root":fontRoot.path,"assets":assets.path,"original_apk":apk,"bank":preset.bank,"program":preset.program,"helper":helper.path],job:job,python:python,script:script,token:token)
        let result=try JSONDecoder().decode(RenderResult.self,from:data)
        guard result.preset.bank==preset.bank,result.preset.program==preset.program,(preset.name.isEmpty || result.preset.name==preset.name),result.font==font.resolvingSymlinksInPath().path,result.frames>0 else{throw StudioError.invalid("Unexpected render result")}
        let record=ReplacementRecord(source:source,midi:midi,audio:"ReplacementJobs/"+job.lastPathComponent+"/preview.wav",font:result.font,preset:result.preset)
        let audio=try AVAudioFile(forReading:audioURL(record,project:project))
        guard audio.length==result.frames,!token.isCancelled else{throw StudioError.invalid("Incomplete preview")}
        success=true;return record
    }
}
