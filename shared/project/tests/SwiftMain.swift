import Foundation
let a=CommandLine.arguments
do {
    let m=try PortableProjectManifest.decode(Data(contentsOf:URL(fileURLWithPath:a[1])))
    if a.count>3 && a[3]=="verify"{try m.verifyAssets(in:URL(fileURLWithPath:a[4]))}
    if a.count>2{try m.data.write(to:URL(fileURLWithPath:a[2]))}
    print("SWIFT_PORTABLE_PROJECT PASS")
}catch{fputs("REJECT: \(error)\n",stderr);exit(1)}
