import Foundation
func check(_ ok:Bool,_ message:String)throws {if !ok{throw StudioError.invalid(message)}}
let args=CommandLine.arguments
let fixture=URL(fileURLWithPath:args[1]).resolvingSymlinksInPath()
let python=URL(fileURLWithPath:args[2]),script=URL(fileURLWithPath:args[3]),helper=URL(fileURLWithPath:args[4])
let fm=FileManager.default,root=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString).resolvingSymlinksInPath()
try fm.createDirectory(at:root,withIntermediateDirectories:true)
defer{try? fm.removeItem(at:root)}
let sf=fixture.appendingPathComponent("assets/soundfonts/GeneralUser-GS.sf2"),assets=fixture.appendingPathComponent("assets"),apk=fixture.appendingPathComponent("original.apk").path
let storage=root.appendingPathComponent("Models")
let model=try MDXModelStore.restore(source:fixture.appendingPathComponent(MDXModelStore.filename),folder:storage)
try MDXModelStore.verify(model)
try check(try MDXModelStore.restore(source:model,folder:storage)==model,"Restore not idempotent")
let bad=root.appendingPathComponent("bad.onnx");try Data([1,2,3]).write(to:bad)
do{try MDXModelStore.verify(bad);fatalError("Bad model accepted")}catch{}
print("PASS actual Swift model storage and checksum (OpenSSL adapter)")
let fontRoot=root.appendingPathComponent("Fonts"),store=try SoundFontStore(root:fontRoot)
let installed=try store.install(sf,name:"Piano Bank",subfolders:["Keys","Library"])
let reserved=try store.install(fixture.appendingPathComponent("SSCANINDIA-fixture.sf2"),name:"Renamed",subfolders:["Reserved","Nested"])
try check(reserved.name.contains("sscanindia"),"Reserved name lost")
try check(Set(try store.list().map(\.id))==Set([installed.id,reserved.id]),"Nested list failed")
let symlink=root.appendingPathComponent("Fonts/Escape")
try fm.createSymbolicLink(at:symlink,withDestinationURL:fixture)
do{_ = try store.install(sf,subfolders:["Escape"]);fatalError("Symlink escaped library")}catch{}
print("PASS named recursive SF2 import, reserved identity, symlink rejection")
var base:[String:String]=[:],active:[String:String]=[:],records:[String:StemAnalysis]=[:]
func add(_ name:String)throws->String{
    let path="AIJobs/fixture/"+name+".wav",file=root.appendingPathComponent(path)
    try fm.createDirectory(at:file.deletingLastPathComponent(),withIntermediateDirectories:true)
    try fm.copyItem(at:fixture.appendingPathComponent("piano.wav"),to:file)
    let relative="AnalysisJobs/"+name+"/stem.mid",m=root.appendingPathComponent(relative)
    try fm.createDirectory(at:m.deletingLastPathComponent(),withIntermediateDirectories:true)
    try fm.copyItem(at:fixture.appendingPathComponent("stem.mid"),to:m)
    var row=StemAnalysis();row.midiPath=relative;row.midi=MIDIResult(noteCount:3,bpm:120,key:"");records[path]=row
    return path
}
for n in AIJob.baseNames{base[n]=try add(n)}
active=base;active.removeValue(forKey:"drums");active.removeValue(forKey:"other")
for n in ["kick","snare","toms","hh","cymbals","drums_residual","violin","other_residual"]{active[n]=try add(n)}
try JSONEncoder().encode(StemResult(base:base,active:active)).write(to:root.appendingPathComponent("ai-result.json"))
try JSONEncoder().encode(records).write(to:root.appendingPathComponent("stem-analysis.json"))
func catalog(_ font:URL)throws->[InstrumentPreset]{
    let j=try ReplacementStore.makeDirectory(project:root)
    return try ReplacementStore.catalog(project:root,job:j,font:font,fontRoot:fontRoot,assets:assets,apk:apk,python:python,script:script,token:JobCancellation(flag:j.appendingPathComponent("cancel")))
}
let presets=try catalog(installed.url)
try check(presets.count>100 && presets.allSatisfy{$0.bank != 128},"Catalog missing presets")
try check(try catalog(reserved.url).isEmpty,"Reserved bank exposed")
let piano=presets.first{$0.bank==0 && $0.program==0}!,violin=presets.first{$0.bank==0 && $0.program==40}!
func preview(_ source:String,_ preset:InstrumentPreset)throws->ReplacementRecord{
    let j=try ReplacementStore.makeDirectory(project:root)
    return try ReplacementStore.preview(project:root,job:j,source:source,midi:records[source]!.midiPath!,font:installed.url,fontRoot:fontRoot,assets:assets,apk:apk,preset:preset,helper:helper,python:python,script:script,token:JobCancellation(flag:j.appendingPathComponent("cancel")))
}
let keep=try preview(active["piano"]!,piano),remove=try preview(active["kick"]!,violin),pending=try preview(active["violin"]!,violin)
let pianoData=try Data(contentsOf:ReplacementStore.audioURL(keep,project:root)),violinData=try Data(contentsOf:ReplacementStore.audioURL(pending,project:root))
try check(pianoData != violinData && pianoData.dropFirst(44).contains{$0 != 0} && violinData.dropFirst(44).contains{$0 != 0},"Real audition not distinct")
_ = try ReplacementStore.confirm(keep,project:root);_ = try ReplacementStore.confirm(remove,project:root)
let result=try AIJob.resetRefinement(project:root,parent:"drums")
try check(result.active["violin"]==active["violin"] && result.active["hh"]==nil && result.active["drums"] != base["drums"],"Reset scope failed")
try check(try Data(contentsOf:AIJob.safeFile(result.active["drums"]!,in:root))==Data(contentsOf:AIJob.safeFile(base["drums"]!,in:root)),"Original reset PCM changed")
let analyses=try AnalysisStore.load(project:root,stems:result)
try check(analyses[remove.source]==nil && analyses[result.active["drums"]!]==nil && analyses[keep.source] != nil,"Stale MIDI survived")
let confirmed=try ReplacementStore.load(project:root,stems:result,analyses:analyses)
try check(confirmed==[keep.source:keep],"Wrong confirmed replacement survived")
let group=try MIDIGroupPlayback.inputs(project:root,selected:[keep.source,pending.source,result.active["bass"]!],previews:[pending.source:pending],choices:[:])
let out=root.appendingPathComponent("group.wav");var last:Int64=0
_ = try PCMFinalMixer.render(inputs:group,output:out){done,total in last=done;precondition(done<=total)}
try check(try PCMFinalMixer.frames(out)==132300 && last==264600,"Group mix duration/progress failed")
let before=try Data(contentsOf:root.appendingPathComponent("replacements.json"))
let job=try FinalMixStore.makeDirectory(project:root)
let final=try FinalMixStore.render(project:root,job:job,token:JobCancellation(flag:job.appendingPathComponent("cancel")))
try check(final.tracks.first{$0.source==pending.source}?.audio==pending.source,"Unconfirmed preview leaked into final")
try check(try Data(contentsOf:root.appendingPathComponent("replacements.json"))==before,"Playback changed confirmed state")
let other=try AIJob.resetRefinement(project:root,parent:"other")
try check(other.active["drums"]==result.active["drums"] && other.active["violin"]==nil,"Second independent reset failed")
try check(try FinalMixStore.load(project:root)==nil,"Stale mix survived reset")
print("PASS actual Swift reset transaction, affected MIDI invalidation, confirmed/preview/original group and final mix isolation")
let batch=MIDIBatchCheckpoint(active:other.active,sources:[keep.source,other.active["drums"]!],bpm:120,key:"",initialMIDI:[:])
try MIDIBatchStore.save(batch,root:root)
let reloaded=try MIDIBatchStore.load(root,active:other.active)!
try check(reloaded.id==batch.id,"Batch UUID lost")
let checkpoint=root.appendingPathComponent("MIDICheckpoints/"+reloaded.id!.uuidString.lowercased())
try fm.createDirectory(at:checkpoint,withIntermediateDirectories:true)
try Data([1]).write(to:checkpoint.appendingPathComponent("window.npz"))
try MIDIBatchStore.clear(root)
try check(!fm.fileExists(atPath:checkpoint.path) && !fm.fileExists(atPath:MIDIBatchStore.url(root).path),"Discard cache cleanup failed")
print("PASS persistent batch UUID and discard cleanup")
try check(store.uninstallSelected([installed.id,reserved.id]).removed==2,"Nested uninstall failed")
try check(fm.fileExists(atPath:sf.path),"Original bank deleted")
print("BUILD11_LINUX_STAGE4 PASS; native_mac_verified=false; physical_playback_verified=false")
