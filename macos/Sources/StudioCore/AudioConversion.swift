import Foundation
import AVFoundation

/// Streaming AVFoundation decode/resample to the exact RIFF PCM16 format used by the worker.
public enum CanonicalAudio {
    public static func convert(_ source: URL, to output: URL, cancelled: @escaping () -> Bool = {false}) throws -> Int64 {
        let input = try AVAudioFile(forReading: source)
        let format = input.processingFormat
        guard format.channelCount == 1 || format.channelCount == 2,
              format.sampleRate > 0, input.length > 0,
              let target = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 44100, channels: 2, interleaved: false),
              let converter = AVAudioConverter(from: format, to: target),
              let out = AVAudioPCMBuffer(pcmFormat: target, frameCapacity: 8192)
        else { throw StudioError.invalid("Only mono or stereo audio is supported") }
        if format.channelCount == 1 { converter.channelMap = [0,0] }
        guard !FileManager.default.fileExists(atPath: output.path),
              FileManager.default.createFile(atPath: output.path, contents: nil)
        else { throw StudioError.invalid("Cannot create conversion output") }
        var success = false
        defer { if !success { try? FileManager.default.removeItem(at: output) } }
        let file = try FileHandle(forWritingTo: output)
        defer { try? file.close() }
        try file.write(contentsOf: Data(repeating:0,count:44))
        var frames:Int64=0
        var readFailure:Error?
        var eof=false
        while true {
            if cancelled() { throw CancellationError() }
            out.frameLength=0
            var convertError:NSError?
            let result = converter.convert(to:out,error:&convertError) { requested,status in
                if eof || readFailure != nil || cancelled() {
                    status.pointee = .endOfStream; return nil
                }
                // AVAudioFile may throw a nil NSError when asked to read beyond EOF.
                // Never request more frames than remain in the decoded file.
                let remaining = input.length - input.framePosition
                if remaining <= 0 {
                    eof=true;status.pointee = .endOfStream;return nil
                }
                let capacity=AVAudioFrameCount(min(remaining,Int64(max(1,min(requested,32768)))))
                guard let buffer=AVAudioPCMBuffer(pcmFormat:format,frameCapacity:capacity) else {
                    readFailure=StudioError.invalid("Cannot allocate decode buffer")
                    status.pointee = .endOfStream; return nil
                }
                do {
                    try input.read(into:buffer,frameCount:capacity)
                    if buffer.frameLength==0 {
                        if input.framePosition < input.length {readFailure=StudioError.invalid("Audio decoder stopped before end of file")}
                        eof=true;status.pointee = .endOfStream;return nil
                    }
                    status.pointee = .haveData;return buffer
                } catch {
                    readFailure=StudioError.invalid("Audio read failed at frame \(input.framePosition) of \(input.length): \(error.localizedDescription)");status.pointee = .endOfStream;return nil
                }
            }
            if let error=readFailure { throw error }
            if cancelled() { throw CancellationError() }
            if result == .error { throw convertError ?? NSError(domain:"AudioConversion",code:1) }
            let count=Int(out.frameLength)
            if count>0 {
                guard let samples=out.floatChannelData else { throw StudioError.invalid("Missing float PCM") }
                frames+=Int64(count)
                guard frames <= (Int64(UInt32.max)-36)/4 else { throw StudioError.invalid("Audio exceeds WAV size limit") }
                var pcm=Data();pcm.reserveCapacity(count*4)
                for i in 0..<count {
                    for c in 0..<2 {
                        let v=samples[c][i]
                        guard v.isFinite else { throw StudioError.invalid("Nonfinite audio sample") }
                        let q=Int16(floor(Double(max(-1,min(1,v)))*32767+0.5))
                        appendLE(UInt16(bitPattern:q),to:&pcm)
                    }
                }
                try file.write(contentsOf:pcm)
            }
            if result == .endOfStream { break }
            if count==0 && eof { break }
            if count==0 { throw StudioError.invalid("Audio converter made no progress") }
        }
        guard frames>0 else { throw StudioError.invalid("Empty converted audio") }
        let bytes=UInt32(frames*4)
        var h=Data("RIFF".utf8);appendLE(bytes+36,to:&h)
        h.append(Data("WAVEfmt ".utf8));appendLE(UInt32(16),to:&h)
        appendLE(UInt16(1),to:&h);appendLE(UInt16(2),to:&h)
        appendLE(UInt32(44100),to:&h);appendLE(UInt32(176400),to:&h)
        appendLE(UInt16(4),to:&h);appendLE(UInt16(16),to:&h)
        h.append(Data("data".utf8));appendLE(bytes,to:&h)
        try file.seek(toOffset:0);try file.write(contentsOf:h);try file.synchronize()
        success=true
        return frames
    }

    private static func appendLE<T:FixedWidthInteger>(_ x:T,to data:inout Data) {
        var value=x.littleEndian
        withUnsafeBytes(of:&value) { data.append(contentsOf:$0) }
    }
}
