import XCTest
import Foundation
import AVFoundation
@testable import StudioCore

final class StudioStoreTests: XCTestCase {
    func testProjectRoundTrip() throws {
        let root=FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at:root,withIntermediateDirectories:true)
        defer {try? FileManager.default.removeItem(at:root)}
        let source=root.appendingPathComponent("sample.wav")
        let format=try XCTUnwrap(AVAudioFormat(commonFormat:.pcmFormatFloat32,sampleRate:44100,channels:2,interleaved:false))
        let buffer=try XCTUnwrap(AVAudioPCMBuffer(pcmFormat:format,frameCapacity:1024))
        buffer.frameLength=1024
        for channel in 0..<2 { for i in 0..<1024 { buffer.floatChannelData![channel][i]=Float(i%32)/64 } }
        do { let f=try AVAudioFile(forWriting:source,settings:format.settings);try f.write(from:buffer) }
        let store=try ProjectStore(root:root.appendingPathComponent("projects"))
        var a=try store.importAudio(source,name:"First")
        let b=try store.importAudio(source,name:"Second")
        XCTAssertNotEqual(a.id,b.id)
        a.lastPreset=PresetSelection(soundFont:"test.sf2",bank:0,program:40)
        a.replacementHistory=["violin":[a.lastPreset!]]
        try store.save(a)
        try FileManager.default.removeItem(at:source)
        XCTAssertEqual(try store.load(a.id),a)
        XCTAssertNil(try store.load(b.id).lastPreset)
        XCTAssertEqual(try store.list().count,2)
        XCTAssertEqual(try AudioInfo(url:store.audioURL(a)).channels,2)
    }
    func testSelectedUninstallAndSizeLimit() throws {
        let root=FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at:root,withIntermediateDirectories:true)
        defer {try? FileManager.default.removeItem(at:root)}
        let source=root.appendingPathComponent("sample.sf2")
        try Data([82,73,70,70,4,0,0,0,115,102,98,107]).write(to:source)
        let store=try SoundFontStore(root:root.appendingPathComponent("installed"))
        let a=try store.install(source);let b=try store.install(source)
        XCTAssertEqual(try store.list().count,2)
        XCTAssertEqual(Set(try store.list().map(\.id)),Set([a.id,b.id]))
        let alias=root.appendingPathComponent("installed-alias")
        try FileManager.default.createSymbolicLink(at:alias,withDestinationURL:root.appendingPathComponent("installed"))
        let aliasStore=try SoundFontStore(root:alias)
        XCTAssertEqual(Set(try aliasStore.list().map(\.id)),Set([a.id,b.id]))
        XCTAssertEqual(aliasStore.uninstallSelected([a.id]).removed,1)
        XCTAssertEqual(try store.list().map(\.id),[b.id])
        XCTAssertTrue(FileManager.default.fileExists(atPath:source.path))
        XCTAssertNoThrow(try SoundFontStore.validateSize(1_500_000_000))
        XCTAssertThrowsError(try SoundFontStore.validateSize(1_500_000_001))
        XCTAssertThrowsError(try SoundFontStore.validateSize(11))
        XCTAssertEqual(store.uninstallSelected([source.path]).removed,0)
    }
}
