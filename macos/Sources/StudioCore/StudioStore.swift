import Foundation
import CryptoKit
import AVFoundation

public enum StudioError: LocalizedError {
    case invalid(String)
    public var errorDescription: String? { if case .invalid(let message) = self { return message }; return nil }
}

public struct SongProject: Codable, Identifiable, Equatable {
    public let id: UUID
    public var name: String
    public let sourceName: String
    public let audioFile: String
    public var modified: Date
    public var lastPreset: PresetSelection?
    public var replacementHistory: [String: [PresetSelection]]
    public var inspection:MusicEstimate? = nil
    public var originalIdentification:Identification? = nil
    public var editingState:ProjectEditingState? = nil
}

public struct PresetSelection: Codable, Equatable, Hashable {
    public let soundFont: String
    public let bank: Int
    public let program: Int
    public init(soundFont: String, bank: Int, program: Int) {
        self.soundFont = soundFont; self.bank = bank; self.program = program
    }
}

public struct AudioInfo {
    public let sampleRate: Double
    public let channels: UInt32
    public let seconds: Double
    public init(url: URL) throws {
        let file = try AVAudioFile(forReading: url)
        sampleRate = file.processingFormat.sampleRate
        channels = file.processingFormat.channelCount
        guard sampleRate > 0, file.length > 0 else { throw StudioError.invalid("Empty audio") }
        seconds = Double(file.length) / sampleRate
    }
}

public final class ProjectStore {
    private let root: URL
    private let fm = FileManager.default
    public init(root: URL) throws {
        self.root = root
        try fm.createDirectory(at: root, withIntermediateDirectories: true)
    }
    private func folder(_ id: UUID) -> URL { root.appendingPathComponent(id.uuidString, isDirectory: true) }
    public func importAudio(_ source: URL, name: String) throws -> SongProject {
        _ = try AudioInfo(url: source)
        let title = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty, title.count <= 100 else { throw StudioError.invalid("Enter a project name of 1–100 characters") }
        let ext = source.pathExtension.lowercased()
        guard ext.count <= 12, ext.allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber) }) else { throw StudioError.invalid("Invalid audio extension") }
        let p = SongProject(id: UUID(), name: title, sourceName: source.lastPathComponent,
            audioFile: ext.isEmpty ? "source.audio" : "source." + ext, modified: Date(),
            lastPreset: nil, replacementHistory: [:])
        let dir = folder(p.id)
        try fm.createDirectory(at: dir, withIntermediateDirectories: false)
        do {
            try fm.copyItem(at: source, to: dir.appendingPathComponent(p.audioFile))
            try save(p)
            return p
        } catch { try? fm.removeItem(at: dir); throw error }
    }
    public func audioURL(_ p: SongProject) throws -> URL {
        guard p.audioFile.hasPrefix("source."), !p.audioFile.contains("/"), !p.audioFile.contains("\\") else {
            throw StudioError.invalid("Invalid project audio path")
        }
        let dir = folder(p.id).resolvingSymlinksInPath()
        let file = dir.appendingPathComponent(p.audioFile)
        guard file.resolvingSymlinksInPath().deletingLastPathComponent().path == dir.path,
              (try file.resourceValues(forKeys: [.isRegularFileKey])).isRegularFile == true else {
            throw StudioError.invalid("Project audio missing or invalid")
        }
        return file
    }
    /// The validated local project folder, shared by the audio and project.json.
    /// Display this location rather than deriving a folder name from the title.
    public func projectDirectory(_ project: SongProject) throws -> URL {
        try audioURL(project).deletingLastPathComponent().standardizedFileURL
    }
    public func save(_ project: SongProject) throws {
        _ = try audioURL(project)
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        try RecoverableIndex.write(encoder.encode(project),to:folder(project.id).appendingPathComponent("project.json"))
    }
    /// A display-name edit keeps the existing project UUID and all of its assets.
    /// Use the same name byte limit and text rules as the portable manifest.
    public static func validatedProjectName(_ name: String) throws -> String {
        let title = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty, title.utf8.count <= 400,
              !title.unicodeScalars.contains(where: { $0.value < 32 || $0.value == 127 }) else {
            throw StudioError.invalid("Enter a project name (up to 400 UTF-8 bytes, without control characters).")
        }
        return title
    }
    public func saveNamed(_ project: SongProject, name: String, editingState: ProjectEditingState) throws -> SongProject {
        var saved = project
        saved.name = try Self.validatedProjectName(name)
        saved.editingState = editingState
        saved.modified = Date()
        try save(saved)
        return saved
    }
    public func load(_ id: UUID) throws -> SongProject {
        return try RecoverableIndex.read(folder(id).appendingPathComponent("project.json")) {data in
            let p=try JSONDecoder().decode(SongProject.self,from:data)
            guard p.id==id else{throw StudioError.invalid("Project identity mismatch")}
            _=try audioURL(p)
            return p
        }
    }
    public func bindCloudOwner(_ id:UUID,subject:String)throws{
        _=try load(id);try ProjectCloudOwner.bind(directory:folder(id),subject:subject)
    }
    public func importPortable(snapshot:URL,resolveFont:(String,URL?,Int,Int)throws->URL,cloudOwner:String?=nil,cancelled:()->Bool={false})throws->SongProject {
        try MacPortableImport.materialize(snapshot:snapshot,projectRoot:root,resolveFont:resolveFont,validateSource:{_ = try AudioInfo(url:$0)},cloudOwner:cloudOwner,cancelled:cancelled)
    }
    public func list() throws -> [SongProject] {
        try fm.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)
            .compactMap { UUID(uuidString: $0.lastPathComponent) }
            .compactMap { try? load($0) }
            .sorted { $0.modified > $1.modified }
    }
}

public struct InstalledSoundFont: Identifiable, Hashable {
    public var id: String { url.resolvingSymlinksInPath().standardizedFileURL.path }
    public let url: URL
    public let bytes: UInt64
    public var name: String { url.lastPathComponent }
}

public final class SoundFontStore {
    public static let maxBytes: UInt64 = 1_500_000_000
    public static let reservedSHA = "50297f0182d4b67f27069ef477986b4fbc9c35a44ed4a358216512ff7e96d42d"
    private let root: URL
    private let fm = FileManager.default
    public init(root: URL) throws {
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        // Foundation may enumerate /var as /private/var on macOS.
        // Resolve directory aliases before issuing installed-copy identifiers.
        self.root = root.resolvingSymlinksInPath().standardizedFileURL
    }
    public static func validateSize(_ size: UInt64) throws {
        guard size >= 12, size <= maxBytes else { throw StudioError.invalid("SoundFont must be between 12 bytes and 1.5 GB") }
    }
    public func list() throws -> [InstalledSoundFont] {
        guard let entries=fm.enumerator(at:root,includingPropertiesForKeys:[.isRegularFileKey,.isSymbolicLinkKey,.fileSizeKey],options:[.skipsHiddenFiles]) else{throw StudioError.invalid("Cannot enumerate SoundFonts")}
        return entries.compactMap { item -> InstalledSoundFont? in
                guard let url=item as? URL else{return nil}
                if (try? url.resourceValues(forKeys:[.isSymbolicLinkKey]).isSymbolicLink)==true{entries.skipDescendants();return nil}
                guard url.pathExtension.lowercased() == "sf2",
                    let v = try? url.resourceValues(forKeys: [.isRegularFileKey,.isSymbolicLinkKey,.fileSizeKey]),
                    v.isRegularFile == true, v.isSymbolicLink != true, let size = v.fileSize, size >= 12 else { return nil }
                return InstalledSoundFont(url: url, bytes: UInt64(size))
            }.sorted { $0.name.localizedStandardCompare($1.name) == .orderedAscending }
    }
    private static func safeName(_ value:String)throws->String {
        let name=value.trimmingCharacters(in:.whitespacesAndNewlines)
        guard !name.isEmpty,name != ".",name != "..",!name.hasPrefix("."),!name.contains("/"),!name.contains("\\"),!name.unicodeScalars.contains(where:{CharacterSet.controlCharacters.contains($0)}) else{throw StudioError.invalid("Invalid SoundFont name")}
        return String(name.prefix(100))
    }
    public func install(_ source: URL, name requested:String?=nil, subfolders:[String]=[], cancelled: () -> Bool = { false }) throws -> InstalledSoundFont {
        var destination=root
        for component in subfolders {
            destination=destination.appendingPathComponent(try Self.safeName(component),isDirectory:true)
            if !fm.fileExists(atPath:destination.path){try fm.createDirectory(at:destination,withIntermediateDirectories:false)}
            let attributes=try destination.resourceValues(forKeys:[.isDirectoryKey,.isSymbolicLinkKey])
            guard attributes.isDirectory==true,attributes.isSymbolicLink != true,destination.resolvingSymlinksInPath().path.hasPrefix(root.path+"/") else{throw StudioError.invalid("Invalid library subfolder")}
        }
        let sourceValues=try source.resourceValues(forKeys:[.isRegularFileKey,.isSymbolicLinkKey])
        guard sourceValues.isRegularFile==true,sourceValues.isSymbolicLink != true else{throw StudioError.invalid("Choose regular SF2 file")}
        guard source.pathExtension.lowercased() == "sf2" else { throw StudioError.invalid("Choose an SF2 SoundFont") }
        let size = UInt64(max(0, try source.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0))
        try Self.validateSize(size)
        let part = root.appendingPathComponent(UUID().uuidString + ".part")
        guard fm.createFile(atPath: part.path, contents: nil) else { throw StudioError.invalid("Cannot create SoundFont copy") }
        defer { try? fm.removeItem(at: part) }
        let input = try FileHandle(forReadingFrom: source); defer { try? input.close() }
        let output = try FileHandle(forWritingTo: part); defer { try? output.close() }
        let header = try input.read(upToCount: 12) ?? Data()
        guard header.count == 12, String(data: header.prefix(4), encoding: .ascii) == "RIFF",
              String(data: header.suffix(4), encoding: .ascii) == "sfbk" else { throw StudioError.invalid("Invalid SF2 header") }
        let riffSize = (0..<4).reduce(UInt64(0)) { $0 | UInt64(header[4+$1]) << (8*$1) }
        guard riffSize+8 == size else { throw StudioError.invalid("SF2 declared size mismatch") }
        var hash = SHA256(); hash.update(data: header)
        try output.write(contentsOf: header)
        var total: UInt64 = 12
        while let chunk = try input.read(upToCount: 1 << 20), !chunk.isEmpty {
            if cancelled() { throw CancellationError() }
            total += UInt64(chunk.count)
            try Self.validateSize(total)
            guard total <= size else { throw StudioError.invalid("SoundFont changed during import") }
            hash.update(data: chunk); try output.write(contentsOf: chunk)
        }
        guard total == size, !cancelled() else { throw StudioError.invalid("Incomplete SoundFont import") }
        try output.synchronize()
        let digest = hash.finalize().map { String(format: "%02x", $0) }.joined()
        let original = source.deletingPathExtension().lastPathComponent
        let normalized = original.lowercased().filter { $0.isLetter || $0.isNumber }
        let reserved = digest == Self.reservedSHA || normalized.contains("sscanindia")
        // Persist learned named identities even after uninstall or a renamed re-import.
        let registry = root.appendingPathComponent("reserved-identities.json")
        var known=Set<String>()
        if fm.fileExists(atPath:registry.path) {
            known=Set(try JSONDecoder().decode([String].self,from:Data(contentsOf:registry)))
        }
        if reserved {
            known.insert(digest)
            try JSONEncoder().encode(known.sorted()).write(to:registry,options:.atomic)
        }
        let label=try Self.safeName(requested ?? original)
        let named=label.lowercased().filter{$0.isLetter || $0.isNumber}
        let prefix = (reserved || known.contains(digest)) && !named.contains("sscanindia") ? "sscanindia-" : ""
        let name = prefix + label + "-" + String(UUID().uuidString.prefix(8)) + ".sf2"
        let target = destination.appendingPathComponent(name)
        try fm.moveItem(at: part, to: target)
        return InstalledSoundFont(url: target, bytes: total)
    }
    public func uninstallSelected(_ ids: Set<String>) -> (removed: Int, failed: [String]) {
        var removed = 0; var failures: [String] = []
        do {
            for font in try list() where ids.contains(font.id) {
                do { try fm.removeItem(at: font.url); removed += 1 }
                catch { failures.append(font.name + ": " + error.localizedDescription) }
            }
        } catch { failures.append(error.localizedDescription) }
        if removed + failures.count < ids.count { failures.append("One or more selections are no longer installed") }
        return (removed, failures)
    }
}

public enum StudioPaths {
    public static func root() throws -> URL {
        let base = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        return base.appendingPathComponent("Music Studio Pro Mac", isDirectory: true)
    }
}
