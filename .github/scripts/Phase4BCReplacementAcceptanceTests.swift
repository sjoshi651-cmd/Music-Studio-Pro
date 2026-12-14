import XCTest
import Foundation
import AVFoundation
import CryptoKit
@testable import StudioCore

final class Phase4BCReplacementAcceptanceTests:XCTestCase {
    private func digest(_ url:URL)throws->SHA256.Digest {SHA256.hash(data:try Data(contentsOf:url))}
    private func checkAudio(_ url:URL)throws {
        let f=try AVAudioFile(forReading:url)
        XCTAssertEqual(f.length,132300)
        XCTAssertEqual(f.fileFormat.sampleRate,44100)
        XCTAssertEqual(f.fileFormat.channelCount,2)
        let b=try XCTUnwrap(AVAudioPCMBuffer(pcmFormat:f.processingFormat,frameCapacity:4096))
        try f.read(into:b)
        let samples=try XCTUnwrap(b.floatChannelData)
        let count=Int(b.frameLength)
        XCTAssertTrue((0..<count).contains{abs(samples[0][$0])>0.0001})
    }
    func testManualAndBestNextBestWithRealBundledSoundFont()throws {
        let env=ProcessInfo.processInfo.environment
        let app=URL(fileURLWithPath:try XCTUnwrap(env["MSP_PHASE4_APP"]))
        let fixture=URL(fileURLWithPath:try XCTUnwrap(env["MSP_PHASE4_FIXTURE"]))
        let resources=app.appendingPathComponent("Contents/Resources")
        let bundle=resources.appendingPathComponent("OfflineBundle")
        let assets=bundle.appendingPathComponent("VerifiedAssets")
        let sf=assets.appendingPathComponent("soundfonts/GeneralUser-GS.sf2")
        let apk=bundle.appendingPathComponent("original-release.apk").path
        let helper=bundle.appendingPathComponent("Native/studio-synth")
        let python=bundle.appendingPathComponent("Runtime/python/bin/python3.11")
        let script=resources.appendingPathComponent("Engine/desktop_replacement.py")
        let fm=FileManager.default,root=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try fm.createDirectory(at:root,withIntermediateDirectories:true)
        defer{try? fm.removeItem(at:root)}
        let fontRoot=root.appendingPathComponent("Fonts")
        try fm.createDirectory(at:fontRoot,withIntermediateDirectories:true)
        // An installed copy of the exact genuine bank must not create duplicate identities.
        let imported=fontRoot.appendingPathComponent("renamed-general-user.sf2")
        try fm.copyItem(at:sf,to:imported)
        let reserved=fontRoot.appendingPathComponent("SSCANINDIA-test-fixture.sf2")
        try fm.copyItem(at:fixture.appendingPathComponent("reserved-fixture.sf2"),to:reserved)
        var paths:[String:String]=[:]
        for name in AIJob.baseNames {
            let rel="AIJobs/fixture/stems/"+name+".wav"
            let dst=root.appendingPathComponent(rel)
            try fm.createDirectory(at:dst.deletingLastPathComponent(),withIntermediateDirectories:true)
            try fm.copyItem(at:fixture.appendingPathComponent("piano.wav"),to:dst)
            paths[name]=rel
        }
        let stems=StemResult(base:paths,active:paths)
        let source=try XCTUnwrap(paths["piano"])
        try JSONEncoder().encode(stems).write(to:root.appendingPathComponent("ai-result.json"))
        let midi="AnalysisJobs/fixture/stem.mid"
        let midiURL=root.appendingPathComponent(midi)
        try fm.createDirectory(at:midiURL.deletingLastPathComponent(),withIntermediateDirectories:true)
        try fm.copyItem(at:fixture.appendingPathComponent("stem.mid"),to:midiURL)
        try AnalysisStore.validateMIDI(midiURL)
        let index=root.appendingPathComponent("stem-analysis.json")
        let record:[String:Any]=[source:["midiPath":midi,"midi":["noteCount":3,"bpm":120,"key":""]]]
        try JSONSerialization.data(withJSONObject:record).write(to:index)
        let analyses=try AnalysisStore.load(project:root,stems:stems)
        let initialMIDI=try digest(midiURL),initialAnalysis=try digest(index)
        let originalHashes=try paths.mapValues{try digest(AIJob.safeFile($0,in:root))}
        func replacements()throws->[String:ReplacementRecord]{
            try ReplacementStore.load(project:root,stems:stems,analyses:analyses)
        }
        func catalog(_ font:URL)throws->[InstrumentPreset] {
            let job=try ReplacementStore.makeDirectory(project:root)
            let result=try ReplacementStore.catalog(project:root,job:job,font:font,fontRoot:fontRoot,assets:assets,apk:apk,python:python,script:script,token:JobCancellation(flag:job.appendingPathComponent("cancel")))
            XCTAssertFalse(fm.fileExists(atPath:job.path))
            return result
        }
        let presets=try catalog(sf)
        XCTAssertGreaterThan(presets.count,100)
        XCTAssertTrue(presets.allSatisfy{$0.bank != 128})
        XCTAssertEqual(try catalog(imported),presets)
        XCTAssertTrue(try catalog(reserved).isEmpty)
        let renamed=fontRoot.appendingPathComponent("renamed-reserved-test-fixture.sf2")
        try fm.moveItem(at:reserved,to:renamed)
        XCTAssertTrue(try catalog(renamed).isEmpty)
        let piano=try XCTUnwrap(presets.first{$0.bank==0 && $0.program==0})
        let violin=try XCTUnwrap(presets.first{$0.bank==0 && $0.program==40})
        func preview(_ preset:InstrumentPreset,_ cancel:Bool=false,_ font:URL?=nil)throws->ReplacementRecord {
            let job=try ReplacementStore.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            if cancel{token.cancel()}
            do {
                return try ReplacementStore.preview(project:root,job:job,source:source,midi:midi,font:font ?? sf,fontRoot:fontRoot,assets:assets,apk:apk,preset:preset,helper:helper,python:python,script:script,token:token)
            }catch{XCTAssertFalse(fm.fileExists(atPath:job.path));throw error}
        }
        let a=try preview(piano)
        let aURL=try ReplacementStore.audioURL(a,project:root)
        try checkAudio(aURL)
        XCTAssertTrue(try replacements().isEmpty)
        XCTAssertEqual(try ReplacementStore.confirm(a,project:root)[source],a)
        let b=try preview(violin)
        let bURL=try ReplacementStore.audioURL(b,project:root)
        try checkAudio(bURL)
        XCTAssertNotEqual(try digest(aURL),try digest(bURL))
        XCTAssertEqual(try replacements()[source],a)
        XCTAssertThrowsError(try preview(violin,true))
        XCTAssertThrowsError(try preview(piano,false,renamed))
        XCTAssertEqual(try replacements()[source],a)
        XCTAssertEqual(try ReplacementStore.confirm(b,project:root)[source],b)
        XCTAssertEqual(try replacements()[source],b)
        XCTAssertTrue(try ReplacementStore.keepOriginal(source,project:root).isEmpty)
        XCTAssertTrue(try replacements().isEmpty)
        XCTAssertEqual(try ReplacementStore.confirm(a,project:root)[source],a)
        print("PHASE4B_REAL manual catalog, reserved rename, non-silent preview, confirm, keep original and cancellation passed; presets=\(presets.count)")
        func histories()throws->[String:BestTrackHistory] {
            try BestInstrumentStore.load(project:root,stems:stems,analyses:analyses)
        }
        func next(_ reset:Bool=false,_ cancel:Bool=false)throws->BestOutcome {
            let job=try ReplacementStore.makeDirectory(project:root)
            let token=JobCancellation(flag:job.appendingPathComponent("cancel"))
            if cancel{token.cancel()}
            do {
                let result=try BestInstrumentStore.next(project:root,job:job,source:source,stem:"piano",reset:reset,fontRoot:fontRoot,assets:assets,apk:apk,helper:helper,python:python,script:script,token:token)
                if result.preview==nil{XCTAssertFalse(fm.fileExists(atPath:job.path))}
                return result
            }catch{XCTAssertFalse(fm.fileExists(atPath:job.path));throw error}
        }
        let first=try next(true)
        let firstPreview=try XCTUnwrap(first.preview)
        let history=try XCTUnwrap(first.histories[source]?.history)
        try history.validate()
        XCTAssertGreaterThan(history.ranked.count,2)
        XCTAssertLessThanOrEqual(history.ranked.count,24)
        XCTAssertEqual(Set(history.ranked.map(\.identity)).count,history.ranked.count)
        // No extra banks: only the verified GeneralUser copy is eligible.
        let genuineHash=try digest(sf).map{String(format:"%02x",$0)}.joined()
        XCTAssertTrue(history.ranked.allSatisfy{$0.sha256==genuineHash && $0.preset.bank != 128})
        XCTAssertEqual(history.tried.count,1)
        XCTAssertEqual(firstPreview.preset,history.ranked[0].preset)
        try checkAudio(ReplacementStore.audioURL(firstPreview,project:root))
        XCTAssertEqual(try histories(),first.histories)
        XCTAssertEqual(try replacements()[source],a)
        XCTAssertThrowsError(try next(false,true))
        XCTAssertEqual(try histories(),first.histories)
        var last=first
        var observed=Set(history.tried)
        // Follow the complete saved ranking, never manually seed or truncate its history.
        for _ in 0..<history.ranked.count {
            if last.preview==nil{break}
            let before=try XCTUnwrap(last.histories[source]?.history)
            let result=try next()
            let after=try XCTUnwrap(result.histories[source]?.history)
            XCTAssertEqual(after.ranked,history.ranked)
            XCTAssertTrue(Set(before.tried).isSubset(of:Set(after.tried)))
            if let p=result.preview {
                let id="\(genuineHash):\(p.preset.bank):\(p.preset.program)"
                XCTAssertTrue(observed.insert(id).inserted)
                XCTAssertEqual(after.tried.last,id)
                try checkAudio(ReplacementStore.audioURL(p,project:root))
            }
            XCTAssertEqual(try histories(),result.histories)
            XCTAssertEqual(try replacements()[source],a)
            last=result
        }
        XCTAssertNil(last.preview)
        let exhausted=try XCTUnwrap(last.histories[source]?.history)
        XCTAssertTrue(exhausted.exhausted)
        XCTAssertEqual(Set(exhausted.tried),Set(history.ranked.map(\.identity)))
        let again=try next()
        XCTAssertNil(again.preview);XCTAssertEqual(again.histories,last.histories)
        let reset=try next(true)
        let resetPreview=try XCTUnwrap(reset.preview)
        XCTAssertEqual(reset.histories[source]?.history.tried.count,1)
        XCTAssertEqual(try ReplacementStore.confirm(resetPreview,project:root)[source],resetPreview)
        XCTAssertEqual(try replacements()[source],resetPreview)
        XCTAssertEqual(try digest(midiURL),initialMIDI)
        XCTAssertEqual(try digest(index),initialAnalysis)
        XCTAssertEqual(try paths.mapValues{try digest(AIJob.safeFile($0,in:root))},originalHashes)
        print("PHASE4C_REAL full best ranking, unique next-best, persistence, exhaustion, reset and confirm passed; ranked=\(history.ranked.count); previews=\(observed.count)")
    }
}
