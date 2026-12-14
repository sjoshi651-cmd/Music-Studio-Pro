import Foundation
import AVFoundation

public struct RankedInstrument:Codable,Equatable {
    public let font:String
    public let sha256:String
    public let preset:InstrumentPreset
    public var identity:String {"\(sha256):\(preset.bank):\(preset.program)"}
}
public struct BestHistory:Codable,Equatable {
    public let ranked:[RankedInstrument]
    public let tried:[String]
    public var exhausted:Bool {Set(tried).count>=ranked.count}
    public func validate() throws {
        let ids=Set(ranked.map(\.identity))
        guard !ranked.isEmpty,ranked.count<=24,ids.count==ranked.count,Set(tried).count==tried.count,Set(tried).isSubset(of:ids),
              ranked.allSatisfy({$0.sha256.count==64 && $0.sha256.allSatisfy{"0123456789abcdef".contains($0)} && $0.preset.bank != 128 && (0...16383).contains($0.preset.bank) && (0...127).contains($0.preset.program)})
        else{throw StudioError.invalid("Invalid best-instrument history")}
    }
}
public struct BestTrackHistory:Codable,Equatable {
    public let midi:String
    public let history:BestHistory
}
private struct BestPayload:Codable {let history:BestHistory;let render:RenderResult?}
public struct BestOutcome {
    public let histories:[String:BestTrackHistory]
    public let preview:ReplacementRecord?
}
public enum BestInstrumentStore {
    private static func index(_ project:URL)->URL {project.appendingPathComponent("best-instruments.json")}
    public static func load(project:URL,stems:StemResult?,analyses:[String:StemAnalysis]) throws -> [String:BestTrackHistory] {
        guard let stems=stems,FileManager.default.fileExists(atPath:index(project).path) else{return [:]}
        return try RecoverableIndex.read(index(project)) {data in
            let saved=try JSONDecoder().decode([String:BestTrackHistory].self,from:data)
            let valid=saved.filter{stems.active.values.contains($0.key) && analyses[$0.key]?.midiPath==$0.value.midi}
            for entry in valid.values {try entry.history.validate()}
            return valid
        }
    }
    public static func next(project:URL,job:URL,source:String,stem:String,reset:Bool,fontRoot:URL,assets:URL,apk:String,helper:URL,python:URL,script:URL,token:JobCancellation) throws -> BestOutcome {
        var retained=false
        defer{if !retained{try? FileManager.default.removeItem(at:job)}}
        let stems=try AIJob.load(project:project)
        let analyses=try AnalysisStore.load(project:project,stems:stems)
        guard stems?.active[stem]==source,let midi=analyses[source]?.midiPath,FileManager.default.isExecutableFile(atPath:helper.path) else{throw StudioError.invalid("Select converted MIDI and native helper")}
        var histories=try load(project:project,stems:stems,analyses:analyses)
        var config:[String:Any]=["mode":"best","project":project.path,"source":source,"stem":stem,"midi":midi,"font_root":fontRoot.path,"assets":assets.path,"original_apk":apk,"helper":helper.path]
        if let hits=analyses[source]?.identification?.hits {config["hits"]=try JSONSerialization.jsonObject(with:JSONEncoder().encode(hits))}
        if !reset,let history=histories[source]?.history {
            config["history"]=try JSONSerialization.jsonObject(with:JSONEncoder().encode(history))
        }
        let data=try ReplacementStore.execute(config:config,job:job,python:python,script:script,token:token)
        let result=try JSONDecoder().decode(BestPayload.self,from:data)
        try result.history.validate()
        if !reset,let old=histories[source]?.history {
            guard old.ranked==result.history.ranked,Set(old.tried).isSubset(of:Set(result.history.tried)) else{throw StudioError.invalid("Invalid history transition")}
        }
        var preview:ReplacementRecord?
        if let render=result.render {
            let r=ReplacementRecord(source:source,midi:midi,audio:"ReplacementJobs/"+job.lastPathComponent+"/preview.wav",font:render.font,preset:render.preset)
            let audio=try AVAudioFile(forReading:ReplacementStore.audioURL(r,project:project))
            guard audio.length==render.frames,render.frames>0 else{throw StudioError.invalid("Invalid automatic preview")}
            preview=r
        }
        if token.isCancelled{throw CancellationError()}
        let current=try AIJob.load(project:project)
        let latest=try AnalysisStore.load(project:project,stems:current)
        guard current?.active[stem]==source,latest[source]?.midiPath==midi else{throw StudioError.invalid("Source changed during matching")}
        histories[source]=BestTrackHistory(midi:midi,history:result.history)
        try RecoverableIndex.write(JSONEncoder().encode(histories),to:index(project))
        retained=preview != nil
        return BestOutcome(histories:histories,preview:preview)
    }
}
