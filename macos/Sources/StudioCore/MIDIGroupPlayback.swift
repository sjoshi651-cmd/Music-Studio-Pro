import Foundation

/// Resolve only active MIDI tracks; never write replacement or mix indexes.
public enum MIDIGroupPlayback {
    public static func inputs(project:URL,selected:Set<String>,previews:[String:ReplacementRecord],choices:[String:GroupAudioChoice]) throws -> [URL] {
        guard let stems=try AIJob.load(project:project),!selected.isEmpty,
              selected.isSubset(of:Set(stems.active.values)),selected.count<=128 else {
            throw StudioError.invalid("Select active MIDI tracks")
        }
        let analyses=try AnalysisStore.load(project:project,stems:stems)
        let confirmed=try ReplacementStore.load(project:project,stems:stems,analyses:analyses)
        return try selected.sorted().map {source in
            guard let midi=analyses[source]?.midiPath else {throw StudioError.invalid("Convert selected stems to MIDI first")}
            _=try AnalysisStore.midiURL(midi,project:project)
            let choice=GroupChoicePolicy.resolve(explicit:choices[source],hasPreview:previews[source] != nil,hasConfirmed:confirmed[source] != nil)
            if choice == .original {return try AIJob.safeFile(source,in:project)}
            guard let record=(choice == .preview ? previews[source] : confirmed[source]),
                  record.source==source,record.midi==midi else {throw StudioError.invalid("Selected replacement is stale or unavailable")}
            return try ReplacementStore.audioURL(record,project:project)
        }
    }
}
