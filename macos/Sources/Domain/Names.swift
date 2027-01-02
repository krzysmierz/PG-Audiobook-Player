import Foundation

/// Lower case without diacritics, for comparing names and searching.
public func fold(_ text: String) -> String {
    var folded = String.UnicodeScalarView()
    for scalar in text.lowercased().decomposedStringWithCanonicalMapping.unicodeScalars where scalar.properties.generalCategory != .nonspacingMark {
        folded.append(scalar == "ł" ? "l" : scalar)
    }
    return String(folded)
}

/// Numbers by value, letters in the Polish order and folders level by level. An own order instead of the system
/// collation, because both platforms must put the files of a book in the same order. Tells whether `a` goes first.
public func isInNaturalOrder(_ a: String, _ b: String) -> Bool { naturalKey(a) < naturalKey(b) }

extension Sequence {
    /// Cuts every name into pieces only once. The order of equal names stays.
    public func sortedNaturally(by name: (Element) -> String) -> [Element] {
        map { (naturalKey(name($0)), $0) }.sorted { $0.0 < $1.0 }.map(\.1)
    }
}

private struct NaturalKey: Comparable {
    enum Piece: Equatable {
        case number([UInt8])
        /// The plain letter and the letter itself. One with a mark comes right after the plain one, as in Polish.
        case letter(UInt16, UInt16)

        var unit: UInt16 {
            switch self {
            case .number(let digits): UInt16(digits.first ?? 48)
            case .letter(_, let letter): letter
            }
        }
    }

    let folders: [[Piece]]
    let text: [UInt16]

    static func < (a: Self, b: Self) -> Bool { a.compared(to: b) < 0 }

    private func compared(to other: Self) -> Int {
        for (x, y) in zip(folders, other.folders) {
            let order = Self.compare(x, y)
            if order != 0 { return order }
        }
        if folders.count != other.folders.count { return folders.count - other.folders.count }
        return text == other.text ? 0 : text.lexicographicallyPrecedes(other.text) ? -1 : 1
    }

    private static func compare(_ a: [Piece], _ b: [Piece]) -> Int {
        for (x, y) in zip(a, b) {
            let order =
                switch (x, y) {
                case (.number(let p), .number(let q)): compareNumbers(p, q)
                case (.letter(let p, let pp), .letter(let q, let qq)): p == q ? Int(pp) - Int(qq) : Int(p) - Int(q)
                case (.number, .letter(let q, _)): Int(x.unit) - Int(q)
                case (.letter(let p, _), .number): Int(p) - Int(y.unit)
                }
            if order != 0 { return order }
        }
        return a.count - b.count
    }

    private static func compareNumbers(_ a: [UInt8], _ b: [UInt8]) -> Int {
        let (x, y) = (a.drop { $0 == 48 }, b.drop { $0 == 48 })
        if x.count != y.count { return x.count - y.count }
        return x.elementsEqual(y) ? 0 : x.lexicographicallyPrecedes(y) ? -1 : 1
    }
}

private func naturalKey(_ path: String) -> NaturalKey {
    let folders = path.split(separator: "/", omittingEmptySubsequences: false).map { name -> [NaturalKey.Piece] in
        var pieces: [NaturalKey.Piece] = []
        var digits: [UInt8] = []
        func endNumber() {
            if !digits.isEmpty { pieces.append(.number(digits)) }
            digits = []
        }
        for scalar in name.lowercased().precomposedStringWithCanonicalMapping.unicodeScalars {
            if scalar.isDigit {
                digits.append(UInt8(scalar.value))
                continue
            }
            endNumber()
            let letter = scalar.utf16.first!
            let plain = scalar.isASCII ? letter : fold(String(scalar)).utf16.first ?? letter
            pieces.append(.letter(plain, letter))
        }
        endNumber()
        return pieces
    }
    return NaturalKey(folders: folders, text: Array(path.utf16))
}

extension Unicode.Scalar {
    var isDigit: Bool { ("0"..."9").contains(self) }
}

func numbersIn(_ name: String) -> [Int64] { name.unicodeScalars.split { !$0.isDigit }.compactMap { Int64(String($0)) } }

public func fileName(_ path: String) -> String { path.lastIndex(of: "/").map { String(path[path.index(after: $0)...]) } ?? path }

public func fileTitle(_ path: String) -> String {
    let name = fileName(path)
    return name.lastIndex(of: ".").map { String(name[..<$0]) } ?? name
}

public func folderOf(_ path: String) -> String { path.lastIndex(of: "/").map { String(path[..<$0]) } ?? "" }

public func extensionOf(_ path: String) -> String {
    let name = fileName(path)
    return name.lastIndex(of: ".").map { name[name.index(after: $0)...].lowercased() } ?? ""
}
