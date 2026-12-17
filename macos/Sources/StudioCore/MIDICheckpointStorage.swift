import Foundation

public struct MIDICheckpointInventory:Equatable {
    public let count:Int
    public let bytes:UInt64
    public let pending:Bool
}

/// Per-project cache only. Never traverse symlinks or touch MIDI/audio/metadata.
public enum MIDICheckpointStorage {
    private static func candidates(_ project:URL)throws->[URL] {
        let root=project.resolvingSymlinksInPath().standardizedFileURL
        let cache=root.appendingPathComponent("MIDICheckpoints",isDirectory:true)
        let fm=FileManager.default
        guard fm.fileExists(atPath:cache.path) else{return []}
        func directory(_ url:URL)throws->Bool{
            let attrs=try url.resourceValues(forKeys:[.isDirectoryKey,.isSymbolicLinkKey])
            return attrs.isDirectory==true && attrs.isSymbolicLink != true && url.resolvingSymlinksInPath().path==url.standardizedFileURL.path
        }
        guard try directory(cache) else{throw StudioError.invalid("Invalid MIDI checkpoint directory")}
        var files=[URL]()
        for batch in try fm.contentsOfDirectory(at:cache,includingPropertiesForKeys:nil) {
            guard let id=UUID(uuidString:batch.lastPathComponent),id.uuidString.lowercased()==batch.lastPathComponent,try directory(batch) else{continue}
            for source in try fm.contentsOfDirectory(at:batch,includingPropertiesForKeys:nil) {
                guard source.lastPathComponent.range(of:"^[0-9a-f]{64}$",options:.regularExpression) != nil,try directory(source) else{continue}
                for file in try fm.contentsOfDirectory(at:source,includingPropertiesForKeys:nil) {
                    guard file.lastPathComponent.range(of:"^[0-9]{9}\\.npz$",options:.regularExpression) != nil else{continue}
                    let attrs=try file.resourceValues(forKeys:[.isRegularFileKey,.isSymbolicLinkKey])
                    if attrs.isRegularFile==true && attrs.isSymbolicLink != true && file.resolvingSymlinksInPath().path==file.standardizedFileURL.path{files.append(file)}
                }
            }
        }
        return files
    }
    public static func inventory(project:URL)throws->MIDICheckpointInventory{
        let files=try candidates(project)
        var bytes:UInt64=0
        for file in files{
            let size=try file.resourceValues(forKeys:[.fileSizeKey]).fileSize ?? 0
            bytes+=UInt64(max(0,size))
        }
        return .init(count:files.count,bytes:bytes,pending:FileManager.default.fileExists(atPath:MIDIBatchStore.url(project).path))
    }
    public static func clearOrphans(project:URL)throws->Int{
        let root=project.resolvingSymlinksInPath().standardizedFileURL
        let fm=FileManager.default
        guard !fm.fileExists(atPath:MIDIBatchStore.url(root).path) else{throw StudioError.invalid("Resume or discard the saved MIDI batch before clearing checkpoints")}
        var removed=0
        for file in try candidates(root){
            guard !fm.fileExists(atPath:MIDIBatchStore.url(root).path) else{throw StudioError.invalid("MIDI batch became active")}
            let attrs=try file.resourceValues(forKeys:[.isRegularFileKey,.isSymbolicLinkKey])
            guard attrs.isRegularFile==true,attrs.isSymbolicLink != true,file.resolvingSymlinksInPath().path==file.standardizedFileURL.path else{continue}
            try fm.removeItem(at:file);removed+=1
        }
        return removed
    }
}
