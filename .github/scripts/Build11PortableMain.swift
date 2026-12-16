import Foundation
public enum StudioError:Error{case invalid(String)}
public struct StemResult: Codable, Equatable {
    public let base:[String:String]
    public let active:[String:String]
}
public final class JobCancellation {var isCancelled:Bool{false}}
public enum AIJob {
    static let targets:[String]=[]
    static func load(project:URL)throws->StemResult?{nil}
    static func safeFile(_ path:String,in project:URL)throws->URL{project.appendingPathComponent(path)}
    static func executeWorker(python:URL,script:URL,config:URL,job:URL,token:JobCancellation)throws{}
}
public struct InstrumentPreset:Codable,Hashable,Identifiable {
    public let name:String;public let bank:Int;public let program:Int
    public var id:String{"\(bank):\(program)"}
}
func require(_ ok:Bool){if !ok{fatalError("Acceptance assertion failed")}}
let active=["kick":"k","hh":"h","drums_residual":"dr","violin":"v","other_residual":"or","bass":"b"]
let reset=RefinementOwnership.reset("drums",active:active,freshOriginal:"fresh")
require(reset==["drums":"fresh","violin":"v","other_residual":"or","bass":"b"])
require(RefinementOwnership.refined("other",active:reset))
require(!RefinementOwnership.refined("drums",active:reset))
let batch=MIDIBatchCheckpoint(active:active,sources:["k","v"],bpm:90,key:"C major",initialMIDI:["k":"old"])
var completed=StemAnalysis();completed.midiPath="new";completed.midi=MIDIResult(noteCount:1,bpm:90,key:"C major")
require(batch.remaining(current:["k":completed])==["v"])
completed.midiPath="old";require(batch.remaining(current:["k":completed])==["k","v"])
let row=LibraryPreset(font:"/test/piano.sf2",preset:InstrumentPreset(name:"Grand Piano",bank:0,program:0))
require(row.category=="🎹 Keys")
print("PASS independent reset mapping, MIDI batch checkpoint identity, preset category")
