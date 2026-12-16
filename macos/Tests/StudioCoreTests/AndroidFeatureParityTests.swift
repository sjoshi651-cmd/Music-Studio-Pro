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
    func testTempoAndKey(){
        let rate=22050,analysis=MusicTempoAnalysis()
        for start in stride(from:0,to:rate*12,by:4096){
            let pcm=(0..<min(4096,rate*12-start)).map{i -> Float in
                let t=Double(start+i)/Double(rate)
                let chord=0.23*sin(2*Double.pi*261.6256*t)+0.12*sin(2*Double.pi*329.6276*t)+0.15*sin(2*Double.pi*391.9954*t)
                return Float(chord*(0.25+0.75*exp(-t.truncatingRemainder(dividingBy:0.5)*25)))
            }
            analysis.accept(pcm,sampleRate:rate,channels:1)
        }
        let result=analysis.finish()
        XCTAssertEqual(result.bpm ?? 0,120,accuracy:4)
        XCTAssertEqual(result.key,"C major")
        let silence=MusicTempoAnalysis()
        silence.accept([Float](repeating:0,count:rate*3),sampleRate:rate,channels:1)
        XCTAssertNil(silence.finish().bpm);XCTAssertNil(silence.finish().key)
    }
    func testEditingStateRoundTripAndStaleChoices() throws {
        let state=ProjectEditingState(bpm:123,key:"C major",selectedTargets:["wind","unknown"],useDrum:true,originalGroup:["a","old"],midiSelection:["a","b"],midiGroup:["a","old"],groupChoices:["a":.confirmed,"b":.preview])
        let decoded=try JSONDecoder().decode(ProjectEditingState.self,from:JSONEncoder().encode(state))
        XCTAssertEqual(decoded,state)
        let valid=decoded.validated(active:["a","b"],midi:["a","b"],confirmed:["a"],previews:[],targets:["wind"])
        XCTAssertEqual(valid.originalGroup,["a"])
        XCTAssertEqual(valid.midiGroup,["a"])
        XCTAssertEqual(valid.selectedTargets,["wind"])
        XCTAssertEqual(valid.groupChoices,["a":.confirmed])
    }

}
