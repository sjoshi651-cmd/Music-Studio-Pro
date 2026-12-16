import Foundation
import CryptoKit

public enum MDXModelStore {
    public static let filename="mdx23c-5stem-drumsep-fp32.onnx"
    public static let expectedBytes:UInt64=437696663
    public static let expectedSHA="05b3c473f5d2fcf25da1ab871b6edf1443bd02fe845bb0dcd543860b66810034"
    public static func verify(_ url:URL)throws {
        let v=try url.resourceValues(forKeys:[.isRegularFileKey,.isSymbolicLinkKey,.fileSizeKey])
        guard v.isRegularFile==true,v.isSymbolicLink != true,UInt64(max(0,v.fileSize ?? 0))==expectedBytes else{throw StudioError.invalid("MDX23C model missing or wrong size")}
        let f=try FileHandle(forReadingFrom:url);defer{try? f.close()}
        var hash=SHA256()
        while let chunk=try f.read(upToCount:1024*1024),!chunk.isEmpty{hash.update(data:chunk)}
        guard hash.finalize().map({String(format:"%02x",$0)}).joined()==expectedSHA else{throw StudioError.invalid("MDX23C checksum mismatch")}
    }
    public static func restore(source:URL,folder:URL)throws->URL {
        try verify(source)
        let fm=FileManager.default
        try fm.createDirectory(at:folder,withIntermediateDirectories:true)
        let dest=folder.appendingPathComponent(filename)
        if fm.fileExists(atPath:dest.path){try verify(dest);return dest}
        let temp=folder.appendingPathComponent(".mdx-"+UUID().uuidString)
        defer{try? fm.removeItem(at:temp)}
        try fm.copyItem(at:source,to:temp)
        try verify(temp)
        try fm.moveItem(at:temp,to:dest)
        return dest
    }
}
