import Foundation

public enum GroupAudioChoice:String, Hashable {
    case original, confirmed, preview
}

public enum GroupChoicePolicy {
    public static func resolve(explicit:GroupAudioChoice?,hasPreview:Bool,hasConfirmed:Bool)->GroupAudioChoice {
        explicit ?? (hasPreview ? .preview : (hasConfirmed ? .confirmed : .original))
    }
}
