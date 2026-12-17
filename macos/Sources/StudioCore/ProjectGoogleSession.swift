import Foundation

/// A separate process-memory-only project session. The worker returns its
/// token through a private pipe, never through a job file, log or command line.
public struct ProjectGoogleSession:Decodable,Sendable,CustomStringConvertible{
    public let subject:String
    public let email:String
    private let accessToken:String
    private let expiresAtMs:Int64
    public var description:String{"ProjectGoogleSession(redacted)"}
    public var active:Bool{expiresAtMs>Int64(Date().timeIntervalSince1970*1000)}
    public func token()throws->String{
        guard active else{throw PortableProjectManifest.Invalid.field("Google session expired; sign in again")}
        return accessToken
    }
    public static func decode(_ data:Data,expected:String,now:Int64=Int64(Date().timeIntervalSince1970*1000))throws->ProjectGoogleSession{
        guard data.count<=16384 else{throw PortableProjectManifest.Invalid.field("Google session response")}
        let value=try JSONDecoder().decode(Self.self,from:data)
        guard value.subject.range(of:"^[A-Za-z0-9_-]{1,255}$",options:.regularExpression) != nil,
              value.email.count<=320,value.email.contains("@"),value.email.caseInsensitiveCompare(expected.trimmingCharacters(in:.whitespacesAndNewlines)) == .orderedSame,
              !value.email.unicodeScalars.contains(where:{CharacterSet.whitespacesAndNewlines.contains($0) || CharacterSet.controlCharacters.contains($0)}),
              !value.accessToken.isEmpty,value.accessToken.utf8.count<=8192,!value.accessToken.unicodeScalars.contains(where:{CharacterSet.whitespacesAndNewlines.contains($0) || CharacterSet.controlCharacters.contains($0)}),
              value.expiresAtMs>now,value.expiresAtMs-now<=2700*1000 else{throw PortableProjectManifest.Invalid.field("Google account or session mismatch")}
        return value
    }
    public static func authorize(python:URL,script:URL,client:URL,expected:String,cancelFlag:URL)throws->ProjectGoogleSession{
        guard FileManager.default.isExecutableFile(atPath:python.path),FileManager.default.fileExists(atPath:script.path) else{throw PortableProjectManifest.Invalid.field("Configure Python runtime")}
        let config=try JSONSerialization.data(withJSONObject:["client":client.path,"expected":expected,"cancel":cancelFlag.path])
        let process=Process(),input=Pipe(),output=Pipe()
        process.executableURL=python;process.arguments=[script.path];process.standardInput=input;process.standardOutput=output
        process.standardError=FileHandle.nullDevice
        try process.run()
        try input.fileHandleForWriting.write(contentsOf:config);try input.fileHandleForWriting.close()
        let data=output.fileHandleForReading.readDataToEndOfFile()
        process.waitUntilExit()
        if FileManager.default.fileExists(atPath:cancelFlag.path){throw CancellationError()}
        guard process.terminationStatus==0 else{throw PortableProjectManifest.Invalid.field("Google authorization failed, declined or account mismatch; check Desktop client configuration")}
        return try decode(data,expected:expected)
    }
}
