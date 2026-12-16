import Foundation
public struct MIDIBatchCheckpoint:Codable {
    public let active:[String:String]
    public let sources:[String]
    public let bpm:Double
    public let key:String
    public let initialMIDI:[String:String]
    public init(active:[String:String],sources:[String],bpm:Double,key:String,initialMIDI:[String:String]){
        self.active=active;self.sources=sources;self.bpm=bpm;self.key=key;self.initialMIDI=initialMIDI
    }
    public func remaining(current:[String:StemAnalysis])->[String] {
        sources.filter{path in
            guard let row=current[path],let midi=row.midiPath,let info=row.midi else{return true}
            return midi==initialMIDI[path] || info.bpm != bpm || info.key != key
        }
    }
}
public enum MIDIBatchStore {
    public static func url(_ root:URL)->URL{root.appendingPathComponent("pending-midi-batch.json")}
    public static func load(_ root:URL,active:[String:String])throws->MIDIBatchCheckpoint? {
        guard FileManager.default.fileExists(atPath:url(root).path) else{return nil}
        let batch=try JSONDecoder().decode(MIDIBatchCheckpoint.self,from:Data(contentsOf:url(root)))
        guard batch.active==active,!batch.sources.isEmpty,Set(batch.sources).count==batch.sources.count,
              Set(batch.sources).isSubset(of:Set(active.values)),batch.bpm.isFinite,(20...300).contains(batch.bpm) else{throw StudioError.invalid("Saved MIDI batch no longer matches the active stems")}
        return batch
    }
    public static func save(_ batch:MIDIBatchCheckpoint,root:URL)throws {
        try JSONEncoder().encode(batch).write(to:url(root),options:.atomic)
    }
    public static func clear(_ root:URL)throws {
        if FileManager.default.fileExists(atPath:url(root).path){try FileManager.default.removeItem(at:url(root))}
    }
}
