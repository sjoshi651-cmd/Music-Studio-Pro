import Foundation
#if canImport(CryptoKit)
import CryptoKit
#endif

/// Streaming SHA-256 and new-file-only export. No original or existing destination is replaced.
public enum VerifiedExport {
    public static func sha256(_ file:URL,cancelled:()->Bool={false})throws->String {
        let handle=try FileHandle(forReadingFrom:file)
        defer{try? handle.close()}
        var hash=SHA256()
        while let data=try handle.read(upToCount:65536),!data.isEmpty{
            if cancelled(){throw CancellationError()}
            hash.update(data:data)
        }
        if cancelled(){throw CancellationError()}
        return hash.finalize().map{String(format:"%02x",$0)}.joined()
    }
    public static func copy(source:URL,destination:URL,expectedSHA:String,protectedRoot:URL,extension ext:String,cancelled:()->Bool={false},validate:()throws->Void={})throws{
        let fm=FileManager.default
        let parent=destination.deletingLastPathComponent().resolvingSymlinksInPath().standardizedFileURL
        let target=parent.appendingPathComponent(destination.lastPathComponent)
        let root=protectedRoot.resolvingSymlinksInPath().standardizedFileURL
        guard target.path != root.path,!target.path.hasPrefix(root.path+"/"),
              target.pathExtension.lowercased()==ext,
              !fm.fileExists(atPath:target.path),
              (try? fm.destinationOfSymbolicLink(atPath:target.path))==nil else{throw StudioError.invalid("Choose a new export file outside the private project; existing files are protected")}
        let temp=parent.appendingPathComponent(".studio-export-"+UUID().uuidString+".part")
        guard fm.createFile(atPath:temp.path,contents:nil) else{throw StudioError.invalid("Cannot create export file")}
        defer{try? fm.removeItem(at:temp)}
        let input=try FileHandle(forReadingFrom:source);defer{try? input.close()}
        let output=try FileHandle(forWritingTo:temp);defer{try? output.close()}
        var hash=SHA256()
        while let chunk=try input.read(upToCount:65536),!chunk.isEmpty{
            if cancelled(){throw CancellationError()}
            hash.update(data:chunk);try output.write(contentsOf:chunk)
        }
        try output.synchronize();try output.close()
        let digest=hash.finalize().map{String(format:"%02x",$0)}.joined()
        guard digest==expectedSHA,try sha256(temp,cancelled:cancelled)==expectedSHA else{throw StudioError.invalid("Export checksum mismatch; render again")}
        if cancelled(){throw CancellationError()}
        try validate()
        guard !fm.fileExists(atPath:target.path),(try? fm.destinationOfSymbolicLink(atPath:target.path))==nil else{throw StudioError.invalid("Export destination already exists")}
        try fm.moveItem(at:temp,to:target)
    }
}
