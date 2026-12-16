import Foundation

/// Local project UI choices. Old project.json files decode without this optional field.
public struct ProjectEditingState:Codable,Equatable {
    public var bpm:Double
    public var key:String
    public var selectedTargets:Set<String>
    public var useDrum:Bool
    public var originalGroup:Set<String>
    public var midiSelection:Set<String>
    public var midiGroup:Set<String>
    public var groupChoices:[String:GroupAudioChoice]
    public var detectedLabels:Set<String>? = nil
    public init(bpm:Double,key:String,selectedTargets:Set<String>,useDrum:Bool,originalGroup:Set<String>,midiSelection:Set<String>,midiGroup:Set<String>,groupChoices:[String:GroupAudioChoice]){
        self.bpm=bpm;self.key=key;self.selectedTargets=selectedTargets;self.useDrum=useDrum
        self.originalGroup=originalGroup;self.midiSelection=midiSelection;self.midiGroup=midiGroup;self.groupChoices=groupChoices
    }
    public func validated(active:Set<String>,midi:Set<String>,confirmed:Set<String>,previews:Set<String>,targets:Set<String>)->ProjectEditingState {
        var copy=self
        if !copy.bpm.isFinite || !(20...300).contains(copy.bpm){copy.bpm=120}
        copy.selectedTargets.formIntersection(targets)
        copy.originalGroup.formIntersection(active);copy.midiSelection.formIntersection(active)
        copy.midiGroup.formIntersection(midi.intersection(active))
        copy.groupChoices=copy.groupChoices.filter{source,choice in
            active.contains(source) && midi.contains(source) && (choice == .original || (choice == .confirmed && confirmed.contains(source)) || (choice == .preview && previews.contains(source)))
        }
        return copy
    }
}
