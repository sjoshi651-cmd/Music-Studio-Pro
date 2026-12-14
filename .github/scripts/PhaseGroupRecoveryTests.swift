import XCTest
import Foundation
@testable import StudioCore

final class PhaseGroupRecoveryTests:XCTestCase {
    private func wave(_ url:URL,_ value:Int16)throws {
        var data=Data("RIFF".utf8)
        func le<T:FixedWidthInteger>(_ n:T){var v=n.littleEndian;withUnsafeBytes(of:&v){data.append(contentsOf:$0)}}
        let frames=17001
        le(UInt32(36+frames*4));data.append(Data("WAVEfmt ".utf8));le(UInt32(16))
        le(UInt16(1));le(UInt16(2));le(UInt32(44100));le(UInt32(176400));le(UInt16(4));le(UInt16(16))
        data.append(Data("data".utf8));le(UInt32(frames*4))
        for _ in 0..<(frames*2){le(value)}
        try FileManager.default.createDirectory(at:url.deletingLastPathComponent(),withIntermediateDirectories:true)
        try data.write(to:url)
    }
    func testMultiBlockChoiceOverrideAndRecovery()throws {
        let fm=FileManager.default,root=FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer{try? fm.removeItem(at:root)}
        var paths:[String:String]=[:],analysis:[String:Any]=[:]
        for name in AIJob.baseNames {
            let path="AIJobs/test/stems/"+name+".wav"
            paths[name]=path;try wave(root.appendingPathComponent(path),1000)
            let midi="AnalysisJobs/"+name+"/stem.mid",m=root.appendingPathComponent(midi)
            try fm.createDirectory(at:m.deletingLastPathComponent(),withIntermediateDirectories:true)
            try Data([77,84,104,100,0,0,0,6,0,0,0,1,3,192,77,84,114,107,0,0,0,4,0,255,47,0]).write(to:m)
            analysis[path]=["midiPath":midi,"midi":["noteCount":1,"bpm":120,"key":""]]
        }
        let stems=StemResult(base:paths,active:paths)
        try JSONEncoder().encode(stems).write(to:root.appendingPathComponent("ai-result.json"))
        try JSONSerialization.data(withJSONObject:analysis).write(to:root.appendingPathComponent("stem-analysis.json"))
        func replacement(_ name:String,_ value:Int16)throws->ReplacementRecord {
            let source=try XCTUnwrap(paths[name]),job=try ReplacementStore.makeDirectory(project:root)
            try wave(job.appendingPathComponent("preview.wav"),value)
            return ReplacementRecord(source:source,midi:"AnalysisJobs/"+name+"/stem.mid",audio:"ReplacementJobs/"+job.lastPathComponent+"/preview.wav",font:"fixture.sf2",preset:InstrumentPreset(name:"Test",bank:0,program:0))
        }
        let c=try replacement("piano",2000),p=try replacement("guitar",3000),original=try XCTUnwrap(paths["bass"])
        _=try ReplacementStore.confirm(c,project:root)
        let index=root.appendingPathComponent("replacements.json"),before=try Data(contentsOf:index)
        let selected:Set<String>=[original,c.source,p.source]
        let inputs=try MIDIGroupPlayback.inputs(project:root,selected:selected,previews:[p.source:p],choices:[:])
        XCTAssertEqual(inputs.count,3)
        let output=root.appendingPathComponent("group.wav")
        _=try PCMFinalMixer.render(inputs:inputs,output:output)
        let pcm=try Data(contentsOf:output)
        XCTAssertEqual(Int16(bitPattern:UInt16(pcm[44]) | (UInt16(pcm[45])<<8)),6000)
        XCTAssertEqual(try Data(contentsOf:index),before)
        XCTAssertFalse(fm.fileExists(atPath:root.appendingPathComponent("final-mix.json").path))
        let originalOnly=try MIDIGroupPlayback.inputs(project:root,selected:[p.source],previews:[p.source:p],choices:[p.source:.original])
        XCTAssertEqual(originalOnly.first,try AIJob.safeFile(p.source,in:root))
        XCTAssertThrowsError(try MIDIGroupPlayback.inputs(project:root,selected:[p.source],previews:[:],choices:[p.source:.preview]))
        XCTAssertThrowsError(try MIDIGroupPlayback.inputs(project:root,selected:["invalid"],previews:[:],choices:[:]))
        XCTAssertThrowsError(try MIDIGroupPlayback.inputs(project:root,selected:[],previews:[:],choices:[:]))
        // Preview for the same source must not replace the confirmed snapshot.
        let p2=try replacement("piano",4000)
        let override=try MIDIGroupPlayback.inputs(project:root,selected:[c.source],previews:[c.source:p2],choices:[c.source:.confirmed])
        XCTAssertEqual(override.first,try ReplacementStore.audioURL(c,project:root))
        let preview=try MIDIGroupPlayback.inputs(project:root,selected:[c.source],previews:[c.source:p2],choices:[c.source:.preview])
        XCTAssertEqual(preview.first,try ReplacementStore.audioURL(p2,project:root))
        XCTAssertEqual(try Data(contentsOf:index),before)
        XCTAssertEqual(try PCMFinalMixer.frames(output),17001)
        for frame in [0,8191,8192,16384,17000] {
            let i=44+frame*4
            XCTAssertEqual(Int16(bitPattern:UInt16(pcm[i]) | (UInt16(pcm[i+1])<<8)),6000)
        }
        // Replacing then damaging the new metadata must recover the prior valid confirmed record.
        _=try ReplacementStore.confirm(p2,project:root)
        try Data("damaged".utf8).write(to:index)
        let loaded=try AnalysisStore.load(project:root,stems:stems)
        XCTAssertEqual(try ReplacementStore.load(project:root,stems:stems,analyses:loaded)[c.source],c)
        XCTAssertEqual(try Data(contentsOf:index),before)
        XCTAssertTrue(try fm.contentsOfDirectory(at:root,includingPropertiesForKeys:nil).contains{$0.lastPathComponent.contains("replacements.json.damaged-")})
        // Recovery must not revive a stale preview in the confirmed index.
        XCTAssertNil(try ReplacementStore.load(project:root,stems:stems,analyses:loaded)[p.source])
    }
}
