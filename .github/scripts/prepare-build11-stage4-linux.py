"""Compile production Swift transactions on Linux with narrowly scoped platform adapters.
No Apple framework or native Mac result is inferred from this harness."""
import sys
from pathlib import Path
root=Path(sys.argv[1]);root.mkdir()
core=Path("macos/Sources/StudioCore")
def replace(s,a,b):
    assert a in s,a
    return s.replace(a,b)
def write(n,s):(root/n).write_text(s)
for n in ("RefinementOwnership.swift","Recovery.swift","PCMFinalMixer.swift","StemAnalysis.swift","MIDIBatchCheckpoint.swift","LibraryPreset.swift","GroupChoicePolicy.swift","MIDIGroupPlayback.swift","VerifiedExport.swift","DetectedInstrumentPolicy.swift","SeparationStagePolicy.swift"):
    write(n,(core/n).read_text())
s=(core/"AIJob.swift").read_text().replace("import AVFoundation\n","")
s=s[:s.index("    public static func run(source:")]+ "}\n"
s=replace(s,"var frames:AVAudioFramePosition?","var frames:Int64?")
s=replace(s,'let f=try AVAudioFile(forReading:url)\n                guard f.fileFormat.sampleRate==44100, f.fileFormat.channelCount==2, f.length>0, frames==nil || frames==f.length else {','let length=try PCMFinalMixer.frames(url)\n                guard length>0, frames==nil || frames==length else {')
s=replace(s,"frames=f.length","frames=length")
write("AIJob.swift",s)
s=(core/"StudioStore.swift").read_text()
write("SoundFontStore.swift","import Foundation\n"+s[s.index("public enum StudioError"):s.index("public struct SongProject")]+s[s.index("public struct InstalledSoundFont"):])
write("MDXModelStore.swift",(core/"MDXModelStore.swift").read_text().replace("import CryptoKit\n",""))
s=(core/"ReplacementStore.swift").read_text().replace("import AVFoundation\n","")
s=replace(s,'let original=try AVAudioFile(forReading:AIJob.safeFile(record.source,in:project))\n        let audio=try AVAudioFile(forReading:file)\n        guard audio.length==original.length,audio.length>0,audio.fileFormat.sampleRate==44100,audio.fileFormat.channelCount==2 else','let original=try PCMFinalMixer.frames(AIJob.safeFile(record.source,in:project))\n        let audio=try PCMFinalMixer.frames(file)\n        guard audio==original,audio>0 else')
s=replace(s,'let audio=try AVAudioFile(forReading:audioURL(record,project:project))\n        guard audio.length==result.frames','let audio=try PCMFinalMixer.frames(audioURL(record,project:project))\n        guard audio==result.frames')
write("ReplacementStore.swift",s)
s=(core/"BestInstrumentStore.swift").read_text().replace("import AVFoundation\n","")
s=replace(s,'let audio=try AVAudioFile(forReading:ReplacementStore.audioURL(r,project:project))\n            guard audio.length==render.frames','let audio=try PCMFinalMixer.frames(ReplacementStore.audioURL(r,project:project))\n            guard audio==render.frames')
write("BestInstrumentStore.swift",s)
write("FinalMix.swift",(core/"FinalMix.swift").read_text().replace("import AVFoundation\n",""))
# The SHA adapter uses Linux OpenSSL instead of Apple CryptoKit; same SHA-256 protocol.
(root/"COpenSSL").mkdir()
(root/"COpenSSL"/"module.modulemap").write_text('module COpenSSL [system] { header "/usr/include/openssl/sha.h" link "crypto" export * }\n')
write("SHA256.swift",'''import Foundation
import COpenSSL
struct SHA256 {
    private var context=SHA256_CTX()
    init(){precondition(SHA256_Init(&context)==1)}
    mutating func update(data:Data){
        let status=data.withUnsafeBytes{p in SHA256_Update(&context,p.baseAddress,p.count)}
        precondition(status==1)
    }
    mutating func finalize()->[UInt8]{
        var bytes=[UInt8](repeating:0,count:32)
        precondition(bytes.withUnsafeMutableBufferPointer{SHA256_Final($0.baseAddress,&context)}==1)
        return bytes
    }
}
''')
# Python wrapper only adapts the architecture guard in the test process.
engine=Path("macos/engine").resolve()
write("desktop_replacement_linux.py",f'''import sys,platform
from pathlib import Path
from unittest.mock import patch
sys.path.insert(0,{str(engine)!r})
import desktop_replacement,json
assert sys.platform=="linux"
path=Path(sys.argv[1])
with patch.object(platform,"machine",return_value="arm64"):
    desktop_replacement.run(json.loads(path.read_text()),path.parent)
''')
print("Prepared Swift portable adapters: canonical PCM validation, OpenSSL SHA-256, Linux worker architecture guard only")
