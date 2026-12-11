import XCTest
import Foundation
import AVFoundation
@testable import StudioCore

final class ReplacementTests:XCTestCase {
    func testPreviewConfirmKeepOriginalAndStaleMIDI() throws {
        let fm=FileManager.default
        let root=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let folder=root.appendingPathComponent("AIJobs/test/stems")
        try fm.createDirectory(at:folder,withIntermediateDirectories:true)
        defer{try? fm.removeItem(at:root)}
        let format=try XCTUnwrap(AVAudioFormat(commonFormat:.pcmFormatFloat32,sampleRate:44100,channels:2,interleaved:false))
        let buffer=try XCTUnwrap(AVAudioPCMBuffer(pcmFormat:format,frameCapacity:441))
        buffer.frameLength=441
        for c in 0..<2 {for n in 0..<441{buffer.floatChannelData![c][n]=0.1}}
        var paths:[String:String]=[:]
        for name in AIJob.baseNames {
            let path="AIJobs/test/stems/"+name+".wav"
            paths[name]=path
            let file=try AVAudioFile(forWriting:root.appendingPathComponent(path),settings:format.settings)
            try file.write(from:buffer)
        }
        let stems=StemResult(base:paths,active:paths)
        try JSONEncoder().encode(stems).write(to:root.appendingPathComponent("ai-result.json"))
        let source=try XCTUnwrap(paths["piano"])
        let midi="AnalysisJobs/test/stem.mid"
        let midiURL=root.appendingPathComponent(midi)
        try fm.createDirectory(at:midiURL.deletingLastPathComponent(),withIntermediateDirectories:true)
        try Data([77,84,104,100,0,0,0,6,0,0,0,1,3,192,77,84,114,107,0,0,0,4,0,255,47,0]).write(to:midiURL)
        let json:[String:Any]=[source:["midiPath":midi,"midi":["noteCount":1,"bpm":120,"key":""]]]
        try JSONSerialization.data(withJSONObject:json).write(to:root.appendingPathComponent("stem-analysis.json"))
        let job=try ReplacementStore.makeDirectory(project:root)
        try fm.copyItem(at:root.appendingPathComponent(source),to:job.appendingPathComponent("preview.wav"))
        let record=ReplacementRecord(source:source,midi:midi,audio:"ReplacementJobs/"+job.lastPathComponent+"/preview.wav",font:"fixture.sf2",preset:InstrumentPreset(name:"Piano",bank:0,program:0))
        let analyses=try AnalysisStore.load(project:root,stems:stems)
        XCTAssertTrue(try ReplacementStore.load(project:root,stems:stems,analyses:analyses).isEmpty)
        XCTAssertEqual(try ReplacementStore.confirm(record,project:root)[source],record)
        XCTAssertEqual(try ReplacementStore.load(project:root,stems:stems,analyses:analyses)[source],record)
        XCTAssertTrue(try ReplacementStore.load(project:root,stems:stems,analyses:[:]).isEmpty)
        let stale=ReplacementRecord(source:source,midi:"AnalysisJobs/old.mid",audio:record.audio,font:record.font,preset:record.preset)
        XCTAssertThrowsError(try ReplacementStore.confirm(stale,project:root))
        XCTAssertEqual(try ReplacementStore.load(project:root,stems:stems,analyses:analyses)[source],record)
        XCTAssertTrue(try ReplacementStore.keepOriginal(source,project:root).isEmpty)
        XCTAssertTrue(fm.fileExists(atPath:root.appendingPathComponent(source).path))
    }
}
