// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "PgAudiobook",
    platforms: [.macOS(.v14)],
    dependencies: [.package(url: "https://github.com/groue/GRDB.swift", exact: "7.12.1")],
    targets: [
        .target(name: "Domain"),
        .target(name: "Library", dependencies: ["Domain", .product(name: "GRDB", package: "GRDB.swift")]),
        .target(name: "Media", dependencies: ["Domain"]),
        .executableTarget(name: "App", dependencies: ["Domain", "Library", "Media"]),
        .testTarget(name: "DomainTests", dependencies: ["Domain"]),
        .testTarget(name: "LibraryTests", dependencies: ["Library"]),
        .testTarget(name: "MediaTests", dependencies: ["Media"]),
        .testTarget(name: "AppTests", dependencies: ["App"]),
    ]
)
