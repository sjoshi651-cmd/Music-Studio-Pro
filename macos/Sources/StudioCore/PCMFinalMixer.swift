import Foundation

/// Two-pass bounded PCM16 stereo mixer. Never mutates source audio.
public enum PCMFinalMixer {
    private static func appendLE<T:FixedWidthInteger>(_ n:T,_ data:inout Data) {
        var x=n.littleEndian
        withUnsafeBytes(of:&x){data.append(contentsOf:$0)}
    }
    private static func header(_ frames:Int64)->Data {
        let bytes=UInt32(frames*4)
        var h=Data("RIFF".utf8);appendLE(bytes+36,&h)
        h.append(Data("WAVEfmt ".utf8));appendLE(UInt32(16),&h)
        appendLE(UInt16(1),&h);appendLE(UInt16(2),&h)
        appendLE(UInt32(44100),&h);appendLE(UInt32(176400),&h)
        appendLE(UInt16(4),&h);appendLE(UInt16(16),&h)
        h.append(Data("data".utf8));appendLE(bytes,&h)
        return h
    }
    public static func frames(_ url:URL) throws -> Int64 {
        let size=Int64(try url.resourceValues(forKeys:[.fileSizeKey]).fileSize ?? 0)
        guard size>=48,(size-44)%4==0,(size-44)/4<=(Int64(UInt32.max)-36)/4 else{throw StudioError.invalid("Invalid PCM WAV length")}
        let count=(size-44)/4
        let f=try FileHandle(forReadingFrom:url);defer{try? f.close()}
        guard try f.read(upToCount:44)==header(count) else{throw StudioError.invalid("Expected canonical stereo PCM16 WAV at 44.1 kHz")}
        return count
    }
    @discardableResult public static func render(inputs:[URL],output:URL,cancelled:()->Bool={false},progress:(Int64,Int64)->Void={_,_ in}) throws -> Double {
        guard !inputs.isEmpty,inputs.count<=128 else{throw StudioError.invalid("Select 1–128 active tracks")}
        let canonical=inputs.map{$0.resolvingSymlinksInPath().standardizedFileURL.path}
        guard Set(canonical).count==inputs.count,!canonical.contains(output.resolvingSymlinksInPath().standardizedFileURL.path) else{throw StudioError.invalid("Duplicate mix input")}
        let count=try frames(inputs[0])
        for input in inputs{guard try frames(input)==count else{throw StudioError.invalid("Unaligned mix input")}}
        let fm=FileManager.default
        guard !fm.fileExists(atPath:output.path) else{throw StudioError.invalid("Mix already exists")}
        let capacity=try output.deletingLastPathComponent().resourceValues(forKeys:[.volumeAvailableCapacityKey]).volumeAvailableCapacity
        if let capacity=capacity,Int64(capacity)<count*4+44+16*1024*1024 {throw StudioError.invalid("Insufficient disk space for WAV mix")}
        var handles:[FileHandle]=[]
        defer{for f in handles{try? f.close()}}
        for input in inputs{handles.append(try FileHandle(forReadingFrom:input))}
        let block=8192
        func walk(pass:Int,consume:([Int64])->Void)throws {
            for f in handles{try f.seek(toOffset:44)}
            var pos:Int64=0
            while pos<count {
                if cancelled(){throw CancellationError()}
                let n=Int(min(Int64(block),count-pos))
                var sum=[Int64](repeating:0,count:n*2)
                for f in handles {
                    if cancelled(){throw CancellationError()}
                    guard let pcm=try f.read(upToCount:n*4),pcm.count==n*4 else{throw StudioError.invalid("Truncated mix input")}
                    pcm.withUnsafeBytes{(raw:UnsafeRawBufferPointer) in
                        for i in 0..<sum.count {
                            let bits=UInt16(raw[i*2]) | (UInt16(raw[i*2+1])<<8)
                            sum[i]+=Int64(Int16(bitPattern:bits))
                        }
                    }
                }
                consume(sum)
                pos+=Int64(n);progress(Int64(pass)*count+pos,count*2)
            }
        }
        var peak:Int64=0
        try walk(pass:0){sum in for v in sum{peak=max(peak,abs(v))}}
        let scale=peak>29203 ? 29203/Double(peak):1.0
        let temp=output.deletingLastPathComponent().appendingPathComponent("mix-"+UUID().uuidString+".part")
        guard fm.createFile(atPath:temp.path,contents:nil) else{throw StudioError.invalid("Cannot create mix file")}
        defer{try? fm.removeItem(at:temp)}
        let writer=try FileHandle(forWritingTo:temp);defer{try? writer.close()}
        try writer.write(contentsOf:header(count))
        var failure:Error?
        try walk(pass:1){sum in
            if failure != nil{return}
            var data=Data();data.reserveCapacity(sum.count*2)
            for v in sum {
                let q=Int16(max(-32768,min(32767,Int(floor(Double(v)*scale+0.5)))))
                appendLE(UInt16(bitPattern:q),&data)
            }
            do{try writer.write(contentsOf:data)}catch{failure=error}
        }
        if let failure=failure{throw failure}
        if cancelled(){throw CancellationError()}
        try writer.synchronize();try writer.close()
        guard try frames(temp)==count else{throw StudioError.invalid("Incomplete mix output")}
        // Exclusive link publication: never overwrite a previous render.
        try fm.linkItem(at:temp,to:output)
        return scale
    }
}
