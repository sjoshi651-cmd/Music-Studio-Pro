import Foundation
func check(_ condition:Bool,_ message:String)throws {if !condition{throw StudioError.invalid(message)}}
func reject(_ message:String,_ action:()throws->Void)throws{
    do{try action()}catch{return}
    throw StudioError.invalid(message)
}
let fm=FileManager.default
let root=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString).resolvingSymlinksInPath()
try fm.createDirectory(at:root,withIntermediateDirectories:true)
defer{try? fm.removeItem(at:root)}
func wave(_ url:URL,_ sample:Int16)throws{
    let frames=441
    var data=Data("RIFF".utf8)
    func le<T:FixedWidthInteger>(_ n:T){var v=n.littleEndian;withUnsafeBytes(of:&v){data.append(contentsOf:$0)}}
    le(UInt32(36+frames*4));data.append(Data("WAVEfmt ".utf8));le(UInt32(16));le(UInt16(1));le(UInt16(2));le(UInt32(44100));le(UInt32(176400));le(UInt16(4));le(UInt16(16))
    data.append(Data("data".utf8));le(UInt32(frames*4));for _ in 0..<frames*2{le(sample)}
    try fm.createDirectory(at:url.deletingLastPathComponent(),withIntermediateDirectories:true)
    try data.write(to:url)
}
var paths:[String:String]=[:]
for name in AIJob.baseNames{
    let path="AIJobs/fixture/"+name+".wav";paths[name]=path
    try wave(root.appendingPathComponent(path),1000)
}
let stems=StemResult(base:paths,active:paths)
try JSONEncoder().encode(stems).write(to:root.appendingPathComponent("ai-result.json"))
let source=paths["piano"]!,midi="AnalysisJobs/test/stem.mid"
let m=root.appendingPathComponent(midi)
try fm.createDirectory(at:m.deletingLastPathComponent(),withIntermediateDirectories:true)
try Data([77,84,104,100,0,0,0,6,0,0,0,1,3,192,77,84,114,107,0,0,0,4,0,255,47,0]).write(to:m)
var row=StemAnalysis();row.midiPath=midi;row.midi=MIDIResult(noteCount:1,bpm:120,key:"")
try JSONEncoder().encode([source:row]).write(to:root.appendingPathComponent("stem-analysis.json"))
func replacement(_ program:Int)throws->ReplacementRecord{
    let job=try ReplacementStore.makeDirectory(project:root)
    try wave(job.appendingPathComponent("preview.wav"),Int16(2000+program))
    return ReplacementRecord(source:source,midi:midi,audio:"ReplacementJobs/"+job.lastPathComponent+"/preview.wav",font:"fixture.sf2",preset:.init(name:"Piano",bank:0,program:program))
}
let old=try replacement(0),draft=try replacement(1)
let index=root.appendingPathComponent("replacements.json")
try JSONEncoder().encode([source:old]).write(to:index)
let legacy=try ReplacementStore.currentState(project:root)
try check(legacy.confirmed[source]==old && legacy.readyForFinalMix,"Legacy migration failed")
let job=try FinalMixStore.makeDirectory(project:root)
let initial=try FinalMixStore.render(project:root,job:job,token:JobCancellation(flag:job.appendingPathComponent("cancel")))
let staged=try ReplacementStore.stageDraft(draft,project:root)
try check(staged.drafts[source]==draft && staged.confirmed.isEmpty && !staged.readyForFinalMix,"Draft not exclusive")
try check(try ReplacementStore.currentState(project:root)==staged,"Draft not persistent")
try check(try FinalMixStore.load(project:root)==nil,"Stale mix survived draft")
try FinalMixStore.saveExcluded([source],project:root)
try reject("Excluded unconfirmed track allowed final mix"){_ = try FinalMixStore.snapshot(project:root)}
try reject("Unconfirmed export allowed"){try FinalMixStore.export(project:root,destination:root.deletingLastPathComponent().appendingPathComponent(UUID().uuidString+".wav"))}
let before=try Data(contentsOf:index)
let group=try MIDIGroupPlayback.inputs(project:root,selected:[source],previews:staged.drafts,choices:[:])
try check(group==[try ReplacementStore.audioURL(draft,project:root)],"Draft group not playable")
try check(try Data(contentsOf:index)==before,"Group changed confirmation")
try reject("Stale preview confirmed"){_ = try ReplacementStore.confirm(old,project:root)}
_ = try ReplacementStore.confirm(draft,project:root)
try check(try ReplacementStore.currentState(project:root).readyForFinalMix,"Confirmation did not unlock")
try FinalMixStore.saveExcluded([],project:root)
let restored=try ReplacementStore.restoreHistory(legacy,project:root)
try check(restored.confirmed.isEmpty && restored.drafts[source]==old && restored.needsRender==[source],"Undo did not invalidate approvals")
try reject("Undo allowed confirmation without re-render"){_ = try ReplacementStore.confirm(old,project:root)}
let fresh=try replacement(0)
_ = try ReplacementStore.stageDraft(fresh,project:root)
_ = try ReplacementStore.confirm(fresh,project:root)
let redo=try ReplacementStore.restoreHistory(staged,project:root)
try check(redo.needsRender==[source] && redo.drafts[source]==draft,"Redo invalidation failed")
_ = try ReplacementStore.keepOriginal(source,project:root)
try check(try ReplacementStore.currentState(project:root).readyForFinalMix,"Keep original did not unlock")
try check(try FinalMixStore.load(project:root)==nil,"Old final mix revived")
try check(fm.fileExists(atPath:root.appendingPathComponent(source).path) && fm.fileExists(atPath:root.appendingPathComponent(initial.audio).path),"Original or old mix deleted")
_ = try ReplacementStore.stageDraft(draft,project:root)
try JSONEncoder().encode([String:StemAnalysis]()).write(to:root.appendingPathComponent("stem-analysis.json"))
try check(try ReplacementStore.currentState(project:root).drafts.isEmpty,"Stale MIDI draft revived")
print("ANDROID_MAC_REPLACEMENT_PARITY PASS; legacy migration, persistent draft, confirmation, group, export gate, undo/redo, stale identity")
