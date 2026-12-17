import Foundation
/// Local owner binding, excluded from portable data; conservative on failures.
public enum ProjectCloudOwner{
    public static func bind(directory:URL,subject:String)throws{
        let fm=FileManager.default,root=directory.resolvingSymlinksInPath().standardizedFileURL
        guard subject.utf8.count<=255,subject.range(of:"^[A-Za-z0-9_-]{1,255}$",options:.regularExpression) != nil,
              (try root.resourceValues(forKeys:[.isDirectoryKey])).isDirectory==true else{throw PortableProjectManifest.Invalid.field("Invalid account binding")}
        let file=root.appendingPathComponent("cloud-owner")
        func existing()throws{
            let a=try file.resourceValues(forKeys:[.isRegularFileKey,.isSymbolicLinkKey,.fileSizeKey])
            guard a.isRegularFile==true,a.isSymbolicLink != true,(1...255).contains(a.fileSize ?? 0),try Data(contentsOf:file)==Data(subject.utf8) else{throw PortableProjectManifest.Invalid.field("Project belongs to a different Google account")}
        }
        if fm.fileExists(atPath:file.path){try existing();return}
        guard (try? file.resourceValues(forKeys:[.isSymbolicLinkKey]).isSymbolicLink) != true else{throw PortableProjectManifest.Invalid.field("Unsafe account binding")}
        let tmp=root.appendingPathComponent(".cloud-owner-"+UUID().uuidString+".part")
        defer{try? fm.removeItem(at:tmp)}
        try Data(subject.utf8).write(to:tmp,options:.withoutOverwriting)
        do{try fm.linkItem(at:tmp,to:file)}catch{try existing()}
    }
}
