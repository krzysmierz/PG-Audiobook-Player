import Domain
import Foundation

/// The path is relative to the source.
struct SourceFile: Sendable {
    let path: String
    let url: URL
    let size, modifiedMs: Int64
}

struct Listing: Sendable {
    var audio: [SourceFile] = []
    var images: [SourceFile] = []
}

enum SourceProblem: Error {
    /// The folder is gone for now, for example on an unplugged disk.
    case unavailable
    case noPermission
}

private let audioTypes: Set = ["m4b", "m4a", "mp3", "wav"]
private let imageTypes: Set = ["jpg", "jpeg", "png", "webp"]

/// Read-only access to the folders picked by the user.
enum FileTree {
    static func url(location: String, path: String) -> URL { URL(filePath: location, directoryHint: .isDirectory).appending(path: path) }

    /// Fails as a whole when any folder inside cannot be read, because its files would look deleted.
    static func list(_ location: String) throws -> Listing {
        let keys: Set<URLResourceKey> = [.isDirectoryKey, .isRegularFileKey, .isHiddenKey, .fileSizeKey, .contentModificationDateKey]
        var listing = Listing()
        func visit(_ folder: URL, _ prefix: String) throws {
            try Task.checkCancellation()
            for url in try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: Array(keys)) {
                let values = try url.resourceValues(forKeys: keys)
                let path = prefix + url.lastPathComponent
                // Also the files with attributes that macOS leaves on foreign disks.
                if values.isHidden == true { continue }
                if values.isDirectory == true {
                    try visit(url, path + "/")
                } else if values.isRegularFile == true {
                    let isAudio = audioTypes.contains(extensionOf(path))
                    guard isAudio || imageTypes.contains(extensionOf(path)) else { continue }
                    let modifiedMs = Int64(((values.contentModificationDate?.timeIntervalSince1970 ?? 0) * 1000).rounded())
                    let file = SourceFile(path: path, url: url, size: Int64(values.fileSize ?? 0), modifiedMs: modifiedMs)
                    if isAudio { listing.audio.append(file) } else { listing.images.append(file) }
                }
            }
        }
        try reporting { try visit(URL(filePath: location, directoryHint: .isDirectory).resolvingSymlinksInPath(), "") }
        return listing
    }

    /// Without the files that the player could not play to their end.
    static func canPlay(_ url: URL, size expected: Int64) -> Bool {
        guard (try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? Int64) == expected else { return false }
        guard ["m4b", "m4a"].contains(extensionOf(url.path)) else { return true }
        guard let file = try? FileHandle(forReadingFrom: url), let size = try? file.seekToEnd() else { return false }
        defer { try? file.close() }
        return (try? file.isCut(size: Int(size))) == false
    }

    static func reporting<T>(_ block: () throws -> T) throws -> T {
        do {
            return try block()
        } catch let error as CocoaError where error.code == .fileReadNoPermission {
            throw SourceProblem.noPermission
        } catch is CocoaError {
            throw SourceProblem.unavailable
        }
    }
}

extension FileHandle {
    func isCut(size: Int) throws -> Bool {
        try isCutMp4(count: size) { offset, count in
            try seek(toOffset: UInt64(offset))
            return try read(upToCount: count) ?? Data()
        }
    }
}
