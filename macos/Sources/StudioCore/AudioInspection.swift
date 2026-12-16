import Foundation
import AVFoundation

public enum AudioInspection {
    public static func inspect(_ url:URL,cancelled:()->Bool={false},progress:(Int64,Int64)->Void={_,_ in}) throws -> MusicEstimate {
        let file=try AVAudioFile(forReading:url,commonFormat:.pcmFormatFloat32,interleaved:false)
        let format=file.processingFormat
        let channels=Int(format.channelCount),rate=Int(format.sampleRate.rounded())
        guard channels>0,rate>0,file.length>0,let buffer=AVAudioPCMBuffer(pcmFormat:format,frameCapacity:8192) else{throw StudioError.invalid("Invalid audio for inspection")}
        let analysis=MusicTempoAnalysis()
        while file.framePosition<file.length {
            if cancelled(){throw CancellationError()}
            let frames=AVAudioFrameCount(min(8192,file.length-file.framePosition))
            try file.read(into:buffer,frameCount:frames)
            guard buffer.frameLength>0,let data=buffer.floatChannelData else{throw StudioError.invalid("Incomplete audio inspection")}
            var pcm=[Float]();pcm.reserveCapacity(Int(buffer.frameLength)*channels)
            for i in 0..<Int(buffer.frameLength){for c in 0..<channels{
                let v=data[c][i]
                guard v.isFinite else{throw StudioError.invalid("Nonfinite audio sample")}
                pcm.append(v)
            }}
            analysis.accept(pcm,sampleRate:rate,channels:channels)
            progress(file.framePosition,file.length)
        }
        if cancelled(){throw CancellationError()}
        return analysis.finish()
    }
}
