import XCTest
import Foundation
@testable import StudioCore

final class BestInstrumentTests:XCTestCase {
    func testHistoryIdentityAndExhaustion() throws {
        let a=RankedInstrument(font:"a.sf2",sha256:String(repeating:"a",count:64),preset:InstrumentPreset(name:"Piano",bank:0,program:0))
        let b=RankedInstrument(font:"a.sf2",sha256:a.sha256,preset:InstrumentPreset(name:"Violin",bank:0,program:40))
        let history=BestHistory(ranked:[a,b],tried:[a.identity])
        try history.validate()
        XCTAssertFalse(history.exhausted)
        XCTAssertEqual(try JSONDecoder().decode(BestHistory.self,from:JSONEncoder().encode(history)),history)
        let done=BestHistory(ranked:[a,b],tried:[a.identity,b.identity])
        try done.validate()
        XCTAssertTrue(done.exhausted)
        let copy=RankedInstrument(font:"renamed.sf2",sha256:a.sha256,preset:a.preset)
        XCTAssertThrowsError(try BestHistory(ranked:[a,copy],tried:[]).validate())
        XCTAssertThrowsError(try BestHistory(ranked:[a],tried:[b.identity]).validate())
    }
}
