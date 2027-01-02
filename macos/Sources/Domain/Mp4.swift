import Foundation

/// An unfinished copy of an M4B says its full length, and the player would go on through silence after the cut. Every
/// part of the file starts with its size, so a cut shows without reading the sound. False for other formats.
public func isCutMp4(count: Int, read: (_ offset: Int, _ count: Int) throws -> Data) rethrows -> Bool {
    var at = 0
    while count - at >= 8 {
        let header = Array(try read(at, min(16, count - at)))
        guard header.count >= 8 else { return false }
        if at == 0, header[4..<8] != ArraySlice("ftyp".utf8) { return false }
        func number(_ range: Range<Int>) -> UInt64 { header[range].reduce(0) { $0 << 8 | UInt64($1) } }
        var size = number(0..<4)
        // The last part can go on to the end of the file without saying its size.
        if size == 0 { return false }
        if size == 1 {
            if header.count < 16 { return true }
            size = number(8..<16)
        }
        if size < 8 { return false }
        if size > UInt64(count - at) { return true }
        at += Int(size)
    }
    return false
}
