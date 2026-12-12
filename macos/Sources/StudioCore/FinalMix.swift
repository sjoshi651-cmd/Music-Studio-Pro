import Foundation
import AVFoundation

/// Two-pass bounded PCM16 stereo mixer. Never mutates source audio.
public enum PCMFinalMixer {
    private static func appendLE<T:FixedWidthInteger>(_ n:T,_ data:inout Data) {
        var x=n.littleEndian
        withUnsafeBytes(of:&x){data.append(contentsOf:$0)}
    }
    private static func header(_ frames:Int64)->Data {
        let bytes=UInt32(frames*4)
        var h=Data("RIFF".utf8);appendLE(bytes+36,&h)
        h.append(Data("WAVEfmt ".utf8));appendLE(UInt32(16),&h)
        appendLE(UInt16(1),&h);appendLE(UInt16(2),&h)
        appendLE(UInt32(44100),&h);appendLE(UInt32(176400),&h)
        appendLE(UInt16(4),&h);appendLE(UInt16(16),&h)
        h.append(Data("data".utf8));appendLE(bytes,&h)
        return h
    }
    public static func frames(_ url:URL) throws -> Int64 {
        let size=Int64(try url.resourceValues(forKeys:[.fileSizeKey]).fileSize ?? 0)
        guard size>=48,(size-44)%4==0,(size-44)/4<=(Int64(UInt32.max)-36)/4 else{throw StudioError.invalid("Invalid PCM WAV length")}
        let count=(size-44)/4
        let f=try FileHandle(forReadingFrom:url);defer{try? f.close()}
        guard try f.read(upToCount:44)==header(count) else{throw StudioError.invalid("Expected canonical stereo PCM16 WAV at 44.1 kHz")}
        return count
    }
    @discardableResult public static func render(inputs:[URL],output:URL,cancelled:()->Bool={false},progress:(Int64,Int64)->Void={_,_ in}) throws -> Double {
        guard !inputs.isEmpty,inputs.count<=128 else{throw StudioError.invalid("Select 1–128 active tracks")}
        let canonical=inputs.map{$0.resolvingSymlinksInPath().standardizedFileURL.path}
        guard Set(canonical).count==inputs.count,!canonical.contains(output.resolvingSymlinksInPath().standardizedFileURL.path) else{throw StudioError.invalid("Duplicate mix input")}
        let count=try frames(inputs[0])
        for input in inputs{guard try frames(input)==count else{throw StudioError.invalid("Unaligned mix input")}}
        let fm=FileManager.default
        guard !fm.fileExists(atPath:output.path) else{throw StudioError.invalid("Mix already exists")}
        let capacity=try output.deletingLastPathComponent().resourceValues(forKeys:[.volumeAvailableCapacityKey]).volumeAvailableCapacity
        if let capacity=capacity,Int64(capacity)<count*4+44+16*1024*1024 {throw StudioError.invalid("Insufficient disk space for WAV mix")}
        var handles:[FileHandle]=[]
        defer{for f in handles{try? f.close()}}
        for input in inputs{handles.append(try FileHandle(forReadingFrom:input))}
        let block=8192
        func walk(pass:Int,consume:([Int64])->Void)throws {
            for f in handles{try f.seek(toOffset:44)}
            var pos:Int64=0
            while pos<count {
                if cancelled(){throw CancellationError()}
                let n=Int(min(Int64(block),count-pos))
                var sum=[Int64](repeating:0,count:n*2)
                for f in handles {
                    if cancelled(){throw CancellationError()}
                    guard let pcm=try f.read(upToCount:n*4),pcm.count==n*4 else{throw StudioError.invalid("Truncated mix input")}
                    pcm.withUnsafeBytes{(raw:UnsafeRawBufferPointer) in
                        for i in 0..<sum.count {
                            let bits=UInt16(raw[i*2]) | (UInt16(raw[i*2+1])<<8)
                            sum[i]+=Int64(Int16(bitPattern:bits))
                        }
                    }
                }
                consume(sum)
                pos+=Int64(n);progress(Int64(pass)*count+pos,count*2)
            }
        }
        var peak:Int64=0
        try walk(pass:0){sum in for v in sum{peak=max(peak,abs(v))}}
        let scale=peak>29203 ? 29203/Double(peak):1.0
        let temp=output.deletingLastPathComponent().appendingPathComponent("mix-"+UUID().uuidString+".part")
        guard fm.createFile(atPath:temp.path,contents:nil) else{throw StudioError.invalid("Cannot create mix file")}
        defer{try? fm.removeItem(at:temp)}
        let writer=try FileHandle(forWritingTo:temp);defer{try? writer.close()}
        try writer.write(contentsOf:header(count))
        var failure:Error?
        try walk(pass:1){sum in
            if failure != nil{return}
            var data=Data();data.reserveCapacity(sum.count*2)
            for v in sum {
                let q=Int16(max(-32768,min(32767,Int(floor(Double(v)*scale+0.5)))))
                appendLE(UInt16(bitPattern:q),&data)
            }
            do{try writer.write(contentsOf:data)}catch{failure=error}
        }
        if let failure=failure{throw failure}
        if cancelled(){throw CancellationError()}
        try writer.synchronize();try writer.close()
        guard try frames(temp)==count else{throw StudioError.invalid("Incomplete mix output")}
        // Exclusive link publication: never overwrite a previous render.
        try fm.linkItem(at:temp,to:output)
        return scale
    }
}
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
        let replacements=try ReplacementStore.load(project:project,stems:stems,analyses:analyses)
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
        guard !record.tracks.isEmpty,try snapshot(project:project)==record.tracks else{return nil}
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
        guard try snapshot(project:project)==tracks else{throw StudioError.invalid("Tracks changed during mix")}
        let record=FinalMixRecord(tracks:tracks,audio:"MixJobs/"+job.lastPathComponent+"/mix.wav",frames:try PCMFinalMixer.frames(out),scale:scale)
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

/// Non-destructive MIDI audition, deliberately independent of export confirmation.
public enum MIDIGroupPreview {
    public static func inputs(project:URL,selected:Set<String>,pending:[String:ReplacementRecord])throws->[URL] {
        guard !selected.isEmpty,let stems=try AIJob.load(project:project),selected.isSubset(of:Set(stems.active.values)) else {throw StudioError.invalid("Select active MIDI tracks")}
        let analyses=try AnalysisStore.load(project:project,stems:stems)
        let confirmed=try ReplacementStore.load(project:project,stems:stems,analyses:analyses)
        return try selected.sorted().map {source in
            guard let midi=analyses[source]?.midiPath else {throw StudioError.invalid("Convert selected tracks to MIDI first")}
            if let record=pending[source] ?? confirmed[source] {
                guard record.source==source,record.midi==midi else {throw StudioError.invalid("Replacement preview is stale; render again")}
                return try ReplacementStore.audioURL(record,project:project)
            }
            return try AIJob.safeFile(source,in:project)
        }
    }
}
