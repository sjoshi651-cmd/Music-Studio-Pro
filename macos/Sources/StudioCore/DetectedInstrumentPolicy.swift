import Foundation

/// Android master detection-label routing; never audition the mixed Other stem.
public enum DetectedInstrumentPolicy {
    public static let individualOther:Set<String>=["accordion","banjo","bassoon","bells","cello","clarinet","congas","dobro","double-bass","flute","french-horn","glockenspiel","harmonica","harp","harpsichord","mandolin","marimba","oboe","organ","saxophone","sitar","synth","tambourine","timpani","triangle","trombone","trumpet","tuba","ukulele","viola","violin","wind-chimes"]
    public static let groupOther:Set<String>=["bowed_strings","brass","keys","percussion","strings","wind","woodwind"]
    public static var otherTargets:Set<String>{individualOther.union(groupOther)}
    private static let aliases:[String:String]=["drum":"drums","drum-kit":"drums","bass-guitar":"bass","snare-drum":"snare","bass-drum":"kick","kick-drum":"kick","cymbal":"cymbals","hi-hat":"hh","hihat":"hh","ride-cymbal":"ride","crash-cymbal":"crash","synthesizer":"synth","fiddle":"violin","contrabass":"double-bass","french-horn":"french-horn","electric-piano":"digital-piano","vocals":"vocal","singing":"vocal"]
    private static let base=["bass":"bass","drums":"drums","guitar":"guitar","piano":"piano","vocal":"vocals"]
    public static let drumNames:Set<String>=["kick","snare","toms","hh","cymbals","ride","crash"]
    public static func resolve(_ label:String,targets:Set<String>)->String?{
        let normalized=label.lowercased(with:Locale(identifier:"en_US_POSIX")).trimmingCharacters(in:.whitespacesAndNewlines).replacingOccurrences(of:"[ _]+",with:"-",options:.regularExpression)
        let key=aliases[normalized] ?? normalized
        if key=="bowed-strings"{return "bowed_strings"}
        return drumNames.contains(key) || targets.contains(key) ? key:nil
    }
    public static func selectOther(explicit:Set<String>,labels:Set<String>,targets:Set<String>,valid:(Set<String>)->Bool)->Set<String>{
        var selected=explicit
        let detected=Set(labels.compactMap{resolve($0,targets:targets)}).intersection(otherTargets)
        for target in detected.sorted(by:{a,b in
            let ag=groupOther.contains(a),bg=groupOther.contains(b)
            return ag==bg ? a<b : !ag
        }) {
            if !selected.contains(target) && valid(selected.union([target])){selected.insert(target)}
        }
        return selected
    }
    public static func audition(_ target:String,basePaths:[String:String],active:[String:String])->(path:String,combined:Bool)?{
        if drumNames.contains(target),let path=active[target]{return (path,false)}
        if ["ride","crash"].contains(target),let path=active["cymbals"]{return (path,true)}
        if let name=base[target],let path=basePaths[name]{return (path,false)}
        let refined=["bass","drums","other","vocals","guitar","piano"].contains(target) ? target+"_refined":target
        if target != "other",let path=active[refined]{return (path,false)}
        return nil
    }
}
