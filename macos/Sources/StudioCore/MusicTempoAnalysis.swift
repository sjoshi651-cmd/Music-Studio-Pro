import Foundation

/// Android MusicAnalysis port: native streaming spectral flux and chroma, same thresholds.
public struct MusicEstimate:Codable,Equatable {
    public let bpm:Double?
    public let key:String?
    public let tempoScore:Double
    public let keyScore:Double
}
public final class MusicTempoAnalysis {
    private let n=4096,hop=512
    private var ring=[Double](repeating:0,count:4096)
    private var real=[Double](repeating:0,count:4096)
    private var imag=[Double](repeating:0,count:4096)
    private var previous=[Double](repeating:0,count:2048)
    private var chroma=[Double](repeating:0,count:12)
    private var flux=[Double]()
    private var rate=0,count:Int64=0,write=0,since=0
    private let window=(0..<4096).map{0.5-0.5*cos(2*Double.pi*Double($0)/4095)}
    private let cosine=(0..<2048).map{cos(-2*Double.pi*Double($0)/4096)}
    private let sine=(0..<2048).map{sin(-2*Double.pi*Double($0)/4096)}
    public init(){}
    public func accept(_ pcm:[Float],sampleRate:Int,channels:Int){
        precondition(sampleRate>0 && channels>0 && pcm.count%channels==0)
        if rate==0{rate=sampleRate}
        precondition(rate==sampleRate)
        for i in stride(from:0,to:pcm.count,by:channels){
            var mono=0.0
            for c in 0..<channels{mono+=Double(pcm[i+c])}
            ring[write]=mono/Double(channels)
            write=(write+1)%n;count+=1;since+=1
            if count>=Int64(n) && since>=hop {since=0;spectrum()}
        }
    }
    private func spectrum(){
        for i in 0..<n{real[i]=ring[(write+i)%n]*window[i];imag[i]=0}
        var j=0
        for i in 1..<n{
            var bit=n>>1
            while j & bit != 0{j ^= bit;bit >>= 1}
            j ^= bit
            if i<j{real.swapAt(i,j)}
        }
        var len=2
        while len<=n{
            for base in stride(from:0,to:n,by:len){
                for k in 0..<(len/2){
                    let a=base+k,b=a+len/2,t=k*(n/len)
                    let c=cosine[t],s=sine[t]
                    let r=real[b]*c-imag[b]*s,im=real[b]*s+imag[b]*c
                    real[b]=real[a]-r;imag[b]=imag[a]-im;real[a]+=r;imag[a]+=im
                }
            }
            len *= 2
        }
        let mag=(0..<(n/2)).map{hypot(real[$0],imag[$0])}
        var f=0.0
        for i in 1..<mag.count{
            let v=log1p(mag[i]);f+=max(0,v-previous[i]);previous[i]=v
        }
        flux.append(f)
        for i in 2..<(mag.count-1){
            if mag[i]<=mag[i-1] || mag[i]<=mag[i+1] || mag[i]<0.001{continue}
            let a=log(max(1e-12,mag[i-1])),b=log(mag[i]),c=log(max(1e-12,mag[i+1]))
            let d=max(-0.5,min(0.5,0.5*(a-c)/(a-2*b+c)))
            let hz=(Double(i)+d)*Double(rate)/Double(n)
            if !(65...2000).contains(hz){continue}
            let note=69+12*log(hz/440)/log(2)
            let nearest=Int(floor(note+0.5))
            chroma[((nearest%12)+12)%12]+=mag[i]*max(0,1-abs(note-Double(nearest))*2)
        }
    }
    public func finish()->MusicEstimate{
        guard rate>0,flux.count>=4 else{return .init(bpm:nil,key:nil,tempoScore:0,keyScore:0)}
        let mean=flux.reduce(0,+)/Double(flux.count)
        let x=flux.map{max(0,$0-mean)},fps=Double(rate)/Double(hop)
        let minLag=max(2,Int(floor(fps*60/200+0.5)))
        let maxLag=min(Int(floor(fps+0.5)),x.count/2-1)
        var scores=[Double](repeating:0,count:max(0,maxLag+2))
        let lo=max(1,minLag-1),hi=min(maxLag+1,x.count-1)
        if lo<=hi{
            for lag in lo...hi{
                var ab=0.0,aa=0.0,bb=0.0
                for i in lag..<x.count{ab+=x[i]*x[i-lag];aa+=x[i]*x[i];bb+=x[i-lag]*x[i-lag]}
                scores[lag]=aa*bb>0 ? ab/sqrt(aa*bb):0
            }
        }
        let peaks=minLag<=maxLag ? (minLag...maxLag).filter{scores[$0]>=scores[$0-1] && scores[$0]>=scores[$0+1] && scores[$0]>=0.2}:[]
        var lagBest=0
        for lag in peaks where lagBest==0 || scores[lag]>scores[lagBest]{lagBest=lag}
        if lagBest>0{
            let strongest=scores[lagBest],originalLag=lagBest
            for candidate in peaks.sorted(){
                let ratio=Double(originalLag)/Double(candidate),multiple=Int(floor(ratio+0.5))
                if candidate<originalLag && (2...3).contains(multiple) && abs(ratio-Double(multiple))<=0.12 && scores[candidate]>=strongest*0.78{lagBest=candidate;break}
            }
        }
        let best=lagBest>0 ? scores[lagBest]:0
        var refinedLag=Double(lagBest)
        if lagBest>0{
            let a=scores[lagBest-1],b=scores[lagBest],c=scores[lagBest+1],denominator=a-2*b+c
            if abs(denominator)>1e-12{refinedLag+=max(-0.5,min(0.5,0.5*(a-c)/denominator))}
        }
        let major=[6.35,2.23,3.48,2.33,4.38,4.09,2.52,5.19,2.39,3.66,2.29,2.88]
        let minor=[6.33,2.68,3.52,5.38,2.60,3.53,2.54,4.75,3.98,2.69,3.34,3.17]
        let names=["C","C#","D","D#","E","F","F#","G","G#","A","A#","B"]
        var key:String?,keyScore=0.0
        let cm=chroma.reduce(0,+)/12
        for root in 0..<12{
            for mode in 0...1{
                let p=mode==0 ? major:minor,pm=p.reduce(0,+)/12
                var ab=0.0,aa=0.0,bb=0.0
                for i in 0..<12{
                    let a=chroma[(i+root)%12]-cm,b=p[i]-pm
                    ab+=a*b;aa+=a*a;bb+=b*b
                }
                let s=aa*bb>0 ? ab/sqrt(aa*bb):0
                if s>keyScore{keyScore=s;key=names[root]+(mode==0 ? " major":" minor")}
            }
        }
        return .init(bpm:best>=0.2 && lagBest>0 ? fps*60/refinedLag:nil,key:keyScore>=0.4 ? key:nil,tempoScore:best,keyScore:keyScore)
    }
}
