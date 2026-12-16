import Foundation
import AVFoundation

public struct StemResult: Codable, Equatable {
    public let base:[String:String]
    public let active:[String:String]
    public init(base:[String:String],active:[String:String]) { self.base=base;self.active=active }
}
public struct AIProgress: Codable {
    public let stage:String
    public let done:Int64
    public let total:Int64
    public let eta_seconds:Double
}
public final class JobCancellation: @unchecked Sendable {
    private let lock=NSLock()
    private var stopped=false
    private let flag:URL
    public init(flag:URL) { self.flag=flag }
    public var isCancelled:Bool { lock.lock();defer {lock.unlock()};return stopped }
    public func cancel() {
        lock.lock();stopped=true;lock.unlock()
        _=FileManager.default.createFile(atPath:flag.path,contents:Data())
    }
}

public enum AIJob {
    public static let baseNames=Set(["bass","drums","other","vocals","guitar","piano"])
    public static let targets = "accordion acoustic-guitar back-vocal banjo bass bassoon bells bowed_strings brass cello clarinet congas digital-piano dobro double-bass drums electric-guitar flute french-horn glockenspiel guitar harmonica harp harpsichord hh keys kick lead-vocal mandolin marimba oboe organ percussion piano saxophone sitar snare strings synth tambourine timpani toms triangle trombone trumpet tuba ukulele viola violin vocal wind wind-chimes woodwind".split(separator:" ").map(String.init).sorted()

    public static func safeFile(_ relative:String,in project:URL) throws -> URL {
        guard !relative.isEmpty, !relative.hasPrefix("/"), !relative.contains("\\"), !relative.split(separator:"/").contains("..") else {
            throw StudioError.invalid("Invalid stem path")
        }
        let root=project.resolvingSymlinksInPath().standardizedFileURL
        let url=root.appendingPathComponent(relative).resolvingSymlinksInPath().standardizedFileURL
        guard url.path.hasPrefix(root.path+"/AIJobs/"), url.pathExtension=="wav",
              (try url.resourceValues(forKeys:[.isRegularFileKey])).isRegularFile==true else {
            throw StudioError.invalid("Missing or invalid project stem")
        }
        return url
    }
    public static func validate(_ result:StemResult,project:URL) throws {
        guard Set(result.base.keys)==baseNames, !result.active.isEmpty else { throw StudioError.invalid("Incomplete separation result") }
        for name in result.active.keys {
            guard !name.isEmpty, name.utf8.allSatisfy({ (97...122).contains($0) || (48...57).contains($0) || $0==45 || $0==95 }) else {
                throw StudioError.invalid("Invalid stem name")
            }
        }
        var frames:AVAudioFramePosition?
        for paths in [result.base,result.active] {
            var seen=Set<String>()
            for path in paths.values {
                let url=try safeFile(path,in:project)
                guard seen.insert(url.path).inserted else {throw StudioError.invalid("Duplicate stem path")}
                let f=try AVAudioFile(forReading:url)
                guard f.fileFormat.sampleRate==44100, f.fileFormat.channelCount==2, f.length>0, frames==nil || frames==f.length else {
                    throw StudioError.invalid("Unaligned separation output")
                }
                frames=f.length
            }
        }
    }
    public static func load(project:URL) throws -> StemResult? {
        let url=project.appendingPathComponent("ai-result.json")
        guard FileManager.default.fileExists(atPath:url.path) else{return nil}
        return try RecoverableIndex.read(url) {data in
            let result=try JSONDecoder().decode(StemResult.self,from:data)
            try validate(result,project:project)
            return result
        }
    }

    /// Non-destructive reset: copy original PCM to a new identity so stale MIDI
    /// and replacement records cannot be revived when the parent returns.
    public static func resetRefinement(project:URL,parent:String) throws -> StemResult {
        guard ["other","drums"].contains(parent),let previous=try load(project:project),
              RefinementOwnership.refined(parent,active:previous.active),
              let original=previous.base[parent] else{throw StudioError.invalid("No completed refinement to reset")}
        let folder=try makeDirectory(project:project)
        var published=false
        defer{if !published{try? FileManager.default.removeItem(at:folder)}}
        let target=folder.appendingPathComponent(parent+".wav")
        try FileManager.default.copyItem(at:try safeFile(original,in:project),to:target)
        let fresh="AIJobs/"+folder.lastPathComponent+"/"+parent+".wav"
        let result=StemResult(base:previous.base,active:RefinementOwnership.reset(parent,active:previous.active,freshOriginal:fresh))
        try validate(result,project:project)
        guard try load(project:project)==previous else{throw StudioError.invalid("Active stems changed during reset")}
        try RecoverableIndex.write(JSONEncoder().encode(result),to:project.appendingPathComponent("ai-result.json"))
        published=true
        return result
    }

    public static func makeDirectory(project:URL) throws -> URL {
        let job=project.appendingPathComponent("AIJobs").appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at:job,withIntermediateDirectories:true)
        return job
    }
    public static func executeWorker(python:URL,script:URL,config:URL,job:URL,token:JobCancellation) throws {
        let fm=FileManager.default
        if token.isCancelled {throw CancellationError()}
        let logURL=job.appendingPathComponent("worker.log")
        guard fm.createFile(atPath:logURL.path,contents:nil) else {throw StudioError.invalid("Cannot create worker log")}
        let log=try FileHandle(forWritingTo:logURL)
        defer {try? log.close()}
        let process=Process()
        process.executableURL=python
        process.arguments=["-E","-s","-u",script.path,config.path]
        process.currentDirectoryURL=job
        process.standardOutput=log;process.standardError=log
        do {try process.run()}
        catch {throw StudioError.invalid("Could not start the configured Python worker. Check the executable and its permissions. "+error.localizedDescription)}
        process.waitUntilExit()
        if token.isCancelled {throw CancellationError()}
        guard process.terminationStatus==0 else {
            let reader=try FileHandle(forReadingFrom:logURL);defer{try? reader.close()}
            let size=try reader.seekToEnd();try reader.seek(toOffset:size>4096 ? size-4096:0)
            let message=String(decoding:try reader.readToEnd() ?? Data(),as:UTF8.self)
            let hint:String
            if process.terminationReason == .uncaughtSignal {
                hint="Worker terminated by a signal. Check free memory; try the baseline or memory-bounded CPU profile."
            } else if message.contains("checksum mismatch") || message.contains("pinned APK") {
                hint="Model integrity verification failed. Restore the exact verified assets; do not bypass checks."
            } else if message.contains("ModuleNotFoundError") || message.contains("ImportError") {
                hint="Python dependency unavailable. Check the configured ARM64 environment."
            } else if message.contains("Insufficient disk space") || message.contains("No space left") {
                hint="Free disk space before retrying."
            } else {hint="Check runtime configuration and retry the failed stage."}
            throw StudioError.invalid(hint+" (exit "+String(process.terminationStatus)+")\n"+message)
        }
    }
    public static func run(source:URL,project:URL,job:URL,python:URL,script:URL,assets:URL,
                           previous:StemResult?,targets:[String],drumsep:Bool,originalAPK:String,
                           token:JobCancellation,runtimeProfile:String="baseline",drumEngine:String="legacy",mdxModel:String="") throws -> StemResult {
        let fm=FileManager.default
        var success=false
        defer {if !success {try? fm.removeItem(at:job)}}
        guard fm.isExecutableFile(atPath:python.path),fm.fileExists(atPath:script.path) else {throw StudioError.invalid("Choose the configured ARM64 Python executable")}
        if token.isCancelled {throw CancellationError()}
        guard ["baseline","tuned"].contains(runtimeProfile) else {throw StudioError.invalid("Unknown CPU profile")}
        var config:[String:Any]=["runtime_profile":runtimeProfile,"mode":previous==nil ? "sw":"refine","project":project.path,"assets":assets.path,"targets":targets,"drumsep":drumsep,"original_apk":originalAPK,"drum_engine":drumEngine,"mdx_model":mdxModel]
        if let previous=previous {
            try validate(previous,project:project)
            config["base"]=previous.base
            config["active"]=previous.active
        } else {
            _=try CanonicalAudio.convert(source,to:job.appendingPathComponent("input.wav"),cancelled:{token.isCancelled})
        }
        if token.isCancelled {throw CancellationError()}
        let configURL=job.appendingPathComponent("job.json")
        try JSONSerialization.data(withJSONObject:config).write(to:configURL,options:.atomic)
        try executeWorker(python:python,script:script,config:configURL,job:job,token:token)
        let result=try JSONDecoder().decode(StemResult.self,from:Data(contentsOf:job.appendingPathComponent("result.json")))
        try validate(result,project:project)
        if token.isCancelled {throw CancellationError()}
        try RecoverableIndex.write(JSONEncoder().encode(result),to:project.appendingPathComponent("ai-result.json"))
        try? fm.removeItem(at:job.appendingPathComponent("input.wav"))
        success=true
        return result
    }
}
