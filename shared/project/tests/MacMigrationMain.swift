import Foundation
func check(_ c:@autoclosure () throws->Bool,_ message:String)throws{if try !c(){throw StudioError.invalid(message)}}
let fm=FileManager.default,workspace=URL(fileURLWithPath:CommandLine.arguments[1]).resolvingSymlinksInPath()
let root=workspace.appendingPathComponent("mac-legacy")
try fm.createDirectory(at:root,withIntermediateDirectories:false)
func wave(_ url:URL,_ sample:Int16)throws{
    let frames=441
    var data=Data("RIFF".utf8)
    func le<T:FixedWidthInteger>(_ n:T){var v=n.littleEndian;withUnsafeBytes(of:&v){data.append(contentsOf:$0)}}
    le(UInt32(36+frames*4));data.append(Data("WAVEfmt ".utf8));le(UInt32(16));le(UInt16(1));le(UInt16(2));le(UInt32(44100));le(UInt32(176400));le(UInt16(4));le(UInt16(16))
    data.append(Data("data".utf8));le(UInt32(frames*4));for _ in 0..<frames*2{le(sample)}
    try fm.createDirectory(at:url.deletingLastPathComponent(),withIntermediateDirectories:true)
    try data.write(to:url)
}
let original=root.appendingPathComponent("source.wav")
try wave(original,500)
var paths=[String:String]()
for (i,name) in AIJob.baseNames.sorted().enumerated(){
    let path="AIJobs/fixture/"+name+".wav";paths[name]=path
    try wave(root.appendingPathComponent(path),Int16(1000+i))
}
let stemIndex=root.appendingPathComponent("ai-result.json")
try JSONEncoder().encode(StemResult(base:paths,active:paths)).write(to:stemIndex)
let source=paths["piano"]!,midi="AnalysisJobs/test/stem.mid"
let m=root.appendingPathComponent(midi)
try fm.createDirectory(at:m.deletingLastPathComponent(),withIntermediateDirectories:true)
try Data([77,84,104,100,0,0,0,6,0,0,0,1,3,192,77,84,114,107,0,0,0,4,0,255,47,0]).write(to:m)
var row=StemAnalysis();row.midiPath=midi;row.midi=MIDIResult(noteCount:0,bpm:120,key:"C major")
let analysisIndex=root.appendingPathComponent("stem-analysis.json")
try JSONEncoder().encode([source:row]).write(to:analysisIndex)
let font=workspace.appendingPathComponent("fixture.sf2")
try Data("fixture font identity only".utf8).write(to:font)
let replacementJob=try ReplacementStore.makeDirectory(project:root)
try wave(replacementJob.appendingPathComponent("preview.wav"),2000)
let record=ReplacementRecord(source:source,midi:midi,audio:"ReplacementJobs/"+replacementJob.lastPathComponent+"/preview.wav",font:font.path,preset:.init(name:"Piano",bank:0,program:0))
_ = try ReplacementStore.stageDraft(record,project:root)
_ = try ReplacementStore.confirm(record,project:root)
let mixJob=try FinalMixStore.makeDirectory(project:root)
_ = try FinalMixStore.render(project:root,job:mixJob,token:JobCancellation(flag:mixJob.appendingPathComponent("cancel")))
let project=SongProject(id:UUID(uuidString:"11111111-1111-4111-8111-111111111111")!,name:"Mac migration fixture",sourceName:"song.wav",audioFile:"source.wav",modified:Date(timeIntervalSince1970:1700000000),lastPreset:PresetSelection(soundFont:font.path,bank:0,program:0),replacementHistory:[:],inspection:MusicEstimate(bpm:120,key:"C major",tempoScore:0.9,keyScore:0.9),editingState:ProjectEditingState(bpm:120,key:"C major",selectedTargets:["violin"],useDrum:false,originalGroup:Set(paths.values),midiSelection:[source],midiGroup:[source],groupChoices:[source:.confirmed]))
let originalBefore=try Data(contentsOf:original),stemBefore=try Data(contentsOf:stemIndex),analysisBefore=try Data(contentsOf:analysisIndex)
let output=workspace.appendingPathComponent("mac-snapshot")
let result=try MacLegacyMigration.snapshot(project:project,source:original,destination:output,allowedFonts:[font])
try result.verifyAssets(in:output)
let manifest=try JSONSerialization.jsonObject(with:result.data) as! [String:Any]
let tracks=manifest["tracks"] as! [String:Any],piano=tracks["piano"] as! [String:Any],replacement=piano["replacement"] as! [String:Any]
try check(replacement["state"] as? String=="confirmed","confirmation lost")
try check(piano["midiGroup"] as? Bool==true,"group lost")
try check(manifest["finalMix"] is [String:Any],"final mix lost")
try check(result.assets.count==11,"asset count (source, six stems, MIDI, font, preview, mix)")
try check(try Data(contentsOf:original)==originalBefore && Data(contentsOf:stemIndex)==stemBefore && Data(contentsOf:analysisIndex)==analysisBefore,"legacy files changed")
let cancelled=workspace.appendingPathComponent("mac-cancelled")
var rejected=false
do{_ = try MacLegacyMigration.snapshot(project:project,source:original,destination:cancelled,allowedFonts:[font],cancelled:{true})}catch{rejected=true}
try check(rejected && !fm.fileExists(atPath:cancelled.path),"cancelled snapshot published")
try PortableProjectArchive.write(directory:output,destination:workspace.appendingPathComponent("mac-legacy.msproject"))
print("MAC_LEGACY_SNAPSHOT PASS; actual stores with Linux PCM and SHA adapters")

let importRoot=workspace.appendingPathComponent("mac-imported-projects")
try fm.createDirectory(at:importRoot,withIntermediateDirectories:false)
let imported=try MacPortableImport.materialize(snapshot:output,projectRoot:importRoot,resolveFont:{digest,_,_,_ in
    try check(try VerifiedExport.sha256(font)==digest,"Font digest mismatch");return font
},validateSource:{url in try check(try PCMFinalMixer.frames(url)==441,"Invalid source")},cloudOwner:"fixture-cloud-account")
let importedRoot=importRoot.appendingPathComponent(imported.id.uuidString)
try check(try String(contentsOf:importedRoot.appendingPathComponent("cloud-owner"),encoding:.utf8)=="fixture-cloud-account","Cloud owner lost")
let importedStems=try AIJob.load(project:importedRoot)!
let importedRecords=try AnalysisStore.load(project:importedRoot,stems:importedStems)
let importedPiano=importedStems.active["piano"]!
try check(importedRecords[importedPiano]?.midiPath != nil,"MIDI lost")
try check(try ReplacementStore.currentState(project:importedRoot).confirmed[importedPiano] != nil,"Confirmed render lost")
try check(try FinalMixStore.load(project:importedRoot) != nil,"Final mix lost")
try check(imported.editingState?.midiGroup.contains(importedPiano)==true,"Group selection lost")
var duplicateRejected=false
do{_ = try MacPortableImport.materialize(snapshot:output,projectRoot:importRoot,resolveFont:{_,_,_,_ in font},validateSource:{_ in})}catch{duplicateRejected=true}
try check(duplicateRejected,"Existing project overwritten")
let cloudCopy=try MacPortableImport.materialize(snapshot:output,projectRoot:importRoot,resolveFont:{_,_,_,_ in font},validateSource:{url in try check(try PCMFinalMixer.frames(url)==441,"Invalid source")},cloudOwner:"fixture-cloud-account",copyAsNew:true)
let copyRoot=importRoot.appendingPathComponent(cloudCopy.id.uuidString)
try check(cloudCopy.id != imported.id && cloudCopy.name.hasSuffix(" (cloud copy)"),"Cloud copy identity lost")
try check(try Data(contentsOf:copyRoot.appendingPathComponent(cloudCopy.audioFile))==Data(contentsOf:importedRoot.appendingPathComponent(imported.audioFile)),"Cloud copy audio mismatch")
try check(try String(contentsOf:copyRoot.appendingPathComponent("cloud-owner"),encoding:.utf8)=="fixture-cloud-account","Cloud copy account lost")
try check(try FinalMixStore.load(project:copyRoot) != nil && FinalMixStore.load(project:importedRoot) != nil,"Cloud copy changed original mix")
let originalDirs=try fm.contentsOfDirectory(atPath:importRoot.path).sorted()
var copyCancelled=false
do{_ = try MacPortableImport.materialize(snapshot:output,projectRoot:importRoot,resolveFont:{_,_,_,_ in font},validateSource:{_ in},copyAsNew:true,cancelled:{true})}catch{copyCancelled=true}
try check(copyCancelled && (try fm.contentsOfDirectory(atPath:importRoot.path).sorted())==originalDirs,"Cancelled cloud copy published")
print("MAC_CLOUD_KEEP_BOTH PASS")
let recipe=workspace.appendingPathComponent("mac-recipe")
try fm.copyItem(at:output,to:recipe)
var recipeManifest=manifest
recipeManifest["projectId"]="33333333-3333-4333-8333-333333333333"
var recipeTracks=tracks,recipePiano=piano,recipeReplacement=replacement
let audioHash=recipeReplacement["audio"] as! String
let mixHash=(recipeManifest["finalMix"] as! [String:Any])["blob"] as! String
recipeReplacement["audio"]=NSNull();recipeReplacement["requiresRender"]=true
recipePiano["replacement"]=recipeReplacement;recipeTracks["piano"]=recipePiano;recipeManifest["tracks"]=recipeTracks;recipeManifest["finalMix"]=NSNull()
var recipeAssets=recipeManifest["assets"] as! [String:Any];recipeAssets.removeValue(forKey:audioHash);recipeAssets.removeValue(forKey:mixHash);recipeManifest["assets"]=recipeAssets
try JSONSerialization.data(withJSONObject:recipeManifest).write(to:recipe.appendingPathComponent("manifest.json"))
let draftProject=try MacPortableImport.materialize(snapshot:recipe,projectRoot:importRoot,resolveFont:{_,_,_,_ in font},validateSource:{_ in})
let draftRoot=importRoot.appendingPathComponent(draftProject.id.uuidString),draftStems=try AIJob.load(project:draftRoot)!
let draftSource=draftStems.active["piano"]!,draftState=try ReplacementStore.currentState(project:draftRoot)
try check(draftState.drafts[draftSource]?.audio=="" && draftState.needsRender.contains(draftSource) && !draftState.readyForFinalMix,"Unrendered recipe was approved")
print("MAC_PORTABLE_MATERIALIZATION PASS; native indexes on Linux adapters, confirmed render, final mix, group, unrendered draft, no overwrite")
