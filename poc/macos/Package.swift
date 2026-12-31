// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "PocPlayer",
    platforms: [.macOS(.v14)],
    targets: [
        .target(name: "Domain"),
        .target(name: "Media", dependencies: ["Domain"]),
        .target(name: "Link", dependencies: ["Domain"]),
        .target(name: "NowPlaying"),
        .executableTarget(name: "PocPlayer", dependencies: ["Domain", "Media", "Link", "NowPlaying"]),
        // An app extension has no `main` of its own.
        .executableTarget(
            name: "PocWidget", dependencies: ["NowPlaying"],
            swiftSettings: [.unsafeFlags(["-application-extension"])],
            linkerSettings: [.unsafeFlags(["-Xlinker", "-e", "-Xlinker", "_NSExtensionMain", "-Xlinker", "-application_extension"])]),
        .executableTarget(name: "EnergyProbe"),
        .executableTarget(name: "LanProbe"),
        .executableTarget(name: "PairProbe", dependencies: ["Domain", "Link"]),
        .testTarget(name: "DomainTests", dependencies: ["Domain"]),
        .testTarget(name: "NowPlayingTests", dependencies: ["NowPlaying"]),
        .testTarget(name: "LinkTests", dependencies: ["Link"]),
        .testTarget(name: "MediaTests", dependencies: ["Domain", "Media"]),
    ]
)
