/*
 Everything that both devices keep about the library, apart from the current places, which travel in `STATE`.
 Files are named by their hashes, never by paths.
 */

/// A place in the file with `hash`. The same file can be in a book twice, and then `track` tells which one it is.
public struct SharedPlace: Codable, Equatable, Sendable {
    public let track: Int
    public let hash: String
    public let offsetMs: Int64

    public init(track: Int, hash: String, offsetMs: Int64) { (self.track, self.hash, self.offsetMs) = (track, hash, offsetMs) }

    /// Nil when this device does not know the file.
    public func track(in hashes: [String?]) -> Int? {
        hashes.indices.contains(track) && hashes[track] == hash ? track : hashes.firstIndex(of: hash)
    }

    var isValid: Bool { TrackPosition(track: track, offsetMs: offsetMs).isValid && hash.isHash }
}

public struct SharedTrack: Codable, Equatable, Sendable {
    public let hash: String
    public let size: Int64
    public let durationMs: Int64?
    public let durationSource: String?

    public init(hash: String, size: Int64, durationMs: Int64?, durationSource: String?) {
        (self.hash, self.size, self.durationMs, self.durationSource) = (hash, size, durationMs, durationSource)
    }

    var isValid: Bool {
        hash.isHash && (0...longestMs).contains(size) && (0...longestMs).contains(durationMs ?? 0)
            && (durationMs == nil ? durationSource == nil : ["mp3_frames", "container", "decoder"].contains(durationSource))
    }
}

public struct SharedChapter: Codable, Equatable, Sendable {
    public let key, title: String
    public let place: SharedPlace

    public init(key: String, title: String, place: SharedPlace) { (self.key, self.title, self.place) = (key, title, place) }
}

public enum Copies: String, Codable, Sendable { case none = "NONE", partial = "PARTIAL", complete = "COMPLETE" }

/// Data read from the files. `hasCopy` when they are on the sending device. `listening` tells whether a removal covers what has been heard.
public struct SharedEdition: Codable, Equatable, Sendable {
    public var uid: String
    public var tracks: [SharedTrack]
    public var tracksRevision = Revision()
    public var addedAtMs: Int64
    public var title: String
    public var author, narrator, language: String?
    public var year: Int?
    public var series: String?
    public var seriesHundredths: Int?
    public var cover: String?
    public var chapters: [SharedChapter] = []
    public var hasCopy = false
    public var listening = Revision()

    public init(uid: String, tracks: [SharedTrack], addedAtMs: Int64, title: String) {
        (self.uid, self.tracks, self.addedAtMs, self.title) = (uid, tracks, addedAtMs, title)
    }

    var isValid: Bool {
        uid.isHash && (1...mostTracks).contains(tracks.count) && tracks.allSatisfy(\.isValid) && tracksRevision.isValid && listening.isValid
            && addedAtMs.isTime && title.isText && [author, narrator, language, series].allSatisfy { $0?.isText ?? true } && cover.isHashOrNil
            && seriesHundredths ?? 0 >= 0 && chapters.allSatisfy { $0.key.isValidId && $0.title.isText && $0.place.isValid }
    }
}

public struct SharedOverride: Codable, Equatable, Sendable {
    public let uid, field: String
    public let value: String?
    public let revision: Revision

    public init(uid: String, field: String, value: String?, revision: Revision) {
        (self.uid, self.field, self.value, self.revision) = (uid, field, value, revision)
    }

    var isValid: Bool {
        guard uid.isHash, revision.isValid else { return false }
        return switch field {
        case "title", "author", "series": value?.isText ?? true
        case "series_hundredths": value.map { Int32($0) ?? -1 >= 0 } ?? true
        case "cover", "linked": value.isHashOrNil
        case "shelved": value == nil || value == "0" || value == "1"
        default: false
        }
    }
}

public struct SharedChapterEdit: Codable, Equatable, Sendable {
    public let uid, key, title: String
    public let place: SharedPlace
    public let isDeleted: Bool
    public let revision: Revision

    public init(uid: String, key: String, title: String, place: SharedPlace, isDeleted: Bool, revision: Revision) {
        (self.uid, self.key, self.title, self.place, self.isDeleted, self.revision) = (uid, key, title, place, isDeleted, revision)
    }
}

/// A cycle that is not the current one.
public struct SharedCycle: Codable, Equatable, Sendable {
    public let uid, id: String
    public let startedAtMs, finishedAtMs: Int64?
    public let furthest: SharedPlace

    public init(uid: String, id: String, startedAtMs: Int64?, finishedAtMs: Int64?, furthest: SharedPlace) {
        (self.uid, self.id, self.startedAtMs, self.finishedAtMs, self.furthest) = (uid, id, startedAtMs, finishedAtMs, furthest)
    }
}

public struct SharedHistory: Codable, Equatable, Sendable {
    public let uid, id, cycle: String
    public let place, furthest: SharedPlace
    public let atMs: Int64
    public let isUndone: Bool

    public init(uid: String, id: String, cycle: String, place: SharedPlace, furthest: SharedPlace, atMs: Int64, isUndone: Bool) {
        (self.uid, self.id, self.cycle, self.place, self.furthest) = (uid, id, cycle, place, furthest)
        (self.atMs, self.isUndone) = (atMs, isUndone)
    }
}

public struct SharedSetting: Codable, Equatable, Sendable {
    public let name, value: String
    public let revision: Revision

    public init(name: String, value: String, revision: Revision) { (self.name, self.value, self.revision) = (name, value, revision) }
}

public struct SharedRemoval: Codable, Equatable, Sendable {
    public let uid, title: String
    public let revision: Revision
    public let removedAtMs: Int64

    public init(uid: String, title: String, revision: Revision, removedAtMs: Int64) {
        (self.uid, self.title, self.revision, self.removedAtMs) = (uid, title, revision, removedAtMs)
    }
}

/// One `SHARED` message. Only the last of a series has `seq`, the number to remember as received.
public struct SharedPart: Codable, Equatable, Sendable {
    public var editions: [SharedEdition] = []
    public var overrides: [SharedOverride] = []
    public var chapters: [SharedChapterEdit] = []
    public var cycles: [SharedCycle] = []
    public var history: [SharedHistory] = []
    public var settings: [SharedSetting] = []
    public var removals: [SharedRemoval] = []
    /// Which files the sender can play now, by edition. The first series of a connection names all that it has.
    public var copies: [String: Copies] = [:]
    public var areCopiesComplete = false
    /// The series holds the changes after this number.
    public var since: Int64 = 0
    public var seq: Int64?

    public init() {}

    /// Everything that a damaged or hostile message could break in the database or on the screen.
    public var isValid: Bool {
        (0...longestMs).contains(seq ?? 0) && (-longestMs...longestMs).contains(since) && editions.allSatisfy(\.isValid) && overrides.allSatisfy(\.isValid)
            && chapters.allSatisfy { $0.uid.isHash && $0.key.isValidId && $0.title.isText && $0.place.isValid && $0.revision.isValid }
            && cycles.allSatisfy { $0.uid.isHash && $0.id.isValidId && $0.furthest.isValid && ($0.startedAtMs ?? 0).isTime && ($0.finishedAtMs ?? 0).isTime }
            && history.allSatisfy {
                $0.uid.isHash && $0.id.isValidId && $0.cycle.isValidId && $0.place.isValid && $0.furthest.isValid && $0.atMs.isTime
            }
            && settings.allSatisfy { $0.name.isValidId && $0.value.count <= 1_000 && $0.revision.isValid }
            && removals.allSatisfy { $0.uid.isHash && $0.title.isText && $0.revision.isValid && $0.removedAtMs.isTime }
            && copies.keys.allSatisfy(\.isHash)
    }

    /// Pictures that the receiver needs before it can save this part.
    public var covers: Set<String> { Set(editions.compactMap(\.cover) + overrides.filter { $0.field == "cover" }.compactMap(\.value)) }
}

/// Everything that the other device has not received yet, in portions. `seq` is the number of the last change in them.
public struct SharedSeries: Equatable, Sendable {
    public let parts: [SharedPart]
    public let seq: Int64

    public init(parts: [SharedPart], seq: Int64) { (self.parts, self.seq) = (parts, seq) }

    public var isEmpty: Bool {
        var nothing = SharedPart()
        (nothing.since, nothing.seq) = (parts[0].since, seq)
        return parts == [nothing]
    }
}

extension String {
    fileprivate var isText: Bool { utf16.count <= 2_000 }
}

extension Int64 {
    fileprivate var isTime: Bool { (0...longestMs).contains(self) }
}

public enum RecordChange: String, Sendable { case keep, take, join }

/// Take the value of the other device or keep the own one, in both cases with `revision`.
public struct RecordSettlement: Equatable, Sendable {
    public let change: RecordChange
    public let revision: Revision
}

/// What to do with a record from the other device. Independent changes are settled by the Mac alone, where the value of the
/// phone holds, except that an edited chapter survives its removal.
public func settleRecord(
    _ mine: Revision?, _ theirs: Revision, side: Side, me: String, mineDeleted: Bool = false, theirsDeleted: Bool = false
) -> RecordSettlement {
    guard let mine else { return RecordSettlement(change: .take, revision: theirs) }
    switch mine.compared(to: theirs) {
    case .equal, .newer: return RecordSettlement(change: .keep, revision: mine)
    case .older: return RecordSettlement(change: .take, revision: theirs)
    case .independent:
        if side == .phone { return RecordSettlement(change: .keep, revision: mine) }
        let joined = mine.joined(with: theirs)
        return RecordSettlement(change: theirsDeleted && !mineDeleted ? .join : .take, revision: joined.setting(me, to: joined[me] + 1))
    }
}

/// Nil keeps the own order. Automatic imports can order the same files in two ways without any revision.
public func settleOrder(
    _ mine: [String?], _ mineRevision: Revision, _ theirs: [String], _ theirsRevision: Revision, side: Side, me: String
) -> RecordSettlement? {
    guard !mine.contains(nil), mine.compactMap({ $0 }).sorted() == theirs.sorted() else { return nil }
    if mine != theirs, mineRevision == theirsRevision {
        return side == .phone ? nil : RecordSettlement(change: .take, revision: mineRevision.setting(me, to: mineRevision[me] + 1))
    }
    let settled = settleRecord(mineRevision, theirsRevision, side: side, me: me)
    return settled.change == .keep ? nil : settled
}

/// A removal holds only for a device that has no files of the book and has not listened since.
public func removes(_ removal: Revision, listening: Revision, hasCopy: Bool) -> Bool {
    !hasCopy && [.older, .equal].contains(listening.compared(to: removal))
}
