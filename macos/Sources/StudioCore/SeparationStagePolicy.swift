import Foundation

/// Android's three independent separation stages. Retain optional Mac advanced
/// direct-parent choices, but never replace a completed parent without reset.
public enum SeparationStage {case base,other,drums,advanced}
public struct SeparationRequest:Equatable {
    public let targets:[String]
    public let drums:Bool
    public var parents:Set<String>{
        var result=Set(targets.map{RefinementOwnership.parent($0)})
        if drums{result.insert("drums")}
        return result
    }
}
public enum SeparationStagePolicy {
    public static func request(_ stage:SeparationStage,active:[String:String]?,selected:Set<String>,drumSelected:Bool,pendingMIDI:Bool)throws->SeparationRequest {
        guard !pendingMIDI else{throw StudioError.invalid("Resume or discard saved MIDI batch before changing stems.")}
        if stage == .base{return .init(targets:[],drums:false)}
        guard let active=active else{throw StudioError.invalid("Separate the six main stems first.")}
        let request:SeparationRequest
        switch stage{
        case .base:return .init(targets:[],drums:false)
        case .other:request = .init(targets:selected.intersection(DetectedInstrumentPolicy.otherTargets).sorted(),drums:false)
        case .drums:request = .init(targets:[],drums:true)
        case .advanced:request = .init(targets:selected.sorted(),drums:drumSelected)
        }
        guard !request.targets.isEmpty || request.drums else{throw StudioError.invalid("Choose separation targets first.")}
        if stage == .other || stage == .drums {
            guard request.parents.allSatisfy({!RefinementOwnership.refined($0,active:active)}) else{throw StudioError.invalid("Reset the completed separation first.")}
        }
        // Existing advanced Mac controls stay available; they must not bypass the
        // reset requirement for the two Android-compatible parent stages.
        if stage == .advanced {
            guard request.parents.intersection(["other","drums"]).allSatisfy({!RefinementOwnership.refined($0,active:active)}) else{throw StudioError.invalid("Reset completed Other or Drums separation first.")}
        }
        if let problem=StudioWorkflow.refinementProblem(Set(request.targets),drumsep:request.drums){throw StudioError.invalid(problem)}
        return request
    }
}
