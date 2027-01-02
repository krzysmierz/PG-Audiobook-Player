import CryptoKit
import Domain
import Foundation
import ImageIO
import UniformTypeIdentifiers

private let maxBytes = 500_000
private let maxSide = 1_000

struct Cover: Sendable {
    let hash: String
    let jpeg: Data
}

/// Small enough for the other device. Nil when the picture cannot be read.
func shrinkCover(_ picture: Data) -> Cover? {
    let options: [CFString: Any] = [
        kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
        kCGImageSourceThumbnailMaxPixelSize: maxSide,
    ]
    guard let source = CGImageSourceCreateWithData(picture as CFData, nil),
        let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    else { return nil }
    for quality in [0.85, 0.7, 0.5, 0.3] {
        let data = NSMutableData()
        guard let target = CGImageDestinationCreateWithData(data, UTType.jpeg.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(target, image, [kCGImageDestinationLossyCompressionQuality: quality] as CFDictionary)
        guard CGImageDestinationFinalize(target) else { return nil }
        if data.length <= maxBytes { return Cover(hash: SHA256.hash(data: data as Data).hex, jpeg: data as Data) }
    }
    return nil
}

/// A picture beside the files or in the main folder of the book: cover, folder, front, then the name of the book.
func coverFile(_ images: [SourceFile], bookPath: String, files: [String], title: String) -> SourceFile? {
    let folders = Set(files.map(folderOf) + [bookPath])
    let names = ["cover", "folder", "front", fold(title)]
    return images.filter { folders.contains(folderOf($0.path)) }
        .compactMap { image in names.firstIndex(of: fold(fileTitle(image.path))).map { ($0, image) } }
        .min { $0.0 < $1.0 }?.1
}
