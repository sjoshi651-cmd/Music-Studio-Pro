import Foundation
public struct LibraryPreset:Hashable,Identifiable {
    public let font:String
    public let preset:InstrumentPreset
    public init(font:String,preset:InstrumentPreset){self.font=font;self.preset=preset}
    public var id:String{font+"#"+preset.id}
    public var category:String {
        let n=preset.name.lowercased()
        if n.contains("piano") || n.contains("keys") || n.contains("organ"){return "🎹 Keys"}
        if n.contains("guitar") || n.contains("bass"){return "🎸 Guitar / Bass"}
        if n.contains("violin") || n.contains("cello") || n.contains("string") || n.contains("harp"){return "🎻 Strings"}
        if n.contains("flute") || n.contains("clarinet") || n.contains("sax") || n.contains("oboe"){return "🎷 Woodwind"}
        if n.contains("trumpet") || n.contains("brass") || n.contains("horn") || n.contains("trombone"){return "🎺 Brass"}
        if n.contains("drum") || n.contains("perc") || n.contains("bell") || n.contains("tabla"){return "🥁 Percussion"}
        if n.contains("synth") || n.contains("pad"){return "🎛 Synth"}
        return "🎵 Other"
    }
}
