import XCTest
import Foundation
import AVFoundation
import CryptoKit
@testable import StudioCore

final class Phase3DesktopAcceptanceTests:XCTestCase {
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
    func testActualBundledSelectedMIDIAndIdentificationTransactions()throws {
        let path=try XCTUnwrap(ProcessInfo.processInfo.environment["MSP_PHASE3_APP"])
        let fm=FileManager.default,root=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer{try? fm.removeItem(at:root)}
        let resources=URL(fileURLWithPath:path).appendingPathComponent("Contents/Resources")
        let bundle=resources.appendingPathComponent("OfflineBundle")
        let python=bundle.appendingPathComponent("Runtime/python/bin/python3.11")
        let assets=bundle.appendingPathComponent("VerifiedAssets")
        let apk=bundle.appendingPathComponent("original-release.apk").path
        let script=resources.appendingPathComponent("Engine/desktop_transcription.py")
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
        let a=try XCTUnwrap(paths["piano"]),b=try XCTUnwrap(paths["guitar"]),c=try XCTUnwrap(paths["bass"])
        let selected:Set<String>=[a,b]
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
        // Same serial per-source AnalysisStore contract used by Build 10 analyzeSources.
        var records:[String:StemAnalysis]=[:]
        for source in selected.sorted(){records=try run(source,.midi)}
        XCTAssertEqual(Set(records.keys),selected)
        XCTAssertNil(records[c])
        for source in selected {
            let m=try XCTUnwrap(records[source]?.midi)
            XCTAssertGreaterThan(m.noteCount,0);XCTAssertEqual(m.bpm,90);XCTAssertEqual(m.key,"C major")
            let midi=try AnalysisStore.midiURL(XCTUnwrap(records[source]?.midiPath),project:root)
            try AnalysisStore.validateMIDI(midi)
        }
        XCTAssertNotEqual(records[a]?.midiPath,records[b]?.midiPath)
        XCTAssertEqual(try AnalysisStore.load(project:root,stems:stems),records)
        print("PHASE3_DESKTOP selected-only multi-track MIDI publication passed")
        let saved=records
        records=try run(a,.identify)
        XCTAssertEqual(records[a]?.midiPath,saved[a]?.midiPath)
        XCTAssertEqual(records[b],saved[b])
        let identification=try XCTUnwrap(records[a]?.identification)
        try identification.validate()
        XCTAssertEqual(identification.models["panns-cnn14-3s.onnx"]?.classes,527)
        XCTAssertEqual(identification.models["yamnet.onnx"]?.classes,521)
        XCTAssertEqual(try AnalysisStore.load(project:root,stems:stems),records)
        let analysisIndex=root.appendingPathComponent("stem-analysis.json")
        let before=try digest(analysisIndex)
        XCTAssertThrowsError(try run(c,.midi,true))
        XCTAssertThrowsError(try run(c,.midi,false,index.path))
        XCTAssertEqual(try digest(analysisIndex),before)
        XCTAssertEqual(try AnalysisStore.load(project:root,stems:stems),records)
        let group=try MIDIGroupPlayback.inputs(project:root,selected:selected,previews:[:],choices:[:])
        XCTAssertEqual(group.count,2)
        XCTAssertThrowsError(try MIDIGroupPlayback.inputs(project:root,selected:[c],previews:[:],choices:[:]))
        XCTAssertEqual(try digest(index),stemIndex)
        XCTAssertEqual(try paths.mapValues{try digest(AIJob.safeFile($0,in:root))},sourceHashes)
        print("PHASE3_DESKTOP actual classifiers, MIDI identity, cancellation, failed job isolation and group selection passed")
    }
}
