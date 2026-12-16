import Foundation

/// Display-only port of Android c730a25 InstrumentLabels and PresetBrowserCatalog.
public enum InstrumentLabels {
    private static let families:[(name:String,icon:String,terms:String)] = [
        ("Harmonium","🎹","harmonium|reed organ"),
        ("Harpsichord","🎹","harpsichord"),
        ("Accordion","🪗","accordion|bandoneon|concertina"),
        ("Harmonica","🎵","harmonica|mouth organ"),
        ("Piano","🎹","piano|pianoforte|grand|rhodes|wurlitzer|clavinet|clavi|honky tonk"),
        ("Organ","🎹","organ"),
        ("Synth","🎹","synth|pad|lead|sawtooth|square wave"),
        ("Keyboard","🎹","keyboard|keys|celesta"),
        ("Sitar","🎸","sitar"),
        ("Sarod","🎸","sarod"),
        ("Veena","🎸","veena|vina"),
        ("Tanpura","🎸","tanpura|tambura|tampura"),
        ("Mandolin","🎸","mandolin"),
        ("Ukulele","🎸","ukulele|uke"),
        ("Banjo","🪕","banjo"),
        ("Dobro","🎸","dobro|resonator"),
        ("Bass","🎸","bass guitar|electric bass|acoustic bass|fretless bass|slap bass|bass"),
        ("Double Bass","🎻","double bass|contrabass|upright bass"),
        ("Guitar","🎸","guitar|nylon guitar|steel guitar|strat|telecaster"),
        ("Violin","🎻","violin|fiddle"),
        ("Viola","🎻","viola"),
        ("Cello","🎻","cello|violoncello"),
        ("Sarangi","🎻","sarangi"),
        ("Esraj","🎻","esraj|dilruba"),
        ("Strings","🎻","strings|string ensemble|bowed strings|pizzicato|orchestra"),
        ("Harp","🪉","harp|koto|guzheng"),
        ("Santoor","🎵","santoor|santur|dulcimer"),
        ("Flute","🪈","flute|bansuri|piccolo|recorder|shakuhachi|ocarina|pan flute|whistle"),
        ("Clarinet","🎵","clarinet"),
        ("Oboe","🎵","oboe|english horn"),
        ("Bassoon","🎵","bassoon"),
        ("Shehnai","🎵","shehnai|shahnai|nadaswaram"),
        ("Saxophone","🎷","saxophone|sax"),
        ("Trumpet","🎺","trumpet|cornet|flugelhorn"),
        ("Trombone","🎺","trombone"),
        ("French Horn","🎺","french horn|horn"),
        ("Tuba","🎺","tuba|euphonium"),
        ("Brass","🎺","brass"),
        ("Woodwind","🪈","woodwind|wind"),
        ("Bagpipe","🎵","bagpipe|bagpipes"),
        ("Didgeridoo","🎵","didgeridoo"),
        ("Tabla","🪘","tabla|dayan|bayan"),
        ("Dholak","🪘","dholak|dholki"),
        ("Dhol","🪘","dhol"),
        ("Mridangam","🪘","mridangam|pakhawaj"),
        ("Ghatam","🪘","ghatam"),
        ("Congas","🪘","conga|congas|bongo|bongos"),
        ("Timpani","🥁","timpani"),
        ("Snare","🥁","snare"),
        ("Kick","🥁","kick|bass drum"),
        ("Tom","🥁","tom|toms"),
        ("Hi-hat","🥁","hi hat|hihat|hh"),
        ("Ride","🥁","ride|ride cymbal"),
        ("Crash","🥁","crash|crash cymbal"),
        ("Cymbals","🥁","cymbal|cymbals"),
        ("Drums","🥁","drum|drums|drum kit|kit|drumsep"),
        ("Tambourine","🪘","tambourine"),
        ("Triangle","🎵","triangle"),
        ("Maracas","🪇","maracas|shaker|cabasa"),
        ("Marimba","🎵","marimba"),
        ("Xylophone","🎵","xylophone"),
        ("Glockenspiel","🎵","glockenspiel"),
        ("Vibraphone","🎵","vibraphone|vibes"),
        ("Bells","🔔","bell|bells|chime|chimes|wind chimes"),
        ("Gong","🎵","gong|tam tam"),
        ("Percussion","🪇","percussion|castanet|claves|woodblock|agogo"),
        ("Vocals","🎤","vocal|vocals|voice|choir|singing|aah|ooh"),
        ("Sound Effects","🎵","effect|effects|noise|fx|soundscape")
    ]
    public static let fallbackIcon="🎵"
    public static func normalize(_ s:String)->String {
        s.lowercased(with:Locale(identifier:"en_US_POSIX")).replacingOccurrences(of:"[^\\p{L}\\p{N}]+",with:" ",options:.regularExpression).trimmingCharacters(in:.whitespacesAndNewlines)
    }
    public static func category(_ name:String,bank:Int = -1,program:Int = -1)->String {
        let value=" "+normalize(name)+" "
        var best:String?;var longest=0
        for family in families {
            for term in family.terms.split(separator:"|").map(String.init) where value.contains(" "+normalize(term)+" ") {
                if term.utf16.count>longest {longest=term.utf16.count;best=family.name}
            }
        }
        if let best=best{return best}
        if bank==128{return "Drums"}
        if bank==0 && (0...127).contains(program) {
            switch program {
            case 6:return "Harpsichord"
            case 8:return "Keyboard"
            case 9:return "Glockenspiel"
            case 10,14,112:return "Bells"
            case 11:return "Vibraphone"
            case 12:return "Marimba"
            case 13:return "Xylophone"
            case 15:return "Santoor"
            case 21,23:return "Accordion"
            case 22:return "Harmonica"
            case 40,110:return "Violin"
            case 41:return "Viola"
            case 42:return "Cello"
            case 43:return "Double Bass"
            case 46,106:return "Harp"
            case 47:return "Timpani"
            case 52,53,54:return "Vocals"
            case 56,59:return "Trumpet"
            case 57:return "Trombone"
            case 58:return "Tuba"
            case 60:return "French Horn"
            case 64...67:return "Saxophone"
            case 68,69:return "Oboe"
            case 70:return "Bassoon"
            case 71:return "Clarinet"
            case 104:return "Sitar"
            case 105:return "Banjo"
            case 107:return "Strings"
            case 108:return "Harmonium"
            case 109:return "Bagpipe"
            case 111:return "Shehnai"
            case 113...118:return "Percussion"
            case 119:return "Cymbals"
            default:return ["Piano","Percussion","Organ","Guitar","Bass","Strings","Strings","Brass","Woodwind","Flute","Synth","Synth","Sound Effects","Strings","Percussion","Sound Effects"][program/8]
            }
        }
        let custom=name.trimmingCharacters(in:.whitespacesAndNewlines)
        return custom.isEmpty ? "Other instruments" : custom
    }
    public static func icon(_ category:String)->String{families.first{$0.name==category}?.icon ?? fallbackIcon}
    public static var knownCategories:[String]{families.map{$0.name}}
}

public struct LibraryPreset:Hashable,Identifiable {
    public let font:String
    public let preset:InstrumentPreset
    public let bytes:UInt64
    public let modified:Date
    public let category:String
    public let icon:String
    public let searchable:String
    public init(font:String,preset:InstrumentPreset,bytes:UInt64=0,modified:Date = .distantPast){
        self.font=font;self.preset=preset;self.bytes=bytes;self.modified=modified
        let category=InstrumentLabels.category(preset.name,bank:preset.bank,program:preset.program)
        self.category=category;self.icon=InstrumentLabels.icon(category)
        self.searchable=InstrumentLabels.normalize(preset.name+" "+category)
    }
    public var id:String{font+"#"+preset.id}
}
public enum LibraryOrder:String,CaseIterable {
    case nameAsc="Name (A–Z)",nameDesc="Name (Z–A)",dateDesc="Date (newest first)",dateAsc="Date (oldest first)",sizeAsc="Size (smallest first)",sizeDesc="Size (largest first)"
    case category="Category",bank="Bank"
}
public enum LibraryBrowser {
    public static let batchSize=30
    public static func nextVisibleCount(total:Int,shown:Int,lastVisible:Int)->Int {
        precondition(total>=0 && (0...total).contains(shown))
        return shown==0 || (shown<total && lastVisible>=shown-5) ? min(total,shown+batchSize) : shown
    }
    public static func categories(_ entries:[LibraryPreset],additional:[String]=[])->[String] {
        Set(InstrumentLabels.knownCategories+additional.map{InstrumentLabels.category($0)}+entries.map{$0.category}).sorted{a,b in
            let af=InstrumentLabels.icon(a)==InstrumentLabels.fallbackIcon,bf=InstrumentLabels.icon(b)==InstrumentLabels.fallbackIcon
            if af != bf{return !af}
            if a.lowercased() != b.lowercased(){return a.lowercased()<b.lowercased()}
            return a<b
        }
    }
    private static func nameLess(_ a:LibraryPreset,_ b:LibraryPreset)->Bool {
        let av=[a.preset.name.lowercased(),URL(fileURLWithPath:a.font).lastPathComponent.lowercased(),a.font]
        let bv=[b.preset.name.lowercased(),URL(fileURLWithPath:b.font).lastPathComponent.lowercased(),b.font]
        if av != bv{return av.lexicographicallyPrecedes(bv)}
        if a.preset.bank != b.preset.bank{return a.preset.bank<b.preset.bank}
        return a.preset.program<b.preset.program
    }
    public static func filter(_ entries:[LibraryPreset],query:String="",category:String?=nil,order:LibraryOrder = .nameAsc)->[LibraryPreset] {
        let words=InstrumentLabels.normalize(query).split(separator:" ").map(String.init)
        return entries.filter{e in (category==nil || e.category==category) && words.allSatisfy{e.searchable.contains($0)}}.sorted{a,b in
            let af=a.icon==InstrumentLabels.fallbackIcon,bf=b.icon==InstrumentLabels.fallbackIcon
            if af != bf{return !af}
            switch order {
            case .nameDesc:return nameLess(b,a)
            case .dateAsc:if a.modified != b.modified{return a.modified<b.modified}
            case .dateDesc:if a.modified != b.modified{return a.modified>b.modified}
            case .sizeAsc:if a.bytes != b.bytes{return a.bytes<b.bytes}
            case .sizeDesc:if a.bytes != b.bytes{return a.bytes>b.bytes}
            case .category:if a.category != b.category{return a.category<b.category}
            case .bank:if a.font != b.font{return a.font<b.font}
            case .nameAsc:break
            }
            return nameLess(a,b)
        }
    }
}
