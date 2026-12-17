import Foundation
let a=CommandLine.arguments
do {
    if a[1]=="google-policy"{try projectGoogleTest();try cloudOwnerTest();exit(0)}
    if a[1]=="pack" || a[1]=="cancel-pack" {try PortableProjectArchive.write(directory:URL(fileURLWithPath:a[2]),destination:URL(fileURLWithPath:a[3]),cancelled:{a[1]=="cancel-pack"});exit(0)}
    if a[1]=="unpack" || a[1]=="cancel-unpack" {try PortableProjectArchive.read(source:URL(fileURLWithPath:a[2]),destination:URL(fileURLWithPath:a[3]),cancelled:{a[1]=="cancel-unpack"});exit(0)}
    let m=try PortableProjectManifest.decode(Data(contentsOf:URL(fileURLWithPath:a[1])))
    if a.count>3 && a[3]=="verify"{try m.verifyAssets(in:URL(fileURLWithPath:a[4]))}
    if a.count>2{try m.data.write(to:URL(fileURLWithPath:a[2]))}
    print("SWIFT_PORTABLE_PROJECT PASS")
}catch{fputs("REJECT: \(error)\n",stderr);exit(1)}
