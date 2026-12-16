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
        precondition(InstrumentLabels.knownCategories.count == 68)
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
        let rate=22050
        for bpm in [60,75,90,120,150,180,195] {
            let analysis=MusicTempoAnalysis(),period=60.0/Double(bpm)
            for start in stride(from:0,to:rate*16,by:4096){
                let count=min(4096,rate*16-start)
                let pcm=(0..<count).map{i -> Float in
                    let t=Double(start+i)/Double(rate)
                    let chord=0.23*sin(2*Double.pi*261.6256*t)+0.12*sin(2*Double.pi*329.6276*t)+0.15*sin(2*Double.pi*391.9954*t)
                    return Float(chord*(0.25+0.75*exp(-t.truncatingRemainder(dividingBy:period)*25)))
                }
                analysis.accept(pcm,sampleRate:rate,channels:1)
            }
            let result=analysis.finish()
            precondition(result.bpm != nil && abs(result.bpm!-Double(bpm))<=4,"Tempo mismatch at \(bpm): \(String(describing:result.bpm))")
            if bpm==120{precondition(result.key=="C major")}
            print("Tempo \(bpm): \(result.bpm!)")
        }
        let silence=MusicTempoAnalysis()
        silence.accept([Float](repeating:0,count:rate*3),sampleRate:rate,channels:1)
        precondition(silence.finish().bpm==nil && silence.finish().key==nil)
        let state=ProjectEditingState(bpm:123,key:"C major",selectedTargets:["wind","unknown"],useDrum:true,originalGroup:["a","old"],midiSelection:["a","b"],midiGroup:["a","old"],groupChoices:["a":.confirmed,"b":.preview])
        let decoded=try! JSONDecoder().decode(ProjectEditingState.self,from:JSONEncoder().encode(state))
        precondition(decoded==state)
        let validated=decoded.validated(active:["a","b"],midi:["a","b"],confirmed:["a"],previews:[],targets:["wind"])
        precondition(validated.selectedTargets==["wind"] && validated.originalGroup==["a"] && validated.midiGroup==["a"] && validated.groupChoices==["a":.confirmed])
        print("ANDROID_MAC_PARITY_TEMPO_STATE PASS")
        let targets=DetectedInstrumentPolicy.otherTargets.union(["guitar","vocal","bass","drums","piano"])
        precondition(DetectedInstrumentPolicy.otherTargets.count==39)
        precondition(DetectedInstrumentPolicy.resolve("Hi Hat",targets:targets)=="hh")
        precondition(DetectedInstrumentPolicy.resolve("Singing",targets:targets)=="vocal")
        precondition(DetectedInstrumentPolicy.resolve("Fiddle",targets:targets)=="violin")
        precondition(DetectedInstrumentPolicy.resolve("Unknown Noise",targets:targets)==nil)
        let selected=DetectedInstrumentPolicy.selectOther(explicit:["wind"],labels:["Flute","Violin","Bass","Ride Cymbal"],targets:targets){candidate in
            !(candidate.contains("wind") && candidate.contains("flute"))
        }
        precondition(selected==["wind","violin"])
        let base=["other":"mixed","vocals":"voice","piano":"piano"]
        let active=["cymbals":"combined","violin":"violin","other_residual":"residual"]
        precondition(DetectedInstrumentPolicy.audition("ride",basePaths:base,active:active)?.combined==true)
        precondition(DetectedInstrumentPolicy.audition("violin",basePaths:base,active:active)?.path=="violin")
        precondition(DetectedInstrumentPolicy.audition("vocal",basePaths:base,active:active)?.path=="voice")
        precondition(DetectedInstrumentPolicy.audition("flute",basePaths:base,active:active)==nil)
        precondition(DetectedInstrumentPolicy.audition("other",basePaths:base,active:active)==nil)
        print("ANDROID_MAC_DETECTION_ROUTING PASS")
    }
}
