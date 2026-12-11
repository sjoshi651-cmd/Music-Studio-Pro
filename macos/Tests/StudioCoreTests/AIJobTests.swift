import XCTest
import Foundation
import AVFoundation
@testable import StudioCore

final class AIJobTests:XCTestCase {
    private func fixture(_ root:URL,rate:Double=22050,channels:UInt32=1,count:AVAudioFrameCount=4410) throws -> URL {
        let source=root.appendingPathComponent("test.wav")
        let format=try XCTUnwrap(AVAudioFormat(commonFormat:.pcmFormatFloat32,sampleRate:rate,channels:channels,interleaved:false))
        let buffer=try XCTUnwrap(AVAudioPCMBuffer(pcmFormat:format,frameCapacity:count))
        buffer.frameLength=count
        for c in 0..<Int(channels) {
            for n in 0..<Int(count) {buffer.floatChannelData![c][n]=Float(sin(Double(n)*0.1))*0.2}
        }
        let f=try AVAudioFile(forWriting:source,settings:format.settings)
        try f.write(from:buffer)
        return source
    }
    func testCanonicalConversionAndCancellation() throws {
        let root=FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at:root,withIntermediateDirectories:true)
        defer {try? FileManager.default.removeItem(at:root)}
        let source=try fixture(root)
        let output=root.appendingPathComponent("canonical.wav")
        let frames=try CanonicalAudio.convert(source,to:output)
        XCTAssertGreaterThan(frames,0)
        XCTAssertLessThanOrEqual(abs(frames-8820),128)
        let data=try Data(contentsOf:output)
        XCTAssertEqual(data.count,44+Int(frames)*4)
        XCTAssertEqual(String(decoding:data.prefix(4),as:UTF8.self),"RIFF")
        XCTAssertEqual(String(decoding:data[36..<40],as:UTF8.self),"data")
        let audio=try AVAudioFile(forReading:output)
        XCTAssertEqual(audio.fileFormat.sampleRate,44100)
        XCTAssertEqual(audio.fileFormat.channelCount,2)
        XCTAssertEqual(audio.length,frames)
        // Mono source is explicitly duplicated to both channels.
        for i in stride(from:44,to:data.count,by:4) {
            XCTAssertEqual(data[i],data[i+2]);XCTAssertEqual(data[i+1],data[i+3])
        }
        XCTAssertTrue(data.dropFirst(44).contains {$0 != 0})
        let cancelled=root.appendingPathComponent("cancelled.wav")
        XCTAssertThrowsError(try CanonicalAudio.convert(source,to:cancelled,cancelled:{true}))
        XCTAssertFalse(FileManager.default.fileExists(atPath:cancelled.path))
    }
    func testMultiBufferExactEOFStereo() throws {
        let root=FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at:root,withIntermediateDirectories:true)
        defer {try? FileManager.default.removeItem(at:root)}
        let count:AVAudioFrameCount=32769
        let source=try fixture(root,rate:44100,channels:2,count:count)
        let output=root.appendingPathComponent("canonical.wav")
        XCTAssertEqual(try CanonicalAudio.convert(source,to:output),Int64(count))
        XCTAssertEqual(try Data(contentsOf:output).count,44+Int(count)*4)
        XCTAssertEqual(try AVAudioFile(forReading:output).length,Int64(count))
    }
    func testWorkerProcessTransaction() throws {
        guard let python=ProcessInfo.processInfo.environment["STUDIO_TEST_PYTHON"] else {
            throw XCTSkip("Set STUDIO_TEST_PYTHON to run external-process bridge test")
        }
        let root=FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at:root,withIntermediateDirectories:true)
        defer {try? FileManager.default.removeItem(at:root)}
        let source=try fixture(root,rate:44100,channels:2)
        let project=root.appendingPathComponent("project")
        try FileManager.default.createDirectory(at:project,withIntermediateDirectories:true)
        let script=root.appendingPathComponent("fixture.py")
        // Simulates the file protocol, not an AI model or a GUI click test.
        try """
        import json,sys,shutil
        from pathlib import Path
        j=Path(sys.argv[1]).parent
        p=j.parent.parent
        out=j/'stems'
        out.mkdir()
        names=['bass','drums','other','vocals','guitar','piano']
        result={}
        for n in names:
            f=out/(n+'.wav')
            shutil.copyfile(j/'input.wav',f)
            result[n]=f.relative_to(p).as_posix()
        (j/'result.json').write_text(json.dumps({'base':result,'active':result}))
        """.write(to:script,atomically:true,encoding:.utf8)
        let job=try AIJob.makeDirectory(project:project)
        let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
        let result=try AIJob.run(source:source,project:project,job:job,python:URL(fileURLWithPath:python),script:script,assets:root,previous:nil,targets:[],drumsep:false,originalAPK:"",token:token)
        XCTAssertEqual(result.base.count,6)
        XCTAssertEqual(try AIJob.load(project:project),result)
        XCTAssertEqual(AIJob.targets.count,53)
        XCTAssertThrowsError(try AIJob.safeFile("../test.wav",in:project))
        let next=try AIJob.makeDirectory(project:project)
        let stop=JobCancellation(flag:next.appendingPathComponent("cancel"))
        stop.cancel()
        XCTAssertThrowsError(try AIJob.run(source:source,project:project,job:next,python:URL(fileURLWithPath:python),script:script,assets:root,previous:nil,targets:[],drumsep:false,originalAPK:"",token:stop))
        XCTAssertFalse(FileManager.default.fileExists(atPath:next.path))
        XCTAssertEqual(try AIJob.load(project:project),result)
        try "raise RuntimeError('fixture failure')".write(to:script,atomically:true,encoding:.utf8)
        let fail=try AIJob.makeDirectory(project:project)
        XCTAssertThrowsError(try AIJob.run(source:source,project:project,job:fail,python:URL(fileURLWithPath:python),script:script,assets:root,previous:nil,targets:[],drumsep:false,originalAPK:"",token:JobCancellation(flag:fail.appendingPathComponent("cancel"))))
        XCTAssertFalse(FileManager.default.fileExists(atPath:fail.path))
        XCTAssertEqual(try AIJob.load(project:project),result)
    }
}
