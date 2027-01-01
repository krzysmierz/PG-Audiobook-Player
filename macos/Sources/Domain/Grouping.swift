import Foundation

/// The path is relative to the source.
public struct ScannedFile: Equatable, Sendable {
    public let path: String
    public let tags: Tags

    public init(path: String, tags: Tags = Tags()) {
        self.path = path
        self.tags = tags
    }
}

/// The answer of the user about a folder.
public enum SplitRule: String, Codable, Sendable {
    case oneBook = "one_book"
    case bookPerFolder = "book_per_folder"
    case bookPerFile = "book_per_file"
    case skip
}

/// Files in the order of listening. The name is nil for the whole source, which has a name of its own.
public struct FoundBook: Codable, Equatable, Sendable {
    public let name: String?
    public let path: String
    public let files: [String]
}

public struct UndecidedFiles: Codable, Equatable, Sendable {
    public let path: String
    public let files: [String]
}

public struct Grouping: Equatable, Sendable {
    public let books: [FoundBook]
    public let undecided: [UndecidedFiles]
}

/// Finds the books of a source. Files are joined only when their names, numbers and tags agree, and the rest waits for
/// a decision. A decision in `rules` covers only the files of its folder that the automatic part cannot place.
public func groupFiles(_ files: [ScannedFile], rules: [String: SplitRule] = [:], wholeSource: Bool = false) -> Grouping {
    let sorted = files.sortedNaturally(by: \.path)
    if wholeSource { return Grouping(books: files.isEmpty ? [] : [folderBook("", sorted)], undecided: []) }
    var books: [FoundBook] = []
    var undecided: [UndecidedFiles] = []
    for set in joinDiscs(grouped(sorted) { folderOf($0.path) }) {
        var leftover: [ScannedFile] = []
        switch set.join {
        case .oneBook: books.append(folderBook(set.path, set.files))
        case .uncertain: leftover = set.files
        case .none: leftover = splitFolder(set.path, set.files, &books)
        }
        if leftover.isEmpty { continue }
        switch rules[set.path] ?? (discNumber(set.path) != nil ? rules[folderOf(set.path)] : nil) {
        case nil: undecided.append(UndecidedFiles(path: set.path, files: leftover.map(\.path)))
        case .skip: break
        case .oneBook: books.append(folderBook(set.path, leftover))
        case .bookPerFile: books += leftover.map(fileBook)
        case .bookPerFolder: books += grouped(leftover) { folderOf($0.path) }.map { folderBook($0.key, $0.items) }
        }
    }
    return Grouping(books: books.sortedNaturally { $0.files[0] }, undecided: undecided)
}

/// Rebuilds the folders of `UndecidedFiles` from the paths alone, because the tags are not kept.
public func undecidedFolders(_ paths: [String]) -> [UndecidedFiles] {
    let discs = discParents(Set(paths.map(folderOf)))
    return grouped(paths) { path in
        let folder = folderOf(path)
        return discs[folderOf(folder)]?.contains(folder) == true ? folderOf(folder) : folder
    }.map { UndecidedFiles(path: $0.key, files: $0.items.sortedNaturally { $0 }) }
}

/// Groups in the order of their first element, so the result does not depend on hashing.
private func grouped<T, Key: Hashable>(_ items: [T], by key: (T) -> Key) -> [(key: Key, items: [T])] {
    var places: [Key: Int] = [:]
    var groups: [(key: Key, items: [T])] = []
    for item in items {
        let itsKey = key(item)
        if let place = places[itsKey] {
            groups[place].items.append(item)
        } else {
            places[itsKey] = groups.count
            groups.append((itsKey, [item]))
        }
    }
    return groups
}

/// Folders with at least two numbered discs.
private func discParents(_ folders: Set<String>) -> [String: Set<String>] {
    Dictionary(grouping: folders.filter { discNumber($0) != nil }, by: folderOf).filter { $0.value.count > 1 }.mapValues(Set.init)
}

private struct FileSet {
    enum Join { case oneBook, uncertain, none }

    let path: String
    let files: [ScannedFile]
    var join = Join.none
}

private func joinDiscs(_ folders: [(key: String, items: [ScannedFile])]) -> [FileSet] {
    let discs = discParents(Set(folders.map(\.key)))
    let files = Dictionary(uniqueKeysWithValues: folders.map { ($0.key, $0.items) })
    var sets: [FileSet] = []
    for (folder, items) in folders where discs[folder] == nil && discs[folderOf(folder)]?.contains(folder) != true {
        sets.append(FileSet(path: folder, files: items))
    }
    for (parent, unordered) in discs.sorted(by: { isInNaturalOrder($0.key, $1.key) }) {
        let inside = unordered.sortedNaturally { $0 }
        let own = files[parent] ?? []
        let albums = inside.map { disc in Set(files[disc, default: []].compactMap { album($0).map(withoutNumbers) }) }
        let names = albums.reduce(into: Set()) { $0.formUnion($1) }
        if names.count > 1, albums.allSatisfy({ $0.count == 1 }) {
            sets += (inside + [parent]).compactMap { folder in files[folder].map { FileSet(path: folder, files: $0) } }
            continue
        }
        // Volumes can be parts of one recording or books of a series.
        let areUnnamedVolumes = names.isEmpty && inside.contains { fold(fileName($0)).hasPrefix("vol") }
        let isUncertain = !own.isEmpty || names.count > 1 || areUnnamedVolumes || !areUnique(inside.map(discNumber))
        let all = (own + inside.flatMap { files[$0, default: []] }).sortedNaturally(by: \.path)
        sets.append(FileSet(path: parent, files: all, join: isUncertain ? .uncertain : .oneBook))
    }
    return sets
}

/// Adds the books it is sure about to `books` and returns the other files.
private func splitFolder(_ path: String, _ files: [ScannedFile], _ books: inout [FoundBook]) -> [ScannedFile] {
    if files.count == 1 {
        books.append(path.isEmpty ? fileBook(files[0]) : folderBook(path, files))
        return []
    }
    if files.allSatisfy({ extensionOf($0.path) == "m4b" }) {
        if areParts(files) { books.append(folderBook(path, files)) } else { books += files.map(fileBook) }
        return []
    }
    let unnamed = files.filter { album($0) == nil }
    let albums = grouped(files.filter { album($0) != nil }, by: album).map(\.items)
    if albums.isEmpty { return splitByName(path, files, &books) }
    if albums.count == 1, unnamed.isEmpty {
        books.append(folderBook(path, files))
        return []
    }
    if albums.allSatisfy({ $0.count == 1 }), areNumbered(files) { return files }
    books += albums.map { $0.count == 1 ? fileBook($0[0]) : FoundBook(name: $0[0].tags.album?.trimmed, path: path, files: order($0)) }
    return unnamed
}

private func splitByName(_ path: String, _ files: [ScannedFile], _ books: inout [FoundBook]) -> [ScannedFile] {
    func haveOwnNumbers(_ files: [ScannedFile]) -> Bool { areUnique(files.map { numbersIn(fileTitle($0.path)) }) }
    let names = grouped(files) { fold(withoutNumbers(fileTitle($0.path))) }
    let isOneName = names.count == 1 && !names[0].key.isEmpty && haveOwnNumbers(files)
    if isOneName || areNumbered(files) {
        books.append(folderBook(path, files))
        return []
    }
    var unsure: [ScannedFile] = []
    for (name, group) in names {
        if !name.isEmpty, group.count > 1, haveOwnNumbers(group) {
            books.append(FoundBook(name: withoutNumbers(fileTitle(group[0].path)), path: path, files: order(group)))
        } else {
            unsure += group
        }
    }
    return unsure.sortedNaturally(by: \.path)
}

private func areParts(_ files: [ScannedFile]) -> Bool {
    if album(files[0]) != nil, Set(files.map(album)).count == 1, tagNumbers(files) != nil { return true }
    let names = files.map { fold(fileTitle($0.path)) }
    return names.allSatisfy { $0.contains(partName) } && Set(names.map(withoutNumbers)).count == 1 && areUnique(names.map(numbersIn))
}

/// Every name starts with another number and a single number has no gaps, unlike years.
private func areNumbered(_ files: [ScannedFile]) -> Bool {
    let numbers = files.map { fileTitle($0.path).prefixMatch(of: leadingNumbers).map { numbersIn(String($0.output)) } ?? [] }
    guard areUnique(numbers), !numbers.contains([]) else { return false }
    let firsts = numbers.map { $0[0] }
    return numbers.contains { $0.count > 1 } || firsts.max()! - firsts.min()! == files.count - 1
}

/// Places given by the tags. They count only when they are complete and do not repeat.
private func tagNumbers(_ files: [ScannedFile]) -> [[Int]]? {
    let numbers = files.compactMap { file in file.tags.track.map { [file.tags.disc ?? 0, $0] } }
    return numbers.count == files.count && areUnique(numbers) ? numbers : nil
}

/// `files` are in the natural order.
private func order(_ files: [ScannedFile]) -> [String] {
    let paths = files.map(\.path)
    if let numbers = tagNumbers(files) {
        return zip(numbers, paths).sorted { $0.0.lexicographicallyPrecedes($1.0) }.map(\.1)
    }
    let discs = paths.compactMap { discNumber(folderOf($0)) }
    guard discs.count == paths.count, Set(paths.map { folderOf(folderOf($0)) }).count == 1 else { return paths }
    return zip(discs, paths).stablySorted(by: \.0).map(\.1)
}

// Regular expressions are not `Sendable`, but nothing changes these.
nonisolated(unsafe) private let discFolder = /(?:cd|disc|disk|plyta|part|czesc|vol)[ ._\-]*([0-9]+)/.matchingSemantics(.unicodeScalar)
nonisolated(unsafe) private let partName = /(?:cd|disc|disk|plyta|part|czesc|cz)[ ._\-]*[0-9]+/.matchingSemantics(.unicodeScalar)
nonisolated(unsafe) private let leadingNumbers = /[0-9]+(?:[ ._\-]+[0-9]+)*/.matchingSemantics(.unicodeScalar)

private func folderBook(_ path: String, _ files: [ScannedFile]) -> FoundBook {
    let name = fileName(path)
    return FoundBook(name: name.isEmpty ? nil : name, path: path, files: order(files))
}

private func fileBook(_ file: ScannedFile) -> FoundBook { FoundBook(name: fileTitle(file.path), path: file.path, files: [file.path]) }
private func album(_ file: ScannedFile) -> String? { file.tags.album?.trimmed.map(fold) }
private func discNumber(_ folder: String) -> Int64? { fold(fileName(folder)).wholeMatch(of: discFolder).flatMap { Int64($0.output.1) } }

private func withoutNumbers(_ name: String) -> String {
    let words = name.unicodeScalars.split { $0.properties.isWhitespace || $0.isDigit }.map(String.init).joined(separator: " ")
    return words.trimmingCharacters(in: CharacterSet(charactersIn: " ._-–,#()[]"))
}

private func areUnique<T: Hashable>(_ items: [T]) -> Bool { Set(items).count == items.count }
