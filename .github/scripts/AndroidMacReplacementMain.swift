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

let cache=root.appendingPathComponent("MIDICheckpoints/"+UUID().uuidString.lowercased()+"/"+String(repeating:"a",count:64))
try fm.createDirectory(at:cache,withIntermediateDirectories:true)
let checkpoint=cache.appendingPathComponent("000000001.npz")
try Data([1,2,3]).write(to:checkpoint)
let other=cache.appendingPathComponent("do-not-delete.mid")
try Data([4,5]).write(to:other)
let link=cache.appendingPathComponent("000000002.npz")
try fm.createSymbolicLink(at:link,withDestinationURL:other)
let pending=MIDIBatchCheckpoint(active:paths,sources:[source],bpm:120,key:"",initialMIDI:[:])
try MIDIBatchStore.save(pending,root:root)
let protected=try MIDICheckpointStorage.inventory(project:root)
try check(protected.count==1 && protected.bytes==3 && protected.pending,"Checkpoint inventory incorrect")
try reject("Pending batch cleanup allowed"){_ = try MIDICheckpointStorage.clearOrphans(project:root)}
try check(fm.fileExists(atPath:checkpoint.path),"Pending checkpoint lost")
try MIDIBatchStore.clear(root)
try check(try MIDICheckpointStorage.clearOrphans(project:root)==1,"Orphan cleanup failed")
try check(!fm.fileExists(atPath:checkpoint.path) && fm.fileExists(atPath:other.path) && fm.fileExists(atPath:link.path) && fm.fileExists(atPath:m.path),"Non-cache file deleted")
print("ANDROID_MAC_CHECKPOINT_STORAGE PASS")

_ = try ReplacementStore.keepOriginal(source,project:root)
let exportJob=try FinalMixStore.makeDirectory(project:root)
let approved=try FinalMixStore.render(project:root,job:exportJob,token:JobCancellation(flag:exportJob.appendingPathComponent("cancel")))
let dest=root.deletingLastPathComponent().appendingPathComponent(UUID().uuidString+".wav")
defer{try? fm.removeItem(at:dest)}
try FinalMixStore.export(project:root,destination:dest)
try check(try VerifiedExport.sha256(dest)==approved.sha256,"Verified export digest mismatch")
let beforeExport=try Data(contentsOf:dest)
try reject("Existing destination overwritten"){try FinalMixStore.export(project:root,destination:dest)}
try check(try Data(contentsOf:dest)==beforeExport,"Destination changed")
let cancelledDest=root.deletingLastPathComponent().appendingPathComponent(UUID().uuidString+".wav")
try reject("Cancelled export published"){try FinalMixStore.export(project:root,destination:cancelledDest,cancelled:{true})}
try check(!fm.fileExists(atPath:cancelledDest.path),"Cancelled file exists")
try reject("Private source overwritten"){try FinalMixStore.export(project:root,destination:root.appendingPathComponent(source))}
let approvedURL=try FinalMixStore.audioURL(approved,project:root)
var tampered=try Data(contentsOf:approvedURL)
tampered[44] ^= 1
try tampered.write(to:approvedURL)
try reject("Same-size WAV tampering not detected"){_ = try FinalMixStore.load(project:root)}
try reject("Tampered WAV exported"){try FinalMixStore.export(project:root,destination:cancelledDest)}
try check(!fm.fileExists(atPath:cancelledDest.path),"Tampered output published")
print("ANDROID_MAC_VERIFIED_EXPORT PASS")

let otherRequest=try SeparationStagePolicy.request(.other,active:paths,selected:["violin","piano","kick"],drumSelected:true,pendingMIDI:false)
try check(otherRequest.targets==["violin"] && !otherRequest.drums,"Other separation included unrelated targets")
let drumRequest=try SeparationStagePolicy.request(.drums,active:paths,selected:["violin"],drumSelected:false,pendingMIDI:false)
try check(drumRequest.targets.isEmpty && drumRequest.drums,"Drums separation included Other targets")
var complete=paths
complete.removeValue(forKey:"drums")
complete["kick"]="fixture/kick.wav";complete["drums_residual"]="fixture/drums_residual.wav"
try reject("Repeated drums separation allowed"){_ = try SeparationStagePolicy.request(.drums,active:complete,selected:[],drumSelected:false,pendingMIDI:false)}
try check(try SeparationStagePolicy.request(.other,active:complete,selected:["violin"],drumSelected:true,pendingMIDI:false)==otherRequest,"Other stage was blocked by completed Drums")
try reject("Pending batch allowed separation"){_ = try SeparationStagePolicy.request(.drums,active:paths,selected:[],drumSelected:false,pendingMIDI:true)}
try reject("Overlapping specialist group allowed"){_ = try SeparationStagePolicy.request(.other,active:paths,selected:["wind","flute"],drumSelected:false,pendingMIDI:false)}
try reject("No base allowed refinement"){_ = try SeparationStagePolicy.request(.other,active:nil,selected:["violin"],drumSelected:false,pendingMIDI:false)}
print("ANDROID_MAC_INDEPENDENT_SEPARATION PASS")
