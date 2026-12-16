import Foundation
import AVFoundation

public struct MixTrack:Codable,Equatable {
    public let name:String
    public let source:String
    public let audio:String
}
public struct FinalMixRecord:Codable,Equatable {
    public let tracks:[MixTrack]
    public let audio:String
    public let frames:Int64
    public let scale:Double
    public var replacementRevision:UUID? = nil
}
public enum FinalMixStore {
    private static func selectionURL(_ root:URL)->URL{root.appendingPathComponent("mix-excluded.json")}
    private static func indexURL(_ root:URL)->URL{root.appendingPathComponent("final-mix.json")}
    public static func excluded(project:URL,stems:StemResult?)throws->Set<String>{
        guard let stems=stems,FileManager.default.fileExists(atPath:selectionURL(project).path) else{return []}
        let saved=try JSONDecoder().decode(Set<String>.self,from:Data(contentsOf:selectionURL(project)))
        return saved.intersection(Set(stems.active.values))
    }
    public static func saveExcluded(_ excluded:Set<String>,project:URL)throws {
        guard let stems=try AIJob.load(project:project),excluded.isSubset(of:Set(stems.active.values)) else{throw StudioError.invalid("Invalid track selection")}
        try JSONEncoder().encode(excluded).write(to:selectionURL(project),options:.atomic)
    }
    public static func snapshot(project:URL)throws->[MixTrack] {
        guard let stems=try AIJob.load(project:project) else{throw StudioError.invalid("Separate audio first")}
        let analyses=try AnalysisStore.load(project:project,stems:stems)
        let replacementState=try ReplacementStore.loadState(project:project,stems:stems,analyses:analyses)
        guard replacementState.readyForFinalMix else{throw StudioError.invalid("Confirm every replacement or keep original before final mix")}
        let replacements=replacementState.confirmed
        let omit=try excluded(project:project,stems:stems)
        return stems.active.keys.sorted().compactMap{name in
            guard let source=stems.active[name],!omit.contains(source) else{return nil}
            return MixTrack(name:name,source:source,audio:replacements[source]?.audio ?? source)
        }
    }
    public static func audioURL(_ record:FinalMixRecord,project:URL)throws->URL{
        let parts=record.audio.split(separator:"/")
        guard parts.count==3,parts[0]=="MixJobs",UUID(uuidString:String(parts[1])) != nil,parts[2]=="mix.wav" else{throw StudioError.invalid("Invalid mix path")}
        let root=project.resolvingSymlinksInPath().standardizedFileURL
        let url=root.appendingPathComponent(record.audio).resolvingSymlinksInPath().standardizedFileURL
        guard url.path.hasPrefix(root.path+"/MixJobs/"),record.frames>0,record.scale.isFinite,(0...1).contains(record.scale),try PCMFinalMixer.frames(url)==record.frames else{throw StudioError.invalid("Invalid saved mix")}
        return url
    }
    public static func load(project:URL)throws->FinalMixRecord?{
        guard FileManager.default.fileExists(atPath:indexURL(project).path),try AIJob.load(project:project) != nil else{return nil}
        let record=try JSONDecoder().decode(FinalMixRecord.self,from:Data(contentsOf:indexURL(project)))
        let state=try ReplacementStore.currentState(project:project)
        guard state.readyForFinalMix,state.revision==record.replacementRevision,!record.tracks.isEmpty,try snapshot(project:project)==record.tracks else{return nil}
        _=try audioURL(record,project:project)
        return record
    }
    public static func makeDirectory(project:URL)throws->URL{
        let job=project.appendingPathComponent("MixJobs").appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at:job,withIntermediateDirectories:true)
        return job
    }
    public static func render(project:URL,job:URL,token:JobCancellation,progress:(Int64,Int64)->Void={_,_ in})throws->FinalMixRecord{
        var success=false
        defer{if !success{try? FileManager.default.removeItem(at:job)}}
        let replacementRevision=try ReplacementStore.currentState(project:project).revision
        let tracks=try snapshot(project:project)
        guard !tracks.isEmpty else{throw StudioError.invalid("Include at least one track")}
        let root=project.resolvingSymlinksInPath().standardizedFileURL
        let urls=try tracks.map{track->URL in
            if track.audio==track.source{return try AIJob.safeFile(track.source,in:project)}
            // Snapshot is built from validated confirmed replacement records only.
            let url=root.appendingPathComponent(track.audio).resolvingSymlinksInPath().standardizedFileURL
            guard url.path.hasPrefix(root.path+"/ReplacementJobs/") else{throw StudioError.invalid("Invalid replacement mix input")}
            return url
        }
        let out=job.appendingPathComponent("mix.wav")
        let scale=try PCMFinalMixer.render(inputs:urls,output:out,cancelled:{token.isCancelled},progress:progress)
        if token.isCancelled{throw CancellationError()}
        guard try ReplacementStore.currentState(project:project).revision==replacementRevision,try snapshot(project:project)==tracks else{throw StudioError.invalid("Tracks changed during mix")}
        let record=FinalMixRecord(tracks:tracks,audio:"MixJobs/"+job.lastPathComponent+"/mix.wav",frames:try PCMFinalMixer.frames(out),scale:scale,replacementRevision:replacementRevision)
        _=try audioURL(record,project:project)
        try JSONEncoder().encode(record).write(to:indexURL(project),options:.atomic)
        success=true;return record
    }
    public static func export(project:URL,destination:URL)throws{
        guard let record=try load(project:project) else{throw StudioError.invalid("Render the current mix before exporting")}
        let source=try audioURL(record,project:project)
        let fm=FileManager.default
        let target=destination.resolvingSymlinksInPath().standardizedFileURL
        let root=project.resolvingSymlinksInPath().standardizedFileURL
        guard !target.path.hasPrefix(root.path+"/"),target.pathExtension.lowercased()=="wav" else{throw StudioError.invalid("Choose a WAV outside the private project")}
        let temp=target.deletingLastPathComponent().appendingPathComponent("mix-export-"+UUID().uuidString+".part")
        defer{try? fm.removeItem(at:temp)}
        try fm.copyItem(at:source,to:temp)
        guard try PCMFinalMixer.frames(temp)==record.frames else{throw StudioError.invalid("Incomplete WAV copy")}
        if fm.fileExists(atPath:target.path){_ = try fm.replaceItemAt(target,withItemAt:temp)}
        else{try fm.moveItem(at:temp,to:target)}
    }
}
