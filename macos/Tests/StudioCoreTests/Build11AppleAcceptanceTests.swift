import XCTest
import Foundation
import AVFoundation
@testable import StudioCore

final class Build11AppleAcceptanceTests:XCTestCase {
    private func wave(_ url:URL,_ value:Int16)throws {
        var data=Data("RIFF".utf8)
        func le<T:FixedWidthInteger>(_ n:T){var v=n.littleEndian;withUnsafeBytes(of:&v){data.append(contentsOf:$0)}}
        let frames=44100
        le(UInt32(36+frames*4));data.append(Data("WAVEfmt ".utf8));le(UInt32(16))
        le(UInt16(1));le(UInt16(2));le(UInt32(44100));le(UInt32(176400));le(UInt16(4));le(UInt16(16))
        data.append(Data("data".utf8));le(UInt32(frames*4))
        for _ in 0..<(frames*2){le(value)}
        try FileManager.default.createDirectory(at:url.deletingLastPathComponent(),withIntermediateDirectories:true)
        try data.write(to:url)
    }
    func testResetNestedSoundFontsAndApplePlaybackClock()throws {
        let fm=FileManager.default
        let root=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try fm.createDirectory(at:root,withIntermediateDirectories:true)
        defer{try? fm.removeItem(at:root)}
        var base:[String:String]=[:]
        for n in AIJob.baseNames{
            let path="AIJobs/base/"+n+".wav";try wave(root.appendingPathComponent(path),1000);base[n]=path
        }
        var active=base
        active.removeValue(forKey:"other");active.removeValue(forKey:"drums")
        for n in ["kick","snare","toms","hh","cymbals","drums_residual","violin","other_residual"] {
            let path="AIJobs/refined/"+n+".wav";try wave(root.appendingPathComponent(path),100);active[n]=path
        }
        try JSONEncoder().encode(StemResult(base:base,active:active)).write(to:root.appendingPathComponent("ai-result.json"))
        let original=try Data(contentsOf:root.appendingPathComponent(base["drums"]!))
        let reset=try AIJob.resetRefinement(project:root,parent:"drums")
        XCTAssertEqual(reset.active["violin"],active["violin"])
        XCTAssertNil(reset.active["hh"]);XCTAssertNil(reset.active["kick"])
        XCTAssertNotEqual(reset.active["drums"],base["drums"])
        XCTAssertEqual(try Data(contentsOf:AIJob.safeFile(reset.active["drums"]!,in:root)),original)
        XCTAssertEqual(try AIJob.load(project:root),reset)
        let out=root.appendingPathComponent("group.wav")
        _=try PCMFinalMixer.render(inputs:[AIJob.safeFile(reset.active["drums"]!,in:root),AIJob.safeFile(reset.active["violin"]!,in:root)],output:out)
        let player=try AVAudioPlayer(contentsOf:out)
        XCTAssertEqual(player.duration,1,accuracy:0.001)
        player.currentTime=0.35
        XCTAssertEqual(player.currentTime,0.35,accuracy:0.02)
        player.pause();player.currentTime=0.7
        XCTAssertEqual(player.currentTime,0.7,accuracy:0.02)
        player.stop()
        let sf=root.appendingPathComponent("SSCANINDIA-fixture.sf2")
        try Data([82,73,70,70,4,0,0,0,115,102,98,107]).write(to:sf)
        let store=try SoundFontStore(root:root.appendingPathComponent("Fonts"))
        let installed=try store.install(sf,name:"Renamed",subfolders:["Bank","Subbank"])
        XCTAssertTrue(installed.name.contains("sscanindia"))
        XCTAssertEqual(try store.list().map(\.id),[installed.id])
        XCTAssertEqual(try Data(contentsOf:installed.url),try Data(contentsOf:sf))
        XCTAssertThrowsError(try store.install(sf,name:"../escape",subfolders:["Bank"]))
        XCTAssertEqual(store.uninstallSelected([installed.id]).removed,1)
        XCTAssertTrue(fm.fileExists(atPath:sf.path))
        let activity=ProcessInfo.processInfo.beginActivity(options:.userInitiated,reason:"Build 11 native acceptance")
        ProcessInfo.processInfo.endActivity(activity)
        print("BUILD11_APPLE_ACCEPTANCE reset, nested SF2, AVAudioPlayer seek and activity API passed; physical audio output not measured")
    }
}
