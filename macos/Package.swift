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
        .target(name: "Link", dependencies: ["Domain"]),
        .executableTarget(name: "App", dependencies: ["Domain", "Library", "Link", "Media"]),
        // The Mac side of the tests between both apps. Not part of the app.
        .executableTarget(name: "SyncProbe", dependencies: ["Domain", "Library", "Link"]),
        .testTarget(name: "DomainTests", dependencies: ["Domain"]),
        .testTarget(name: "LibraryTests", dependencies: ["Library"]),
        .testTarget(name: "MediaTests", dependencies: ["Media"]),
        .testTarget(name: "LinkTests", dependencies: ["Link"]),
        .testTarget(name: "AppTests", dependencies: ["App"]),
    ]
)
