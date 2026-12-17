import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import COpenSSL
#endif

/// MSPROJ1: fixed magic, uint32 big-endian manifest length, JSON, then
/// immutable assets in lexical SHA-256 order. No arbitrary archive paths.
public enum PortableProjectArchive {
    private static let magic=Data("MSPROJ1\n".utf8)
    private static let maxManifest=4*1024*1024
    private static let maxTotal:Int64=64*1024*1024*1024
    private static func check(_ condition:@autoclosure () throws -> Bool,_ label:String)throws{if try !condition(){throw PortableProjectManifest.Invalid.field(label)}}
    private static func checkCancel(_ cancelled:()->Bool)throws{if cancelled(){throw CancellationError()}}
    private static func exact(_ f:FileHandle,_ n:Int)throws->Data{
        var data=Data()
        while data.count<n{
            guard let chunk=try f.read(upToCount:n-data.count),!chunk.isEmpty else{throw PortableProjectManifest.Invalid.field("truncated archive")}
            data.append(chunk)
        }
        return data
    }
    private static func copy(_ input:FileHandle,_ output:FileHandle,_ count:Int64,_ digest:String,_ cancelled:()->Bool)throws{
        #if canImport(CryptoKit)
        var hash=SHA256()
        #else
        var hash=SHA256_CTX()
        try check(SHA256_Init(&hash)==1,"SHA")
        #endif
        var remaining=count
        while remaining>0{
            try checkCancel(cancelled)
            let data=try exact(input,Int(min(remaining,1024*1024)))
            #if canImport(CryptoKit)
            hash.update(data:data)
            #else
            try check(data.withUnsafeBytes{SHA256_Update(&hash,$0.baseAddress,$0.count)}==1,"SHA")
            #endif
            try output.write(contentsOf:data);remaining-=Int64(data.count)
        }
        #if canImport(CryptoKit)
        let bytes=Array(hash.finalize())
        #else
        var bytes=[UInt8](repeating:0,count:32)
        try check(bytes.withUnsafeMutableBufferPointer{SHA256_Final($0.baseAddress,&hash)}==1,"SHA")
        #endif
        try check(bytes.map{String(format:"%02x",$0)}.joined()==digest,"asset checksum mismatch")
    }
    private static func total(_ m:PortableProjectManifest)throws->Int64{
        var total:Int64=0
        for n in m.assets.values{try check(n<=maxTotal-total,"archive size limit");total+=n}
        return total
    }
    private static func safeDestination(_ url:URL)throws->URL{
        let path=url.deletingLastPathComponent().resolvingSymlinksInPath().appendingPathComponent(url.lastPathComponent).standardizedFileURL
        let attrs=try? path.resourceValues(forKeys:[.isSymbolicLinkKey])
        try check(!FileManager.default.fileExists(atPath:path.path) && attrs?.isSymbolicLink != true,"destination exists")
        return path
    }
    private static func size(_ url:URL)throws->Int64{
        let v=try url.resourceValues(forKeys:[.isRegularFileKey,.isSymbolicLinkKey,.fileSizeKey])
        guard v.isRegularFile==true,v.isSymbolicLink != true,let n=v.fileSize,url.resolvingSymlinksInPath().path==url.standardizedFileURL.path else{throw PortableProjectManifest.Invalid.field("unsafe file")}
        return Int64(n)
    }
    public static func write(directory:URL,destination:URL,cancelled:()->Bool={false})throws{
        let fm=FileManager.default,root=directory.resolvingSymlinksInPath().standardizedFileURL,dest=try safeDestination(destination)
        try check(dest.pathExtension.lowercased()=="msproject" && !dest.path.hasPrefix(root.path+"/"),"archive destination")
        let manifestURL=root.appendingPathComponent("manifest.json"),length=try size(manifestURL)
        try check(length>0 && length<=Int64(maxManifest),"manifest length")
        let data=try Data(contentsOf:manifestURL),manifest=try PortableProjectManifest.decode(data),totalBytes=try total(manifest)
        try check(data.count==Int(length),"manifest changed")
        let tmp=dest.deletingLastPathComponent().appendingPathComponent(".msproject-"+UUID().uuidString+".part")
        try check(fm.createFile(atPath:tmp.path,contents:nil),"archive staging")
        defer{try? fm.removeItem(at:tmp)}
        let out=try FileHandle(forWritingTo:tmp);defer{try? out.close()}
        try out.write(contentsOf:magic)
        var n=UInt32(data.count).bigEndian
        try out.write(contentsOf:withUnsafeBytes(of:&n){Data($0)})
        try out.write(contentsOf:data)
        for (digest,count) in manifest.assets.sorted(by:{$0.key<$1.key}){
            let file=root.appendingPathComponent(try PortableProjectManifest.assetRelativePath(digest))
            try check(try size(file)==count,"asset size")
            let input=try FileHandle(forReadingFrom:file);defer{try? input.close()}
            try copy(input,out,count,digest,cancelled)
            try check((try input.read(upToCount:1) ?? Data()).isEmpty,"asset changed")
        }
        try checkCancel(cancelled);try out.synchronize();try out.close()
        try check(try size(tmp)==12+length+totalBytes,"archive length")
        try fm.linkItem(at:tmp,to:dest)
    }
    @discardableResult public static func read(source:URL,destination:URL,cancelled:()->Bool={false})throws->PortableProjectManifest{
        let fm=FileManager.default,dest=try safeDestination(destination)
        let url=source.deletingLastPathComponent().resolvingSymlinksInPath().appendingPathComponent(source.lastPathComponent)
        let length=try size(url),input=try FileHandle(forReadingFrom:url)
        defer{try? input.close()}
        try check(try exact(input,magic.count)==magic,"archive magic")
        let n=try exact(input,4).reduce(0){($0<<8)|Int($1)}
        try check(n>0 && n<=maxManifest,"manifest length")
        let data=try exact(input,n),manifest=try PortableProjectManifest.decode(data)
        try check(length==12+Int64(n)+(try total(manifest)),"archive length")
        let stage=dest.deletingLastPathComponent().appendingPathComponent(".msproject-import-"+UUID().uuidString)
        try fm.createDirectory(at:stage,withIntermediateDirectories:false)
        defer{try? fm.removeItem(at:stage)}
        try fm.createDirectory(at:stage.appendingPathComponent("blobs"),withIntermediateDirectories:false)
        for (digest,count) in manifest.assets.sorted(by:{$0.key<$1.key}){
            let file=stage.appendingPathComponent(try PortableProjectManifest.assetRelativePath(digest))
            try check(fm.createFile(atPath:file.path,contents:nil),"asset staging")
            let output=try FileHandle(forWritingTo:file);defer{try? output.close()}
            try copy(input,output,count,digest,cancelled);try output.synchronize()
        }
        try check((try input.read(upToCount:1) ?? Data()).isEmpty,"trailing archive data")
        try data.write(to:stage.appendingPathComponent("manifest.json"),options:.withoutOverwriting)
        try checkCancel(cancelled)
        try fm.moveItem(at:stage,to:dest)
        return manifest
    }
}
