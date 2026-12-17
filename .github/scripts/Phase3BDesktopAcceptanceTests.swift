import XCTest
import Foundation
import AVFoundation
import CryptoKit
@testable import StudioCore

final class Phase3BDesktopAcceptanceTests:XCTestCase {
    private func digest(_ url:URL)throws->SHA256.Digest {SHA256.hash(data:try Data(contentsOf:url))}
    private func wave(_ url:URL,pitch:Double)throws {
        let count=44100*3
        var data=Data("RIFF".utf8)
        func le<T:FixedWidthInteger>(_ n:T){var v=n.littleEndian;withUnsafeBytes(of:&v){data.append(contentsOf:$0)}}
        le(UInt32(36+count*4));data.append(Data("WAVEfmt ".utf8));le(UInt32(16))
        le(UInt16(1));le(UInt16(2));le(UInt32(44100));le(UInt32(176400));le(UInt16(4));le(UInt16(16))
        data.append(Data("data".utf8));le(UInt32(count*4))
        for i in 0..<count {
            let t=Double(i)/44100
            let v=t>=0.2 && t<=2.6 ? (sin(2*Double.pi*pitch*t)+0.3*sin(4*Double.pi*pitch*t))*7000:0
            let sample=Int16(v.rounded())
            le(sample);le(sample)
        }
        try FileManager.default.createDirectory(at:url.deletingLastPathComponent(),withIntermediateDirectories:true)
        try data.write(to:url)
    }
    func testSingleStemMIDIAndIdentificationTransactions()throws {
        let env=ProcessInfo.processInfo.environment
        let fm=FileManager.default,root=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer{try? fm.removeItem(at:root)}
        let python=URL(fileURLWithPath:try XCTUnwrap(env["MSP_PHASE3_PYTHON"]))
        let assets=URL(fileURLWithPath:try XCTUnwrap(env["MSP_PHASE3_ASSETS"]))
        let apk=try XCTUnwrap(env["MSP_PHASE3_APK"])
        let script=URL(fileURLWithPath:try XCTUnwrap(env["MSP_PHASE3_SCRIPT"]))
        var paths:[String:String]=[:]
        for (i,name) in AIJob.baseNames.sorted().enumerated(){
            let p="AIJobs/fixture/stems/"+name+".wav";paths[name]=p
            try wave(root.appendingPathComponent(p),pitch:440+Double(i)*20)
        }
        let stems=StemResult(base:paths,active:paths)
        let index=root.appendingPathComponent("ai-result.json")
        try JSONEncoder().encode(stems).write(to:index)
        let stemIndex=try digest(index)
        let sourceHashes=try paths.mapValues{try digest(AIJob.safeFile($0,in:root))}
        let a=try XCTUnwrap(paths["piano"])
        func run(_ source:String,_ mode:AnalysisMode,_ cancel:Bool=false,_ original:String?=nil)throws->[String:StemAnalysis] {
            let job=try AnalysisStore.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            if cancel{token.cancel()}
            do {
                let records=try AnalysisStore.run(project:root,job:job,source:source,mode:mode,python:python,script:script,assets:assets,apk:original ?? apk,bpm:90,key:"C major",token:token)
                let progress=try JSONDecoder().decode(AIProgress.self,from:Data(contentsOf:job.appendingPathComponent("progress.json")))
                XCTAssertEqual(progress.stage,"Complete");XCTAssertEqual(progress.done,progress.total)
                return records
            }catch{
                XCTAssertFalse(fm.fileExists(atPath:job.path));throw error
            }
        }
        let midiRecords=try run(a,.midi)
        XCTAssertEqual(Set(midiRecords.keys),Set([a]))
        let m=try XCTUnwrap(midiRecords[a]?.midi)
        XCTAssertGreaterThan(m.noteCount,0);XCTAssertEqual(m.bpm,90);XCTAssertEqual(m.key,"C major")
        let midi=try AnalysisStore.midiURL(XCTUnwrap(midiRecords[a]?.midiPath),project:root)
        try AnalysisStore.validateMIDI(midi)
        XCTAssertEqual(try AnalysisStore.load(project:root,stems:stems),midiRecords)
        let records=try run(a,.identify)
        XCTAssertEqual(records[a]?.midiPath,midiRecords[a]?.midiPath)
        XCTAssertEqual(records[a]?.midi,midiRecords[a]?.midi)
        let identification=try XCTUnwrap(records[a]?.identification)
        try identification.validate()
        XCTAssertEqual(identification.models["panns-cnn14-3s.onnx"]?.classes,527)
        XCTAssertEqual(identification.models["yamnet.onnx"]?.classes,521)
        XCTAssertEqual(try AnalysisStore.load(project:root,stems:stems),records)
        // Exercise the new original-song path with actual pinned classifiers.
        // Canonical audio is generated directly; AVFoundation decoding remains a native test.
        let originalRoot=root.appendingPathComponent("OriginalSongFixture")
        let originalJob=try AnalysisStore.makeDirectory(project:originalRoot)
        let originalInput=originalJob.appendingPathComponent("input.wav")
        try wave(originalInput,pitch:440)
        let config:[String:Any]=["project":originalRoot.path,"source":"AnalysisJobs/"+originalJob.lastPathComponent+"/input.wav","mode":"identify-original","assets":assets.path,"original_apk":apk]
        let configURL=originalJob.appendingPathComponent("job.json")
        try JSONSerialization.data(withJSONObject:config).write(to:configURL)
        try AIJob.executeWorker(python:python,script:script,config:configURL,job:originalJob,token:JobCancellation(flag:originalJob.appendingPathComponent("cancel")))
        let originalResult=try JSONDecoder().decode(Identification.self,from:Data(contentsOf:originalJob.appendingPathComponent("result.json")))
        try originalResult.validate()
        XCTAssertEqual(originalResult.models["panns-cnn14-3s.onnx"]?.classes,527)
        XCTAssertEqual(originalResult.models["yamnet.onnx"]?.classes,521)
        XCTAssertFalse(fm.fileExists(atPath:originalRoot.appendingPathComponent("ai-result.json").path))
        print("PHASE0B_ORIGINAL_IDENTIFICATION real pinned classifier inference PASS; synthetic canonical PCM")
        let analysisIndex=root.appendingPathComponent("stem-analysis.json")
        let before=try digest(analysisIndex)
        XCTAssertThrowsError(try run(a,.midi,true))
        XCTAssertThrowsError(try run(a,.midi,false,index.path))
        XCTAssertEqual(try digest(analysisIndex),before)
        XCTAssertEqual(try AnalysisStore.load(project:root,stems:stems),records)
        XCTAssertThrowsError(try run("AIJobs/fixture/stems/nonactive.wav",.midi))
        XCTAssertEqual(try digest(analysisIndex),before)
        XCTAssertEqual(try digest(index),stemIndex)
        XCTAssertEqual(try paths.mapValues{try digest(AIJob.safeFile($0,in:root))},sourceHashes)
        print("PHASE3B_DESKTOP single-stem MIDI, identification, reload, cancellation and failed job isolation passed")
    }
}
