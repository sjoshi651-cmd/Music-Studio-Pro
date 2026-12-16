import Foundation

/// Stable stem ownership for existing 4/6-head projects and five-head MDX23C.
public enum RefinementOwnership {
    public static func parent(_ name:String)->String {
        let base:Set<String>=["bass","drums","other","vocals","guitar","piano"]
        if base.contains(name){return name}
        if name.hasSuffix("_residual") {return String(name.dropLast(9))}
        switch name {
        case "drums_refined","kick","snare","toms","hh","hi-hat","hihat","cymbals","ride","crash":return "drums"
        case "guitar_refined","acoustic-guitar","electric-guitar":return "guitar"
        case "vocal","vocals_refined","back-vocal","lead-vocal":return "vocals"
        case "bass_refined":return "bass"
        case "piano_refined","digital-piano":return "piano"
        default:return "other"
        }
    }
    public static func refined(_ parentName:String,active:[String:String])->Bool {
        active.keys.contains{ $0 != parentName && parent($0)==parentName }
    }
    public static func reset(_ parentName:String,active:[String:String],freshOriginal:String)->[String:String] {
        var result=active.filter{parent($0.key) != parentName}
        result[parentName]=freshOriginal
        return result
    }
}
