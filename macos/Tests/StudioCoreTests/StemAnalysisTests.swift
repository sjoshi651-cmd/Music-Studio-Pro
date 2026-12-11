import XCTest
import Foundation
import AVFoundation
@testable import StudioCore

final class StemAnalysisTests:XCTestCase {
    func testSavedAnalysisTransactionAndSourceIdentity() throws {
        guard let python=ProcessInfo.processInfo.environment["STUDIO_TEST_PYTHON"] else {throw XCTSkip("Set STUDIO_TEST_PYTHON")}
        let fm=FileManager.default
        let root=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let stemsFolder=root.appendingPathComponent("AIJobs/original/stems")
        try fm.createDirectory(at:stemsFolder,withIntermediateDirectories:true)
        defer{try? fm.removeItem(at:root)}
        let format=try XCTUnwrap(AVAudioFormat(commonFormat:.pcmFormatFloat32,sampleRate:44100,channels:2,interleaved:false))
        let buffer=try XCTUnwrap(AVAudioPCMBuffer(pcmFormat:format,frameCapacity:441))
        buffer.frameLength=441
        for c in 0..<2 {for n in 0..<441 {buffer.floatChannelData![c][n]=0.1}}
        var paths:[String:String]=[:]
        for name in AIJob.baseNames {
            let path="AIJobs/original/stems/"+name+".wav"
            paths[name]=path
            let file=try AVAudioFile(forWriting:root.appendingPathComponent(path),settings:format.settings)
            try file.write(from:buffer)
        }
        let stems=StemResult(base:paths,active:paths)
        try JSONEncoder().encode(stems).write(to:root.appendingPathComponent("ai-result.json"))
        let source=try XCTUnwrap(paths["piano"])
        let script=root.appendingPathComponent("fixture.py")
        try """
        import json,sys
        from pathlib import Path
        p=Path(sys.argv[1])
        config=json.loads(p.read_text())
        if config['mode']=='midi':
            (p.parent/'stem.mid').write_bytes(bytes.fromhex('4d546864000000060000000103c04d54726b0000000400ff2f00'))
            result={'noteCount':0,'bpm':config['bpm'],'key':config['key']}
        else:
            result={'hits':[{'model':'yamnet.onnx','label':'Piano','score':0.5}],'models':{'panns-cnn14-3s.onnx':{'classes':527,'max_score':0.4},'yamnet.onnx':{'classes':521,'max_score':0.5}}}
        (p.parent/'result.json').write_text(json.dumps(result))
        """.write(to:script,atomically:true,encoding:.utf8)
        func run(_ mode:AnalysisMode,_ cancel:Bool=false) throws -> [String:StemAnalysis] {
            let job=try AnalysisStore.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            if cancel{token.cancel()}
            return try AnalysisStore.run(project:root,job:job,source:source,mode:mode,python:URL(fileURLWithPath:python),script:script,assets:root,apk:"fixture.apk",bpm:90,key:"C major",token:token)
        }
        let midi=try run(.midi)
        XCTAssertEqual(midi[source]?.midi?.bpm,90)
        let result=try run(.identify)
        XCTAssertEqual(result[source]?.midi,midi[source]?.midi)
        XCTAssertEqual(result[source]?.identification?.hits.first?.label,"Piano")
        XCTAssertEqual(try AnalysisStore.load(project:root,stems:stems),result)
        XCTAssertThrowsError(try run(.midi,true))
        XCTAssertEqual(try AnalysisStore.load(project:root,stems:stems),result)
        try "raise RuntimeError('failed fixture')".write(to:script,atomically:true,encoding:.utf8)
        XCTAssertThrowsError(try run(.identify))
        XCTAssertEqual(try AnalysisStore.load(project:root,stems:stems),result)
        var newer=paths
        newer["piano"]="AIJobs/new/stems/piano.wav"
        XCTAssertTrue(try AnalysisStore.load(project:root,stems:StemResult(base:paths,active:newer)).isEmpty)
        XCTAssertThrowsError(try AnalysisStore.midiURL("../outside.mid",project:root))
    }
}
