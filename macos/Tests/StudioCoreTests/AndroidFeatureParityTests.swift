import XCTest
import Foundation
@testable import StudioCore

final class AndroidFeatureParityTests:XCTestCase {
    func testInstrumentCategoriesAndGMFallback(){
        XCTAssertEqual(InstrumentLabels.category("Reed Organ"),"Harmonium")
        XCTAssertEqual(InstrumentLabels.category("Sarangi"),"Sarangi")
        XCTAssertEqual(InstrumentLabels.category("Santoor"),"Santoor")
        XCTAssertEqual(InstrumentLabels.category("Bansuri flute"),"Flute")
        XCTAssertEqual(InstrumentLabels.category("Custom Bank",bank:0,program:111),"Shehnai")
        XCTAssertEqual(InstrumentLabels.category("Custom Bank",bank:2,program:111),"Custom Bank")
        XCTAssertEqual(InstrumentLabels.icon("Custom Bank"),"🎵")
    }
    func testAllSortsAndCustomPresetsRemainVisible(){
        let a=LibraryPreset(font:"/A.sf2",preset:.init(name:"Tabla",bank:1,program:0),bytes:10,modified:Date(timeIntervalSince1970:1))
        let b=LibraryPreset(font:"/B.sf2",preset:.init(name:"Piano",bank:0,program:0),bytes:20,modified:Date(timeIntervalSince1970:2))
        let c=LibraryPreset(font:"/C.sf2",preset:.init(name:"Custom",bank:1,program:0),bytes:5,modified:Date(timeIntervalSince1970:3))
        for order in LibraryOrder.allCases {
            let rows=LibraryBrowser.filter([c,a,b],order:order)
            XCTAssertEqual(rows.count,3)
            XCTAssertEqual(rows.last?.id,c.id)
        }
        XCTAssertEqual(LibraryBrowser.filter([a,b,c],order:.sizeAsc).first?.id,a.id)
        XCTAssertEqual(LibraryBrowser.filter([a,b,c],order:.dateDesc).first?.id,b.id)
        XCTAssertEqual(LibraryBrowser.filter([a,b,c],query:"tabla",category:"Tabla").map(\.id),[a.id])
        XCTAssertTrue(LibraryBrowser.categories([a,b,c]).contains("Custom"))
        XCTAssertEqual(LibraryBrowser.nextVisibleCount(total:95,shown:0,lastVisible:0),30)
        XCTAssertEqual(LibraryBrowser.nextVisibleCount(total:95,shown:30,lastVisible:24),30)
        XCTAssertEqual(LibraryBrowser.nextVisibleCount(total:95,shown:30,lastVisible:25),60)
        XCTAssertEqual(LibraryBrowser.nextVisibleCount(total:95,shown:90,lastVisible:89),95)
    }
}
