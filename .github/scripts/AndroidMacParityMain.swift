import Foundation

// Only the platform-neutral preset value type is provided here; source browser code is compiled unchanged.
public struct InstrumentPreset:Hashable {
    public let name:String
    public let bank:Int
    public let program:Int
    public var id:String{"\(bank):\(program)"}
}
@main struct ParityRunner {
    static func main() {
        precondition(InstrumentLabels.knownCategories.count == 65 || InstrumentLabels.knownCategories.count >= 60)
        precondition(InstrumentLabels.category("Reed Organ")=="Harmonium")
        precondition(InstrumentLabels.category("Sarangi")=="Sarangi")
        precondition(InstrumentLabels.category("Santoor")=="Santoor")
        precondition(InstrumentLabels.category("Bansuri flute")=="Flute")
        precondition(InstrumentLabels.category("Custom Bank",bank:0,program:111)=="Shehnai")
        precondition(InstrumentLabels.category("Custom Bank",bank:2,program:111)=="Custom Bank")
        let a=LibraryPreset(font:"/A.sf2",preset:.init(name:"Tabla",bank:1,program:0),bytes:10,modified:Date(timeIntervalSince1970:1))
        let b=LibraryPreset(font:"/B.sf2",preset:.init(name:"Piano",bank:0,program:0),bytes:20,modified:Date(timeIntervalSince1970:2))
        let c=LibraryPreset(font:"/C.sf2",preset:.init(name:"Custom",bank:1,program:0),bytes:5,modified:Date(timeIntervalSince1970:3))
        for order in LibraryOrder.allCases {
            let rows=LibraryBrowser.filter([c,a,b],order:order)
            precondition(rows.count==3 && rows.last?.id==c.id)
        }
        precondition(LibraryBrowser.filter([a,b,c],order:.sizeAsc).first?.id==a.id)
        precondition(LibraryBrowser.filter([a,b,c],order:.dateDesc).first?.id==b.id)
        precondition(LibraryBrowser.filter([a,b,c],query:"tabla",category:"Tabla").map(\.id)==[a.id])
        precondition(LibraryBrowser.nextVisibleCount(total:95,shown:30,lastVisible:24)==30)
        precondition(LibraryBrowser.nextVisibleCount(total:95,shown:30,lastVisible:25)==60)
        precondition(LibraryBrowser.nextVisibleCount(total:95,shown:90,lastVisible:89)==95)
        print("ANDROID_MAC_PARITY_BROWSER PASS; categories=\(InstrumentLabels.knownCategories.count), sorts=\(LibraryOrder.allCases.count)")
    }
}
