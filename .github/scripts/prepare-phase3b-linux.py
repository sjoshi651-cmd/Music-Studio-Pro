"""Build isolated test package using actual Swift desktop code.
Only AVFoundation WAV inspection and native worker architecture guard are
adapted in temporary test copies. Production source remains unchanged.
"""
import sys
from pathlib import Path

root=Path(sys.argv[1]); root.mkdir()
sources=root/"Sources/StudioCore"; sources.mkdir(parents=True)
tests=root/"Tests/StudioCoreTests"; tests.mkdir(parents=True)
repo=Path.cwd()
core=repo/"macos/Sources/StudioCore"
for name in ("StemAnalysis.swift","Recovery.swift","PCMFinalMixer.swift","RefinementOwnership.swift"):
    (sources/name).write_text((core/name).read_text())
ai=(core/"AIJob.swift").read_text().replace("import AVFoundation\n","")
start=ai.index("    public static func run(source:")
ai=ai[:start]+"}\n"
ai=ai.replace("var frames:AVAudioFramePosition?","var frames:Int64?")
old="""                let f=try AVAudioFile(forReading:url)
                guard f.fileFormat.sampleRate==44100, f.fileFormat.channelCount==2, f.length>0, frames==nil || frames==f.length else {
                    throw StudioError.invalid("Unaligned separation output")
                }
                frames=f.length"""
new="""                let count=try PCMFinalMixer.frames(url)
                guard frames==nil || frames==count else {throw StudioError.invalid("Unaligned separation output")}
                frames=count"""
assert old in ai
(sources/"AIJob.swift").write_text(ai.replace(old,new))
(sources/"StudioError.swift").write_text("import Foundation\npublic enum StudioError:Error {case invalid(String)}\n")
test=(repo/".github/scripts/Phase3BDesktopAcceptanceTests.swift").read_text()
test=test.replace("import AVFoundation\n","").replace("import CryptoKit\n","").replace("->SHA256.Digest {SHA256.hash(data:try Data(contentsOf:url))}","->Data {try Data(contentsOf:url)}")
assert "CryptoKit" not in test and "SHA256" not in test
(tests/"Phase3BDesktopAcceptanceTests.swift").write_text(test)
(root/"Package.swift").write_text("""// swift-tools-version: 5.9
import PackageDescription
let package=Package(name:"Phase3BPortable",targets:[.target(name:"StudioCore"),.testTarget(name:"StudioCoreTests",dependencies:["StudioCore"])])
""")
worker=(repo/"macos/engine/desktop_transcription.py").read_text()
guard='platform.machine()=="arm64" and sys.version_info[:2]==(3,11)'
assert guard in worker
worker=worker.replace(guard,'sys.platform=="linux" and sys.version_info[:2]==(3,11)')
# Python worker is launched with -E, so PYTHONPATH does not apply. Explicit path
# is confined to the generated test copy, not the shipping worker.
worker=worker.replace("from desktop_job import atomic_json","sys.path.insert(0,"+repr(str(repo/"macos/engine"))+")\nfrom desktop_job import atomic_json")
(root/"desktop_transcription_linux.py").write_text(worker)
print("Portable acceptance package: actual AnalysisStore, recovery, process execution; canonical WAV adapter and Linux-only worker copy")
