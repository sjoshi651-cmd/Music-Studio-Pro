import XCTest
import Foundation
import AVFoundation
import CryptoKit
@testable import StudioCore

final class Phase2DesktopAcceptanceTests:XCTestCase {
    private func hash(_ url:URL)throws -> SHA256.Digest {
        SHA256.hash(data:try Data(contentsOf:url))
    }
    private func pcm(_ url:URL)throws->[Int] {
        let data=try Data(contentsOf:url)
        XCTAssertGreaterThanOrEqual(data.count,48)
        XCTAssertEqual(String(decoding:data.prefix(4),as:UTF8.self),"RIFF")
        XCTAssertEqual(String(decoding:data[36..<40],as:UTF8.self),"data")
        return stride(from:44,to:data.count,by:2).map {
            Int(Int16(bitPattern:UInt16(data[$0]) | (UInt16(data[$0+1])<<8)))
        }
    }
    func testRealBundledDesktopSeparationRefinementAndTransactions()throws {
        guard let path=ProcessInfo.processInfo.environment["MSP_PHASE2_APP"] else {
            XCTFail("Required verified app path missing");return
        }
        let fm=FileManager.default
        let temp=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try fm.createDirectory(at:temp,withIntermediateDirectories:true)
        defer{try? fm.removeItem(at:temp)}
        let resources=URL(fileURLWithPath:path).appendingPathComponent("Contents/Resources")
        let bundle=resources.appendingPathComponent("OfflineBundle")
        let python=bundle.appendingPathComponent("Runtime/python/bin/python3.11")
        let assets=bundle.appendingPathComponent("VerifiedAssets")
        let apk=bundle.appendingPathComponent("original-release.apk").path
        let script=resources.appendingPathComponent("Engine/desktop_job.py")
        let source=temp.appendingPathComponent("source.wav")
        let fmt=try XCTUnwrap(AVAudioFormat(commonFormat:.pcmFormatFloat32,sampleRate:44100,channels:2,interleaved:false))
        let count:AVAudioFrameCount=44100
        let buffer=try XCTUnwrap(AVAudioPCMBuffer(pcmFormat:fmt,frameCapacity:count))
        buffer.frameLength=count
        for c in 0..<2 {
            for i in 0..<Int(count) {
                let t=Double(i)/44100
                buffer.floatChannelData![c][i]=Float(0.028*sin(2*Double.pi*Double(180+90*c)*t)+0.015*cos(2*Double.pi*Double(83+30*c)*t)*exp(-18*t))
            }
        }
        do {let f=try AVAudioFile(forWriting:source,settings:fmt.settings);try f.write(from:buffer)}
        let store=try ProjectStore(root:temp.appendingPathComponent("Projects"))
        let project=try store.importAudio(source,name:"Phase 2 acceptance fixture")
        let audio=try store.audioURL(project)
        let root=audio.deletingLastPathComponent()
        let sourceHash=try hash(audio)
        let first=try AIJob.makeDirectory(project:root)
        let base=try AIJob.run(source:audio,project:root,job:first,python:python,script:script,assets:assets,previous:nil,targets:[],drumsep:false,originalAPK:apk,token:JobCancellation(flag:first.appendingPathComponent("cancel")))
        XCTAssertEqual(Set(base.base.keys),AIJob.baseNames)
        XCTAssertEqual(base.base,base.active)
        XCTAssertEqual(try AIJob.load(project:root),base)
        let baseHashes=try base.base.mapValues{try hash(AIJob.safeFile($0,in:root))}
        print("PHASE2_DESKTOP real SW project publication passed")
        let refinedJob=try AIJob.makeDirectory(project:root)
        let refined=try AIJob.run(source:audio,project:root,job:refinedJob,python:python,script:script,assets:assets,previous:base,targets:["wind","strings","acoustic-guitar"],drumsep:true,originalAPK:apk,token:JobCancellation(flag:refinedJob.appendingPathComponent("cancel")))
        let expected:Set<String>=["bass","vocals","piano","wind","strings","other_residual","acoustic-guitar","guitar_residual","kick","snare","cymbals","toms","drums_residual"]
        XCTAssertEqual(Set(refined.active.keys),expected)
        XCTAssertEqual(refined.base,base.base)
        XCTAssertEqual(try AIJob.load(project:root),refined)
        let progress=try JSONDecoder().decode(AIProgress.self,from:Data(contentsOf:refinedJob.appendingPathComponent("progress.json")))
        XCTAssertEqual(progress.stage,"Complete");XCTAssertEqual(progress.done,progress.total)
        for (parent,children) in [("drums",["kick","snare","cymbals","toms","drums_residual"]),("other",["wind","strings","other_residual"]),("guitar",["acoustic-guitar","guitar_residual"])] {
            let original=try pcm(AIJob.safeFile(XCTUnwrap(base.base[parent]),in:root))
            var summed=[Int](repeating:0,count:original.count)
            for child in children {
                let samples=try pcm(AIJob.safeFile(XCTUnwrap(refined.active[child]),in:root))
                XCTAssertEqual(samples.count,summed.count)
                guard samples.count==summed.count else{throw StudioError.invalid("Unaligned acceptance result")}
                for i in summed.indices{summed[i]+=samples[i]}
            }
            XCTAssertEqual(summed,original)
        }
        print("PHASE2_DESKTOP real DrumSep plus three specialists and exact PCM residual passed")
        let before=try hash(root.appendingPathComponent("ai-result.json"))
        func fail(_ targets:[String],_ drums:Bool,_ cancel:Bool,_ pinned:String)throws {
            let job=try AIJob.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            if cancel{token.cancel()}
            XCTAssertThrowsError(try AIJob.run(source:audio,project:root,job:job,python:python,script:script,assets:assets,previous:refined,targets:targets,drumsep:drums,originalAPK:pinned,token:token))
            XCTAssertFalse(fm.fileExists(atPath:job.path))
            XCTAssertEqual(try hash(root.appendingPathComponent("ai-result.json")),before)
            XCTAssertEqual(try AIJob.load(project:root),refined)
        }
        try fail(["kick"],true,false,apk)
        try fail(["wind"],false,false,audio.path)
        try fail(["wind"],false,true,apk)
        XCTAssertEqual(try store.load(project.id),project)
        XCTAssertEqual(try hash(audio),sourceHash)
        XCTAssertEqual(try base.base.mapValues{try hash(AIJob.safeFile($0,in:root))},baseHashes)
        print("PHASE2_DESKTOP project reopen, conflict, wrong APK, cancellation and original preservation passed")
    }
}
