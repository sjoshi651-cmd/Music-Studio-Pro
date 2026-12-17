import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import COpenSSL
#endif

/// Independent, content-addressed staging. The destination must be a new empty directory.
public final class PortableBlobStaging {
    private let directory:URL
    private let cancelled:()->Bool
    public private(set) var assets:[String:Int64]=[:]
    public init(directory:URL,cancelled:@escaping ()->Bool={false})throws{
        self.directory=directory.resolvingSymlinksInPath().standardizedFileURL;self.cancelled=cancelled
        try FileManager.default.createDirectory(at:self.directory.appendingPathComponent("blobs"),withIntermediateDirectories:false)
    }
    public func add(_ source:URL)throws->String{
        let fm=FileManager.default
        let values=try source.resourceValues(forKeys:[.isRegularFileKey,.isSymbolicLinkKey,.fileSizeKey,.contentModificationDateKey])
        guard values.isRegularFile==true,values.isSymbolicLink != true,source.resolvingSymlinksInPath().path==source.standardizedFileURL.path,let size=values.fileSize,size>0 else{throw PortableProjectManifest.Invalid.field("asset source")}
        let dir=directory.appendingPathComponent("blobs"),temp=dir.appendingPathComponent(UUID().uuidString+".part")
        guard fm.createFile(atPath:temp.path,contents:nil) else{throw PortableProjectManifest.Invalid.field("staging")}
        defer{try? fm.removeItem(at:temp)}
        let input=try FileHandle(forReadingFrom:source),output=try FileHandle(forWritingTo:temp)
        defer{try? input.close();try? output.close()}
        #if canImport(CryptoKit)
        var hash=SHA256()
        #else
        var hash=SHA256_CTX()
        guard SHA256_Init(&hash)==1 else{throw PortableProjectManifest.Invalid.field("SHA")}
        #endif
        var total=0
        while let chunk=try input.read(upToCount:1024*1024),!chunk.isEmpty{
            if cancelled(){throw CancellationError()}
            total+=chunk.count
            guard total<=size else{throw PortableProjectManifest.Invalid.field("source changed")}
            #if canImport(CryptoKit)
            hash.update(data:chunk)
            #else
            guard chunk.withUnsafeBytes({SHA256_Update(&hash,$0.baseAddress,$0.count)})==1 else{throw PortableProjectManifest.Invalid.field("SHA")}
            #endif
            try output.write(contentsOf:chunk)
        }
        let after=try source.resourceValues(forKeys:[.fileSizeKey,.contentModificationDateKey])
        guard total==size,after.fileSize==size,after.contentModificationDate==values.contentModificationDate else{throw PortableProjectManifest.Invalid.field("source changed")}
        try output.synchronize();try output.close()
        #if canImport(CryptoKit)
        let digest=hash.finalize().map{String(format:"%02x",$0)}.joined()
        #else
        var bytes=[UInt8](repeating:0,count:32)
        guard bytes.withUnsafeMutableBufferPointer({SHA256_Final($0.baseAddress,&hash)})==1 else{throw PortableProjectManifest.Invalid.field("SHA")}
        let digest=bytes.map{String(format:"%02x",$0)}.joined()
        #endif
        let dest=dir.appendingPathComponent(digest)
        if fm.fileExists(atPath:dest.path){
            guard try dest.resourceValues(forKeys:[.fileSizeKey]).fileSize==size else{throw PortableProjectManifest.Invalid.field("duplicate asset")}
        }else{try fm.moveItem(at:temp,to:dest)}
        assets[digest]=Int64(size)
        return digest
    }
    public func publish(_ manifest:[String:Any])throws->PortableProjectManifest{
        var p=manifest;p["assets"]=assets
        let result=try PortableProjectManifest.decode(JSONSerialization.data(withJSONObject:p))
        try result.verifyAssets(in:directory,cancelled:cancelled)
        if cancelled(){throw CancellationError()}
        let dest=directory.appendingPathComponent("manifest.json")
        guard !FileManager.default.fileExists(atPath:dest.path) else{throw PortableProjectManifest.Invalid.field("manifest already exists")}
        try result.data.write(to:dest,options:.withoutOverwriting)
        return result
    }
}
