import Foundation
import CoreFoundation
#if canImport(CryptoKit)
import CryptoKit
#else
import COpenSSL
#endif

/// Common v1 manifest: references content, never device paths or cloud credentials.
/// Native project adapters must validate audio/MIDI formats before publishing local indexes.
public struct PortableProjectManifest {
    public let projectID:String
    public let revisionID:String
    public let assets:[String:Int64]
    public let data:Data

    public enum Invalid:LocalizedError {
        case field(String)
        public var errorDescription:String? {if case .field(let s)=self{return "Invalid portable project: "+s};return nil}
    }
    private static func check(_ condition:@autoclosure () throws -> Bool,_ label:String)throws{if try !condition(){throw Invalid.field(label)}}
    private static func obj(_ value:Any?,_ keys:Set<String>?=nil)throws->[String:Any]{
        guard let o=value as? [String:Any] else{throw Invalid.field("object")}
        if let keys=keys{try check(Set(o.keys)==keys,"unexpected or missing fields")}
        return o
    }
    private static func list(_ value:Any?,_ max:Int=4096)throws->[Any]{
        guard let a=value as? [Any],a.count<=max else{throw Invalid.field("array")}
        return a
    }
    private static func string(_ value:Any?,_ max:Int=512,_ empty:Bool=false)throws->String{
        guard let s=value as? String,s.utf8.count<=max,empty || !s.isEmpty,!s.unicodeScalars.contains(where:{$0.value<32 || $0.value==127}) else{throw Invalid.field("text")}
        return s
    }
    private static func match(_ value:Any?,_ pattern:String)throws->String{
        let s=try string(value)
        try check(s.range(of:pattern,options:.regularExpression) != nil,"identifier")
        return s
    }
    private static func uuid(_ value:Any?)throws->String{try match(value,"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")}
    private static func hash(_ value:Any?)throws->String{try match(value,"^[0-9a-f]{64}$")}
    private static func track(_ value:Any?)throws->String{try match(value,"^[a-z0-9][a-z0-9_-]{0,79}$")}
    private static func number(_ value:Any?,_ lo:Double,_ hi:Double)throws->Double{
        guard let n=value as? NSNumber,CFGetTypeID(n) != CFBooleanGetTypeID(),n.doubleValue.isFinite,(lo...hi).contains(n.doubleValue) else{throw Invalid.field("number")}
        return n.doubleValue
    }
    private static func integer(_ value:Any?,_ lo:Int64,_ hi:Int64)throws->Int64{
        let n=try number(value,Double(lo),Double(hi))
        try check(n.rounded(.towardZero)==n,"integer")
        return Int64(n)
    }
    private static func boolean(_ value:Any?)throws->Bool{
        guard let n=value as? NSNumber,CFGetTypeID(n)==CFBooleanGetTypeID() else{throw Invalid.field("boolean")}
        return n.boolValue
    }
    private static func nilValue(_ value:Any?)->Bool{value is NSNull}
    private static func strings(_ value:Any?,_ max:Int=256)throws->[String]{
        let a=try list(value,max).map{try string($0)}
        try check(Set(a).count==a.count,"duplicate entries")
        return a
    }
    private static let baseNames:Set<String>=["bass","drums","other","vocals","guitar","piano"]
    private static let targets=Set("accordion acoustic-guitar back-vocal banjo bass bassoon bells bowed_strings brass cello clarinet congas digital-piano dobro double-bass drums electric-guitar flute french-horn glockenspiel guitar harmonica harp harpsichord hh keys kick lead-vocal mandolin marimba oboe organ percussion piano saxophone sitar snare strings synth tambourine timpani toms triangle trombone trumpet tuba ukulele viola violin vocal wind wind-chimes woodwind".split(separator:" ").map(String.init))
    private static let drums:Set<String>=["kick","snare","toms","hh","hi-hat","hihat","cymbals","ride","crash"]
    private static func parent(_ n:String)->String{
        if baseNames.contains(n){return n}
        if n.hasSuffix("_residual"){return String(n.dropLast(9))}
        if n=="drums_refined" || drums.contains(n){return "drums"}
        if ["guitar_refined","acoustic-guitar","electric-guitar"].contains(n){return "guitar"}
        if ["vocal","vocals_refined","back-vocal","lead-vocal"].contains(n){return "vocals"}
        if n=="bass_refined"{return "bass"}
        if ["piano_refined","digital-piano"].contains(n){return "piano"}
        return "other"
    }
    public static func decode(_ data:Data)throws->PortableProjectManifest{
        try check(data.count<=4*1024*1024,"manifest size")
        let p=try obj(JSONSerialization.jsonObject(with:data),["format","version","projectId","revisionId","parents","modifiedMs","name","source","assets","inspection","hits","selectedInstruments","selectedTargets","useDrums","separation","tracks","pendingMidi","lastPreset","finalMix"])
        try check(try string(p["format"])=="music-studio-project","format")
        try check(try integer(p["version"],1,1)==1,"version")
        let id=try uuid(p["projectId"]),revision=try uuid(p["revisionId"])
        let parents=try list(p["parents"],2).map{try uuid($0)}
        try check(Set(parents).count==parents.count && !parents.contains(revision),"revision ancestry")
        _=try integer(p["modifiedMs"],0,9_007_199_254_740_991)
        _=try string(p["name"],400)
        let records=try obj(p["assets"]);try check(records.count<=4096,"asset count")
        var assets=[String:Int64](),used=Set<String>()
        for (k,v) in records{assets[try hash(k)]=try integer(v,1,9_007_199_254_740_991)}
        func blob(_ value:Any?)throws->String{
            let h=try hash(value);try check(assets[h] != nil,"missing asset "+h);used.insert(h);return h
        }
        let source=try obj(p["source"],["blob","name"])
        _=try blob(source["blob"])
        let sourceName=try string(source["name"],512)
        try check(!sourceName.contains("/") && !sourceName.contains("\\") && sourceName != "." && sourceName != "..","source filename")
        let inspection=try obj(p["inspection"],["bpm","key","estimatedBpm","estimatedKey","report"])
        _=try number(inspection["bpm"],20,300);_=try string(inspection["key"],128,true)
        if !nilValue(inspection["estimatedBpm"]){_=try number(inspection["estimatedBpm"],20,300)}
        if !nilValue(inspection["estimatedKey"]){_=try string(inspection["estimatedKey"],128,true)}
        _=try string(inspection["report"],4096,true)
        func hits(_ value:Any?)throws{
            for item in try list(value,128){
                let h=try obj(item,["model","label","score"]);_=try string(h["model"],128);_=try string(h["label"],256);_=try number(h["score"],0,1)
            }
        }
        try hits(p["hits"]);_=try strings(p["selectedInstruments"],256)
        try check(Set(try strings(p["selectedTargets"],53)).isSubset(of:targets),"unknown specialist")
        _=try boolean(p["useDrums"])
        func map(_ value:Any?)throws->[String:String]{
            let o=try obj(value);try check(o.count<=128,"track count")
            var result=[String:String]()
            for (k,v) in o{result[try track(k)]=try blob(v)}
            return result
        }
        var active=[String:String](),frames:Int64=0
        if !nilValue(p["separation"]){
            let sep=try obj(p["separation"],["frames","base","active"])
            frames=try integer(sep["frames"],1,1_073_741_812)
            let base=try map(sep["base"]);active=try map(sep["active"])
            try check(Set(base.keys)==baseNames && !active.isEmpty,"six base stems required")
            let names=targets.union(drums).union(baseNames).union(["bass_refined","drums_refined","guitar_refined","piano_refined","vocals_refined"]).union(baseNames.map{$0+"_residual"})
            try check(Set(active.keys).isSubset(of:names),"unknown stem")
            for n in baseNames{
                let children=active.keys.filter{$0 != n && parent($0)==n && !$0.hasSuffix("_residual")}
                if children.isEmpty{try check(active[n]==base[n] && active[n+"_residual"]==nil,"base/residual identity")}
                else{try check(active[n]==nil && active[n+"_residual"] != nil,"parent and refinement overlap")}
            }
        }
        func preset(_ value:Any?)throws->String{
            let r=try obj(value,["font","name","bank","program"])
            let font=try hash(r["font"]);if assets[font] != nil{used.insert(font)}
            _=try string(r["name"],256,true)
            let bank=try integer(r["bank"],0,16383),program=try integer(r["program"],0,127)
            try check(bank != 128,"percussion bank excluded")
            return font+":"+String(bank)+":"+String(program)
        }
        if !nilValue(p["lastPreset"]){_=try preset(p["lastPreset"])}
        let tracks=try obj(p["tracks"])
        try check(Set(tracks.keys)==Set(active.keys),"active track state mismatch")
        var ready=true,inputs=[String:String](),midiNames=Set<String>()
        for (name,value) in tracks{
            let t=try obj(value,["source","midi","hits","replacement","history","originalGroup","midiSelected","midiGroup","groupChoice","included"])
            let sourceHash=try blob(t["source"])
            try check(active[name]==sourceHash,"stale track source")
            let hasMIDI = !nilValue(t["midi"])
            if hasMIDI{
                let m=try obj(t["midi"],["blob","bpm","key","noteCount"])
                _=try blob(m["blob"]);_=try number(m["bpm"],20,300);_=try string(m["key"],128,true)
                if !nilValue(m["noteCount"]){_=try integer(m["noteCount"],0,Int64(Int32.max))}
                midiNames.insert(name)
            }
            try hits(t["hits"])
            let r=try obj(t["replacement"],["state","preset","audio","requiresRender"])
            let state=try string(r["state"]),needs=try boolean(r["requiresRender"])
            try check(["original","draft","confirmed"].contains(state),"replacement state")
            var audio=sourceHash
            if state=="original"{
                try check(nilValue(r["preset"]) && nilValue(r["audio"]) && !needs,"original choice")
            }else{
                try check(hasMIDI,"replacement without MIDI");_=try preset(r["preset"])
                if !nilValue(r["audio"]){audio=try blob(r["audio"])}
                try check(needs || !nilValue(r["audio"]),"missing replacement render")
                if state=="draft" || needs{ready=false}
            }
            let history=try obj(t["history"],["ranked","tried"])
            let ranked=try list(history["ranked"],24).map{try preset($0)}
            let tried=try strings(history["tried"],24)
            try check(Set(ranked).count==ranked.count && Set(tried).isSubset(of:Set(ranked)) && (hasMIDI || ranked.isEmpty),"best history")
            _=try boolean(t["originalGroup"]);_=try boolean(t["midiSelected"])
            let grouped=try boolean(t["midiGroup"]),choice=try string(t["groupChoice"])
            try check(!grouped || hasMIDI,"group without MIDI")
            try check(choice=="original" || (choice=="preview" && state=="draft") || (choice=="confirmed" && state=="confirmed"),"group choice")
            if try boolean(t["included"]){inputs[name]=audio}
        }
        if !nilValue(p["pendingMidi"]){
            let batch=try obj(p["pendingMidi"],["id","targets","bpm","key","initialMidi","checkpoints"])
            _=try uuid(batch["id"]);_=try number(batch["bpm"],20,300);_=try string(batch["key"],128,true)
            let selected=try map(batch["targets"])
            try check(!selected.isEmpty && selected.allSatisfy{active[$0.key]==$0.value},"stale batch")
            let initial=try map(batch["initialMidi"])
            try check(Set(initial.keys).isSubset(of:Set(selected.keys)),"initial MIDI outside batch")
            for value in try list(batch["checkpoints"],4096){
                let c=try obj(value,["track","source","blob","model","algorithm","format"])
                let name=try track(c["track"]),sourceHash=try hash(c["source"])
                try check(selected[name]==sourceHash,"stale checkpoint")
                _=try blob(c["blob"]);_=try hash(c["model"]);_=try hash(c["algorithm"]);_=try match(c["format"],"^[a-z0-9][a-z0-9_-]{0,79}$")
            }
        }
        if !nilValue(p["finalMix"]){
            let mix=try obj(p["finalMix"],["blob","frames","inputs"])
            let count=try integer(mix["frames"],1,1_073_741_812)
            let actual=try map(mix["inputs"])
            try check(ready && !inputs.isEmpty && count==frames && actual==inputs,"stale or unapproved mix")
            _=try blob(mix["blob"])
        }
        try check(used==Set(assets.keys),"unreferenced assets")
        let encoded=try JSONSerialization.data(withJSONObject:p,options:[.sortedKeys,.withoutEscapingSlashes])
        return .init(projectID:id,revisionID:revision,assets:assets,data:encoded)
    }
    public static func assetRelativePath(_ digest:String)throws->String{"blobs/"+(try hash(digest))}
    /// Verify all required files by length and streaming SHA, before any local project mutation.
    public func verifyAssets(in directory:URL,cancelled:()->Bool={false})throws{
        let root=directory.resolvingSymlinksInPath().standardizedFileURL
        for (digest,bytes) in assets.sorted(by:{$0.key<$1.key}){
            if cancelled(){throw CancellationError()}
            let file=root.appendingPathComponent(try Self.assetRelativePath(digest))
            let attrs=try file.resourceValues(forKeys:[.isRegularFileKey,.isSymbolicLinkKey,.fileSizeKey])
            try Self.check(file.resolvingSymlinksInPath().path==file.standardizedFileURL.path && attrs.isRegularFile==true && attrs.isSymbolicLink != true && Int64(attrs.fileSize ?? -1)==bytes,"asset size or path")
            let f=try FileHandle(forReadingFrom:file);defer{try? f.close()}
            #if canImport(CryptoKit)
            var h=SHA256()
            while let chunk=try f.read(upToCount:1024*1024),!chunk.isEmpty{if cancelled(){throw CancellationError()};h.update(data:chunk)}
            let actual=h.finalize().map{String(format:"%02x",$0)}.joined()
            #else
            var context=SHA256_CTX()
            try Self.check(SHA256_Init(&context)==1,"SHA initialization")
            while let chunk=try f.read(upToCount:1024*1024),!chunk.isEmpty{
                if cancelled(){throw CancellationError()}
                let ok=chunk.withUnsafeBytes{SHA256_Update(&context,$0.baseAddress,$0.count)}
                try Self.check(ok==1,"SHA update")
            }
            var result=[UInt8](repeating:0,count:32)
            let ok=result.withUnsafeMutableBufferPointer{SHA256_Final($0.baseAddress,&context)}
            try Self.check(ok==1,"SHA final")
            let actual=result.map{String(format:"%02x",$0)}.joined()
            #endif
            try Self.check(actual==digest,"asset SHA-256")
        }
    }
}
