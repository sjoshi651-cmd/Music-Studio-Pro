import XCTest
import Foundation
@testable import StudioCore

final class RecoveryTests:XCTestCase {
    private func withIndex(_ body:(URL)throws->Void)throws {
        let dir=FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at:dir,withIntermediateDirectories:false)
        defer{try? FileManager.default.removeItem(at:dir)}
        try body(dir.appendingPathComponent("index.json"))
    }
    private func validate(_ data:Data)throws->Int {
        let value=try JSONDecoder().decode(Int.self,from:data)
        guard value>0 else{throw StudioError.invalid("Invalid value")}
        return value
    }
    func testRecoveryPreservesDamagedIndex()throws {
        try withIndex{url in
            try RecoverableIndex.write(Data("1".utf8),to:url)
            try RecoverableIndex.write(Data("2".utf8),to:url)
            XCTAssertEqual(try RecoverableIndex.read(url,validate:validate),2)
            try Data("broken".utf8).write(to:url)
            XCTAssertEqual(try RecoverableIndex.read(url,validate:validate),1)
            XCTAssertEqual(try Data(contentsOf:url),Data("1".utf8))
            let files=try FileManager.default.contentsOfDirectory(at:url.deletingLastPathComponent(),includingPropertiesForKeys:nil)
            let damaged=try XCTUnwrap(files.first{ $0.lastPathComponent.contains(".damaged-") })
            XCTAssertEqual(try Data(contentsOf:damaged),Data("broken".utf8))
        }
    }
    func testNeverRestoreMissingOrInvalidBackup()throws {
        try withIndex{url in
            try Data("1".utf8).write(to:RecoverableIndex.backupURL(url))
            XCTAssertThrowsError(try RecoverableIndex.read(url,validate:validate))
            XCTAssertFalse(FileManager.default.fileExists(atPath:url.path))
            try Data("-1".utf8).write(to:RecoverableIndex.backupURL(url))
            try Data("broken".utf8).write(to:url)
            XCTAssertThrowsError(try RecoverableIndex.read(url,validate:validate))
            XCTAssertEqual(try Data(contentsOf:url),Data("broken".utf8))
        }
    }
    func testRefinementPreflight() {
        for target in AIJob.targets {
            XCTAssertNil(StudioWorkflow.refinementProblem([target],drumsep:false))
        }
        let invalid:[Set<String>]=[["wind","flute"],["strings","violin"],["guitar","electric-guitar"],["vocal","back-vocal"],["piano","digital-piano"],["drums","kick"],["unknown"]]
        for targets in invalid {
            XCTAssertNotNil(StudioWorkflow.refinementProblem(targets,drumsep:false))
        }
        XCTAssertNotNil(StudioWorkflow.refinementProblem(["kick"],drumsep:true))
        XCTAssertNil(StudioWorkflow.refinementProblem(["wind","acoustic-guitar","bass"],drumsep:true))
    }
}
