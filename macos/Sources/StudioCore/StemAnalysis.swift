import Foundation

public struct InstrumentHit: Codable,Equatable {
    public let model:String
    public let label:String
    public let score:Double
}
public struct ClassifierSummary: Codable,Equatable {
    public let classes:Int
    public let max_score:Double
}
public struct Identification: Codable,Equatable {
    public let hits:[InstrumentHit]
    public let models:[String:ClassifierSummary]
    public var importedHits:Bool? = nil
    public func validate() throws {
        if importedHits==true {
            guard models.isEmpty,hits.count<=128,hits.allSatisfy({!$0.model.isEmpty && !$0.label.isEmpty && $0.score.isFinite && (0...1).contains($0.score)}) else{throw StudioError.invalid("Invalid imported classifier hits")}
            return
        }
        guard models.count==2,models["panns-cnn14-3s.onnx"]?.classes==527,models["yamnet.onnx"]?.classes==521,
              models.values.allSatisfy({$0.max_score.isFinite && $0.max_score>0 && $0.max_score<=1}),
              hits.count<=30,hits.allSatisfy({models[$0.model] != nil && !$0.label.isEmpty && $0.score.isFinite && (0.15...1).contains($0.score)})
        else {throw StudioError.invalid("Invalid instrument identification result")}
    }
}
public struct MIDIResult: Codable,Equatable {
    public let noteCount:Int
    public let bpm:Double
    public let key:String
}
public struct StemAnalysis: Codable,Equatable {
    public var midiPath:String?
    public var midi:MIDIResult?
    public var identification:Identification?
    public init() {}
}
public enum AnalysisMode:String {case midi,identify}

public enum AnalysisStore {
    private static func index(_ project:URL)->URL {project.appendingPathComponent("stem-analysis.json")}
    public static func midiURL(_ relative:String,project:URL) throws -> URL {
        let root=project.resolvingSymlinksInPath().standardizedFileURL
        guard !relative.hasPrefix("/"),!relative.split(separator:"/").contains(".."),!relative.contains("\\") else {throw StudioError.invalid("Invalid MIDI path")}
        let file=root.appendingPathComponent(relative).resolvingSymlinksInPath().standardizedFileURL
        guard file.path.hasPrefix(root.path+"/AnalysisJobs/"),file.pathExtension=="mid",
              (try file.resourceValues(forKeys:[.isRegularFileKey])).isRegularFile==true
        else {throw StudioError.invalid("Missing MIDI file")}
        try validateMIDI(file)
        return file
    }
    public static func validateMIDI(_ url:URL) throws {
        let size=try url.resourceValues(forKeys:[.fileSizeKey]).fileSize ?? 0
        guard size>=26,size<=128*1024*1024 else {throw StudioError.invalid("Invalid MIDI size")}
        let f=try FileHandle(forReadingFrom:url);defer{try? f.close()}
        let h=try f.read(upToCount:22) ?? Data()
        let prefix:[UInt8]=[77,84,104,100,0,0,0,6,0,0,0,1,3,192,77,84,114,107]
        guard h.count==22,Array(h.prefix(18))==prefix else {throw StudioError.invalid("Invalid MIDI header")}
        let bytes=h.suffix(4).reduce(UInt64(0)){($0<<8)|UInt64($1)}
        try f.seek(toOffset:UInt64(size-4))
        guard bytes==UInt64(size-22),try f.read(upToCount:4)==Data([0,255,47,0]) else {throw StudioError.invalid("Incomplete MIDI file")}
    }
    public static func load(project:URL,stems:StemResult?) throws -> [String:StemAnalysis] {
        guard let stems=stems,FileManager.default.fileExists(atPath:index(project).path) else{return [:]}
        return try RecoverableIndex.read(index(project)) {data in
            let saved=try JSONDecoder().decode([String:StemAnalysis].self,from:data)
            // Exact source identity, not instrument label: a rerun must not reuse stale MIDI.
            let valid=Set(stems.active.values)
            var result:[String:StemAnalysis]=[:]
            for (path,record) in saved where valid.contains(path) {
                _=try AIJob.safeFile(path,in:project)
                guard (record.midiPath==nil)==(record.midi==nil) else{throw StudioError.invalid("Incomplete MIDI record")}
                if let m=record.midi,let file=record.midiPath {
                    guard m.noteCount>=0,m.bpm.isFinite,(20...300).contains(m.bpm) else {throw StudioError.invalid("Invalid MIDI metadata")}
                    _=try midiURL(file,project:project)
                }
                try record.identification?.validate()
                result[path]=record
            }
            return result
        }
    }
    public static func makeDirectory(project:URL) throws -> URL {
        let job=project.appendingPathComponent("AnalysisJobs").appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at:job,withIntermediateDirectories:true)
        return job
    }
    public static func run(project:URL,job:URL,source:String,mode:AnalysisMode,python:URL,script:URL,
                           assets:URL,apk:String,bpm:Double,key:String,token:JobCancellation,midiBatchID:String?=nil) throws -> [String:StemAnalysis] {
        let fm=FileManager.default
        var success=false
        defer {if !success {try? fm.removeItem(at:job)}}
        guard let stems=try AIJob.load(project:project),stems.active.values.contains(source),
              fm.isExecutableFile(atPath:python.path),fm.fileExists(atPath:script.path),!apk.isEmpty,
              bpm.isFinite,(20...300).contains(bpm) else{throw StudioError.invalid("Configure runtime, original APK and active stem")}
        if token.isCancelled{throw CancellationError()}
        var records=try load(project:project,stems:stems)
        var config:[String:Any]=["project":project.path,"source":source,"mode":mode.rawValue,"assets":assets.path,"original_apk":apk,"bpm":bpm,"key":key]
        if mode == .midi,let id=midiBatchID {config["midi_batch_id"]=id}
        let configURL=job.appendingPathComponent("job.json")
        try JSONSerialization.data(withJSONObject:config).write(to:configURL,options:.atomic)
        try AIJob.executeWorker(python:python,script:script,config:configURL,job:job,token:token)
        let data=try Data(contentsOf:job.appendingPathComponent("result.json"))
        var record=records[source] ?? StemAnalysis()
        if mode == .midi {
            let result=try JSONDecoder().decode(MIDIResult.self,from:data)
            guard result.noteCount>=0,result.bpm==bpm,result.key==key else{throw StudioError.invalid("Invalid MIDI result metadata")}
            let path="AnalysisJobs/"+job.lastPathComponent+"/stem.mid"
            _=try midiURL(path,project:project)
            record.midiPath=path;record.midi=result
        } else {
            let result=try JSONDecoder().decode(Identification.self,from:data)
            try result.validate();record.identification=result
        }
        if token.isCancelled{throw CancellationError()}
        guard try AIJob.load(project:project)==stems else{throw StudioError.invalid("Active stems changed during analysis")}
        records[source]=record
        try RecoverableIndex.write(JSONEncoder().encode(records),to:index(project))
        success=true
        return records
    }
}
