import Foundation

/// Native bridge for the private Drive worker. Credentials are passed through
/// anonymous stdin only. Worker output is limited to non-secret quota/revision metadata.
public enum ProjectDriveStorage {
    public struct Quota:Decodable,Sendable {public let limit:Int64?;public let usage:Int64}
    public struct Revision:Decodable,Equatable,Sendable {public let projectId:String;public let revisionId:String}
    public struct CatalogEntry:Decodable,Equatable,Sendable,Identifiable {public let projectId:String;public let revisionId:String;public let name:String;public let modifiedMs:Int64;public var id:String{projectId+":"+revisionId}}
    private struct Reply<T:Decodable>:Decodable {let ok:Bool;let result:T?;let error:String?}
    // A Drive failure does not establish that the user's saved project is invalid.
    private struct DriveFailure: LocalizedError {
        let reason: String
        var errorDescription: String? { reason }
    }
    private static func run<T:Decodable>(_ type:T.Type,session:ProjectGoogleSession,python:URL,script:URL,cancelFlag:URL,config:[String:Any])throws->T{
        guard FileManager.default.isExecutableFile(atPath:python.path),FileManager.default.fileExists(atPath:script.path) else{throw DriveFailure(reason:"Missing Drive worker or runtime")}
        if FileManager.default.fileExists(atPath:cancelFlag.path){throw CancellationError()}
        var cfg=config;cfg["email"]=session.email;cfg["token"]=try session.token();cfg["cancel"]=cancelFlag.path
        let data=try JSONSerialization.data(withJSONObject:cfg)
        let p=Process(),input=Pipe(),output=Pipe()
        p.executableURL=python;p.arguments=[script.path];p.standardInput=input;p.standardOutput=output;p.standardError=FileHandle.nullDevice
        try p.run()
        try input.fileHandleForWriting.write(contentsOf:data);try input.fileHandleForWriting.close()
        let result=output.fileHandleForReading.readDataToEndOfFile();p.waitUntilExit()
        if FileManager.default.fileExists(atPath:cancelFlag.path){throw CancellationError()}
        let fallback="Google Drive could not finish this request. Check Drive Storage and reconnect the project account."
        guard result.count<=4*1024*1024,let reply=try? JSONDecoder().decode(Reply<T>.self,from:result) else{
            throw DriveFailure(reason:"No valid response from the Drive worker. Check the Python runtime in AI Engines.")
        }
        let safeErrors: Set<String> = [
            "Invalid Drive response", "Invalid identifier", "Untrusted Drive endpoint", "Google session expired",
            "Drive permission or quota denied", "Drive temporarily unavailable", "Drive account mismatch",
            "Cannot reach Google Drive. Check the connection and retry.", "Non-private or unexpected object",
            "Duplicate project folders", "Duplicate immutable object", "Drive metadata identity mismatch",
            "Drive object is not a stored binary file", "Drive SHA-256 metadata unavailable", "Cloud SHA-256 mismatch",
            "Drive size metadata unavailable", "Cloud file size mismatch", "Incomplete upload acknowledgement",
            "Local checksum mismatch", "Not enough Drive storage", "Cloud catalog exceeds 200 revisions",
            "Invalid download range", "Downloaded checksum mismatch", "Missing cloud asset"
        ]
        guard p.terminationStatus==0,reply.ok,let value=reply.result else{
            let reason=reply.error.flatMap{safeErrors.contains($0) ? $0 : nil} ?? fallback
            throw DriveFailure(reason:reason)
        }
        return value
    }
    public static func quota(session:ProjectGoogleSession,python:URL,script:URL,cancelFlag:URL)throws->Quota{
        let q=try run(Quota.self,session:session,python:python,script:script,cancelFlag:cancelFlag,config:["mode":"quota"])
        guard q.usage>=0,q.limit==nil || q.limit!>=0 else{throw PortableProjectManifest.Invalid.field("Invalid Drive quota")}
        return q
    }
    public static func revisions(session:ProjectGoogleSession,python:URL,script:URL,cancelFlag:URL)throws->[Revision]{
        try run([Revision].self,session:session,python:python,script:script,cancelFlag:cancelFlag,config:["mode":"list"])
    }
    public static func catalog(session:ProjectGoogleSession,python:URL,script:URL,cancelFlag:URL)throws->[CatalogEntry]{
        let rows=try run([CatalogEntry].self,session:session,python:python,script:script,cancelFlag:cancelFlag,config:["mode":"catalog"])
        guard rows.count<=200,Set(rows.map{$0.id}).count==rows.count,rows.allSatisfy({UUID(uuidString:$0.projectId) != nil && UUID(uuidString:$0.revisionId) != nil && !$0.name.isEmpty && $0.name.utf8.count<=400 && $0.modifiedMs>=0 && $0.modifiedMs<=9_007_199_254_740_991}) else{throw PortableProjectManifest.Invalid.field("Invalid cloud catalog")}
        return rows
    }
    public static func publish(snapshot:URL,session:ProjectGoogleSession,python:URL,script:URL,cancelFlag:URL)throws->Revision{
        let m=try PortableProjectManifest.decode(Data(contentsOf:snapshot.appendingPathComponent("manifest.json")))
        try m.verifyAssets(in:snapshot,cancelled:{FileManager.default.fileExists(atPath:cancelFlag.path)})
        let r=try run(Revision.self,session:session,python:python,script:script,cancelFlag:cancelFlag,config:["mode":"publish","snapshot":snapshot.resolvingSymlinksInPath().path])
        guard r.projectId==m.projectID,r.revisionId==m.revisionID else{throw PortableProjectManifest.Invalid.field("Drive revision mismatch")}
        return r
    }
    public static func download(project:String,revision:String,snapshot:URL,session:ProjectGoogleSession,python:URL,script:URL,cancelFlag:URL)throws->PortableProjectManifest{
        guard !FileManager.default.fileExists(atPath:snapshot.path) else{throw PortableProjectManifest.Invalid.field("Snapshot destination exists")}
        let work=snapshot.deletingLastPathComponent().resolvingSymlinksInPath().appendingPathComponent(".drive-verified-"+UUID().uuidString)
        defer{try? FileManager.default.removeItem(at:work)}
        let r=try run(Revision.self,session:session,python:python,script:script,cancelFlag:cancelFlag,config:["mode":"download","project":project,"revision":revision,"snapshot":work.path])
        let m=try PortableProjectManifest.decode(Data(contentsOf:work.appendingPathComponent("manifest.json")))
        guard r.projectId==project,r.revisionId==revision,m.projectID==project,m.revisionID==revision else{throw PortableProjectManifest.Invalid.field("Drive revision mismatch")}
        try m.verifyAssets(in:work,cancelled:{FileManager.default.fileExists(atPath:cancelFlag.path)})
        if FileManager.default.fileExists(atPath:cancelFlag.path){throw CancellationError()}
        try FileManager.default.moveItem(at:work,to:snapshot)
        return m
    }
}
