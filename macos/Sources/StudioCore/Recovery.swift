import Foundation

/// Keep the latest successfully published metadata and one prior snapshot.
/// Recovery is attempted only for an existing unreadable/invalid primary, never for a missing index.
/// No audio, job folder, or invalid primary is deleted by this helper.
public enum RecoverableIndex {
    public static func backupURL(_ url:URL)->URL {
        url.appendingPathExtension("previous")
    }
    public static func write(_ data:Data,to url:URL) throws {
        let fm=FileManager.default
        // Never replace a valid recovery snapshot with malformed JSON.
        _=try JSONSerialization.jsonObject(with:data,options:[.fragmentsAllowed])
        if fm.fileExists(atPath:url.path) {
            let old=try Data(contentsOf:url)
            if (try? JSONSerialization.jsonObject(with:old,options:[.fragmentsAllowed])) != nil {
                try old.write(to:backupURL(url),options:.atomic)
            } else {
                try fm.copyItem(at:url,to:url.appendingPathExtension("damaged-"+UUID().uuidString))
            }
        }
        try data.write(to:url,options:.atomic)
    }
    public static func read<T>(_ url:URL,validate:(Data)throws->T)throws->T {
        do {return try validate(Data(contentsOf:url))}
        catch {
            let original=error
            let fm=FileManager.default
            guard fm.fileExists(atPath:url.path),fm.fileExists(atPath:backupURL(url).path) else{throw original}
            // Validate before publishing; do not overwrite a damaged index if the backup is stale.
            let data=try Data(contentsOf:backupURL(url))
            let value=try validate(data)
            let damaged=url.appendingPathExtension("damaged-"+UUID().uuidString)
            try fm.copyItem(at:url,to:damaged)
            try data.write(to:url,options:.atomic)
            return value
        }
    }
}

public enum StudioWorkflow {
    /// Validate the same mutually exclusive group/parent selections as the Python worker.
    public static func refinementProblem(_ targets:Set<String>,drumsep:Bool)->String? {
        guard targets.isSubset(of:Set(AIJob.targets)) else{return "Unknown specialist target."}
        let groups:[String:Set<String>]=[
            "bowed_strings":["cello","double-bass","viola","violin"],
            "strings":["bowed_strings","cello","double-bass","viola","violin","harp","banjo","dobro","mandolin","sitar","ukulele"],
            "brass":["french-horn","trombone","trumpet","tuba"],
            "keys":["accordion","harpsichord","organ","synth"],
            "percussion":["bells","congas","glockenspiel","marimba","tambourine","timpani","triangle","wind-chimes"],
            "woodwind":["bassoon","clarinet","flute","oboe","saxophone"],
            "wind":["woodwind","brass","bassoon","clarinet","flute","oboe","saxophone","french-horn","trombone","trumpet","tuba","harmonica"],
            "guitar":["acoustic-guitar","electric-guitar"],
            "vocal":["back-vocal","lead-vocal"],
            "piano":["digital-piano"],
            "drums":["hh","kick","snare","toms"]
        ]
        if drumsep && !targets.isDisjoint(with:["drums","hh","kick","snare","toms"]) {
            return "Choose DrumSep or drum specialist models, not both."
        }
        // Android validates disjoint leaf instruments, including two overlapping groups.
        let otherGroups:Set<String>=["bowed_strings","brass","keys","percussion","strings","wind","woodwind"]
        func leaves(_ target:String)->Set<String>{
            guard otherGroups.contains(target),let children=groups[target] else{return [target]}
            return children.reduce(into:Set<String>()){$0.formUnion(leaves($1))}
        }
        var seen=Set<String>()
        for target in targets.sorted(){
            let instruments=leaves(target)
            if !seen.isDisjoint(with:instruments){return "Overlapping specialist group or instrument: "+target}
            seen.formUnion(instruments)
        }
        for parent in groups.keys.sorted() where targets.contains(parent) {
            if let overlap=groups[parent]?.intersection(targets).sorted().first {
                return "Choose either "+parent+" or "+overlap+" to avoid overlapping tracks."
            }
        }
        return nil
    }
}
