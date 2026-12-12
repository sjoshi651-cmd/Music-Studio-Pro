import XCTest
import Foundation
@testable import StudioCore

final class FinalMixTests:XCTestCase {
    private func fixture(_ url:URL,frames:Int=17001,value:Int16)throws {
        var data=Data("RIFF".utf8)
        func le<T:FixedWidthInteger>(_ n:T){var v=n.littleEndian;withUnsafeBytes(of:&v){data.append(contentsOf:$0)}}
        le(UInt32(36+frames*4));data.append(Data("WAVEfmt ".utf8));le(UInt32(16))
        le(UInt16(1));le(UInt16(2));le(UInt32(44100));le(UInt32(176400));le(UInt16(4));le(UInt16(16))
        data.append(Data("data".utf8));le(UInt32(frames*4))
        for _ in 0..<(frames*2){le(value)}
        try FileManager.default.createDirectory(at:url.deletingLastPathComponent(),withIntermediateDirectories:true)
        try data.write(to:url)
    }
    private func first(_ file:URL)throws->Int16 {
        let data=try Data(contentsOf:file)
        return Int16(bitPattern:UInt16(data[44]) | (UInt16(data[45])<<8))
    }
    func testBoundedMixerPeakAlignmentAndCancellation()throws {
        let fm=FileManager.default
        let root=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try fm.createDirectory(at:root,withIntermediateDirectories:true)
        defer{try? fm.removeItem(at:root)}
        let a=root.appendingPathComponent("a.wav"),b=root.appendingPathComponent("b.wav")
        try fixture(a,value:20000);try fixture(b,value:20000)
        let out=root.appendingPathComponent("mix.wav")
        var done:Int64=0
        let scale=try PCMFinalMixer.render(inputs:[a,b],output:out){d,_ in done=d}
        XCTAssertEqual(scale,29203.0/40000,accuracy:0.0000001)
        XCTAssertEqual(try first(out),29203)
        XCTAssertEqual(try PCMFinalMixer.frames(out),17001)
        XCTAssertEqual(done,34002)
        XCTAssertThrowsError(try PCMFinalMixer.render(inputs:[a,a],output:root.appendingPathComponent("duplicate.wav")))
        let short=root.appendingPathComponent("short.wav")
        try fixture(short,frames:10,value:1)
        XCTAssertThrowsError(try PCMFinalMixer.render(inputs:[a,short],output:root.appendingPathComponent("unaligned.wav")))
        let stopped=root.appendingPathComponent("cancel.wav")
        var cancel=false
        XCTAssertThrowsError(try PCMFinalMixer.render(inputs:[a,b],output:stopped,cancelled:{cancel},progress:{d,_ in if d>17001{cancel=true}}))
        XCTAssertFalse(fm.fileExists(atPath:stopped.path))
        XCTAssertFalse(try fm.contentsOfDirectory(atPath:root.path).contains{$0.hasSuffix(".part")})
    }
    func testMIDIGroupAuditionDoesNotConfirmPendingReplacement()throws {
        let fm=FileManager.default
        let root=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer{try? fm.removeItem(at:root)}
        var paths:[String:String]=[:]
        for name in AIJob.baseNames {
            let path="AIJobs/test/stems/"+name+".wav"
            paths[name]=path
            try fixture(root.appendingPathComponent(path),value:1000)
        }
        let stems=StemResult(base:paths,active:paths)
        try JSONEncoder().encode(stems).write(to:root.appendingPathComponent("ai-result.json"))
        let selected=Array(paths.values.sorted().prefix(3))
        var analysis:[String:Any]=[:]
        var midis:[String:String]=[:]
        for (index,source) in selected.enumerated() {
            let midi="AnalysisJobs/test/group-\\(index).mid"
            let m=root.appendingPathComponent(midi)
            try fm.createDirectory(at:m.deletingLastPathComponent(),withIntermediateDirectories:true)
            try Data([77,84,104,100,0,0,0,6,0,0,0,1,3,192,77,84,114,107,0,0,0,4,0,255,47,0]).write(to:m)
            midis[source]=midi
            analysis[source]=["midiPath":midi,"midi":["noteCount":1,"bpm":120,"key":""]]
        }
        try JSONSerialization.data(withJSONObject:analysis).write(to:root.appendingPathComponent("stem-analysis.json"))
        func record(_ source:String,value:Int16)throws->ReplacementRecord {
            let job=try ReplacementStore.makeDirectory(project:root)
            try fixture(job.appendingPathComponent("preview.wav"),value:value)
            return ReplacementRecord(source:source,midi:midis[source]!,audio:"ReplacementJobs/"+job.lastPathComponent+"/preview.wav",font:"fixture.sf2",preset:InstrumentPreset(name:"Piano",bank:0,program:0))
        }
        let confirmed=try record(selected[1],value:2000),pending=try record(selected[2],value:3000)
        _=try ReplacementStore.confirm(confirmed,project:root)
        let before=try FinalMixStore.snapshot(project:root)
        let inputs=try MIDIGroupPreview.inputs(project:root,selected:Set(selected),pending:[selected[2]:pending])
        let out=root.appendingPathComponent("group.wav")
        _=try PCMFinalMixer.render(inputs:inputs,output:out)
        XCTAssertEqual(try first(out),6000)
        XCTAssertEqual(try PCMFinalMixer.frames(out),17001)
        XCTAssertEqual(try FinalMixStore.snapshot(project:root),before)
        XCTAssertThrowsError(try MIDIGroupPreview.inputs(project:root,selected:Set(paths.values),pending:[:]))
    }
    func testConfirmedReplacementSelectionAndStaleExport()throws {
        let fm=FileManager.default
        let root=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer{try? fm.removeItem(at:root)}
        var paths:[String:String]=[:]
        for name in AIJob.baseNames {
            let path="AIJobs/test/stems/"+name+".wav"
            paths[name]=path
            try fixture(root.appendingPathComponent(path),value:1000)
        }
        let stems=StemResult(base:paths,active:paths)
        try JSONEncoder().encode(stems).write(to:root.appendingPathComponent("ai-result.json"))
        let piano=try XCTUnwrap(paths["piano"])
        let midi="AnalysisJobs/test/stem.mid"
        let m=root.appendingPathComponent(midi)
        try fm.createDirectory(at:m.deletingLastPathComponent(),withIntermediateDirectories:true)
        try Data([77,84,104,100,0,0,0,6,0,0,0,1,3,192,77,84,114,107,0,0,0,4,0,255,47,0]).write(to:m)
        let analysis:[String:Any]=[piano:["midiPath":midi,"midi":["noteCount":1,"bpm":120,"key":""]]]
        try JSONSerialization.data(withJSONObject:analysis).write(to:root.appendingPathComponent("stem-analysis.json"))
        let replacementJob=try ReplacementStore.makeDirectory(project:root)
        try fixture(replacementJob.appendingPathComponent("preview.wav"),value:3000)
        let preview=ReplacementRecord(source:piano,midi:midi,audio:"ReplacementJobs/"+replacementJob.lastPathComponent+"/preview.wav",font:"fixture.sf2",preset:InstrumentPreset(name:"Piano",bank:0,program:0))
        XCTAssertEqual(try FinalMixStore.snapshot(project:root).first{$0.source==piano}?.audio,piano)
        _=try ReplacementStore.confirm(preview,project:root)
        XCTAssertEqual(try FinalMixStore.snapshot(project:root).first{$0.source==piano}?.audio,preview.audio)
        let omit=Set(paths.values).subtracting([piano])
        try FinalMixStore.saveExcluded(omit,project:root)
        XCTAssertEqual(try FinalMixStore.excluded(project:root,stems:stems),omit)
        let job=try FinalMixStore.makeDirectory(project:root)
        let record=try FinalMixStore.render(project:root,job:job,token:JobCancellation(flag:job.appendingPathComponent("cancel")))
        XCTAssertEqual(record.tracks.count,1)
        XCTAssertEqual(try first(FinalMixStore.audioURL(record,project:root)),3000)
        XCTAssertEqual(try FinalMixStore.load(project:root),record)
        let export=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString+".wav")
        defer{try? fm.removeItem(at:export)}
        try FinalMixStore.export(project:root,destination:export)
        XCTAssertEqual(try Data(contentsOf:export),try Data(contentsOf:FinalMixStore.audioURL(record,project:root)))
        _=try ReplacementStore.keepOriginal(piano,project:root)
        XCTAssertNil(try FinalMixStore.load(project:root))
        XCTAssertThrowsError(try FinalMixStore.export(project:root,destination:export))
        XCTAssertTrue(fm.fileExists(atPath:root.appendingPathComponent(piano).path))
    }
}
