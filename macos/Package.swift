// swift-tools-version: 5.9
import PackageDescription
let package = Package(
    name: "MusicStudioProMac",
    platforms: [.macOS(.v14)],
    products: [.executable(name: "MusicStudioPro", targets: ["MusicStudioPro"])],
    targets: [
        .target(name: "StudioCore"),
        .executableTarget(name: "MusicStudioPro", dependencies: ["StudioCore"]),
        .testTarget(name: "StudioCoreTests", dependencies: ["StudioCore"])
    ]
)
