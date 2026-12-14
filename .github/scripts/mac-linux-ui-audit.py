"""Static source assertions, not SwiftUI execution or audio-device testing."""
from pathlib import Path
ui=Path("macos/Sources/MusicStudioPro/MusicStudioPro.swift").read_text()
resolver=Path("macos/Sources/StudioCore/MIDIGroupPlayback.swift").read_text()
def check(label, condition):
    if not condition:
        raise AssertionError(label)
    print("PASS",label)
check("UI and backend share selection policy", "GroupChoicePolicy.resolve(explicit:groupChoices[path]" in ui and "GroupChoicePolicy.resolve(explicit:choices[source]" in resolver)
check("active selection guard", "selected.isSubset(of:Set(stems.active.values))" in resolver)
check("stale replacement guard", "record.source==source,record.midi==midi" in resolver)
check("playback wired to aligned mixer", "PCMFinalMixer.render(inputs:inputs,output:out,cancelled:{token.isCancelled})" in ui)
check("pause and resume bindings", 'Button("Pause Group"){pausePlayback()}' in ui and 'Button("Resume Group"){resumePlayback()}' in ui)
check("stop binding and cancellation", 'Button("Stop Group"){stopGroup()}' in ui and "groupPreparationToken?.cancel()" in ui)
check("completion cleanup", ".task(id:groupDirectory)" in ui and 'stopGroup();status="Group playback ended."' in ui)
check("preview is not confirmed by resolver", "ReplacementStore.confirm(" not in resolver)
print("Static audit only: no GUI, AVAudioPlayer, physical CoreML or cache performance verified")
