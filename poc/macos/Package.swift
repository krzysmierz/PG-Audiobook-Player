// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "PocPlayer",
    platforms: [.macOS(.v14)],
    targets: [
        .target(name: "Domain"),
        .target(name: "Media", dependencies: ["Domain"]),
        .executableTarget(name: "PocPlayer", dependencies: ["Domain", "Media"]),
        .executableTarget(name: "LanProbe"),
        .testTarget(name: "DomainTests", dependencies: ["Domain"]),
        .testTarget(name: "MediaTests", dependencies: ["Domain", "Media"]),
    ]
)
