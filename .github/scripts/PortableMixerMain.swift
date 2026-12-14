import Foundation
enum StudioError:Error {case invalid(String)}
func expect(_ ok:Bool,_ why:String){if !ok{fatalError(why)}}
let fm=FileManager.default
let root=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
try fm.createDirectory(at:root,withIntermediateDirectories:false)
defer{try? fm.removeItem(at:root)}
func wav(_ name:String,_ frames:Int,_ value:(Int,Int)->Int16)throws->URL {
    var data=Data("RIFF".utf8)
    func le<T:FixedWidthInteger>(_ n:T){var x=n.littleEndian;withUnsafeBytes(of:&x){data.append(contentsOf:$0)}}
    le(UInt32(36+frames*4));data.append(Data("WAVEfmt ".utf8));le(UInt32(16))
    le(UInt16(1));le(UInt16(2));le(UInt32(44100));le(UInt32(176400));le(UInt16(4));le(UInt16(16))
    data.append(Data("data".utf8));le(UInt32(frames*4))
    for f in 0..<frames{for c in 0..<2{le(value(f,c))}}
    let url=root.appendingPathComponent(name);try data.write(to:url);return url
}
let count=17001
let a=try wav("original.wav",count){f,c in Int16(f%101+100+c)}
let b=try wav("confirmed.wav",count){f,c in Int16(f%97+200+c*2)}
let p=try wav("preview.wav",count){f,c in Int16(f%89+300+c*3)}
let originals=try [a,b,p].map{try Data(contentsOf:$0)}
let out=root.appendingPathComponent("group.wav")
let scale=try PCMFinalMixer.render(inputs:[a,b,p],output:out)
expect(scale==1,"Unexpected attenuation")
let got=try Data(contentsOf:out)
expect(try PCMFinalMixer.frames(out)==Int64(count),"Incorrect frame count")
for f in 0..<count{for c in 0..<2{
    let i=44+f*4+c*2
    let sample=Int16(bitPattern:UInt16(got[i])|(UInt16(got[i+1])<<8))
    expect(Int(sample)==f%101+f%97+f%89+600+c*6,"Sample misalignment")
}}
expect(try [a,b,p].map{try Data(contentsOf:$0)}==originals,"Source changed")
let loud=try wav("loud.wav",count){_,_ in 30000}
let loud2=try wav("loud2.wav",count){_,_ in 30000}
let limited=root.appendingPathComponent("limited.wav")
expect(try PCMFinalMixer.render(inputs:[loud,loud2],output:limited)<1,"Missing peak limiting")
let lim=try Data(contentsOf:limited)
expect(Int16(bitPattern:UInt16(lim[44])|(UInt16(lim[45])<<8))==29203,"Wrong peak")
func rejects(_ body:()throws->Void){do{try body();fatalError("Expected rejection")}catch{}}
let short=try wav("short.wav",count-1){_,_ in 0}
let failed=root.appendingPathComponent("failed.wav")
rejects{try PCMFinalMixer.render(inputs:[a,short],output:failed)}
rejects{try PCMFinalMixer.render(inputs:[a,a],output:failed)}
rejects{try PCMFinalMixer.render(inputs:[a],output:out)}
var calls=0
rejects{try PCMFinalMixer.render(inputs:[a,b],output:failed,cancelled:{calls+=1;return calls>10})}
expect(!fm.fileExists(atPath:failed.path),"Failed render published")
expect(try !fm.contentsOfDirectory(at:root,includingPropertiesForKeys:nil).contains{$0.pathExtension=="part"},"Leaked partial output")
for preview in [false,true]{for confirmed in [false,true]{
    expect(GroupChoicePolicy.resolve(explicit:nil,hasPreview:preview,hasConfirmed:confirmed)==(preview ? .preview : (confirmed ? .confirmed : .original)),"Default choice")
    for explicit in [GroupAudioChoice.original,.confirmed,.preview]{
        expect(GroupChoicePolicy.resolve(explicit:explicit,hasPreview:preview,hasConfirmed:confirmed)==explicit,"Explicit choice changed")
    }
}}
print("PASS actual PCM mixer: 34,002 samples exact, peak limiting, alignment, duplicate input, cancellation, immutable source and group choice precedence")
