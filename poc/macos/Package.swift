// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "PocPlayer",
    platforms: [.macOS(.v14)],
    targets: [
        .target(name: "Domain"),
        .target(name: "Media", dependencies: ["Domain"]),
        .target(name: "Link", dependencies: ["Domain"]),
        .executableTarget(name: "PocPlayer", dependencies: ["Domain", "Media", "Link"]),
        .executableTarget(name: "LanProbe"),
        .executableTarget(name: "PairProbe", dependencies: ["Domain", "Link"]),
        .testTarget(name: "DomainTests", dependencies: ["Domain"]),
        .testTarget(name: "LinkTests", dependencies: ["Link"]),
        .testTarget(name: "MediaTests", dependencies: ["Domain", "Media"]),
    ]
)
