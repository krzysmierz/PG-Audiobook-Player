public enum Verdict: String, Sendable { case mac, phone, merge, ask }

/// Decides between independent changes of the same book. Only the Mac applies the result, and never while both play.
public func judge(mac: BookState, phone: BookState) -> Verdict {
    if mac.cycle != phone.cycle { return .ask }
    if mac.furthest == phone.furthest { return mac.place == phone.place ? .merge : .ask }
    if phone.playing { return .phone }
    if mac.playing { return .mac }
    return mac.furthest > phone.furthest ? .mac : .phone
}

/// Reasons in `REFUSED`.
public enum SyncRefusal: String, Codable, Sendable {
    case noCopy = "NO_COPY", copyDiffers = "COPY_DIFFERS", storage = "STORAGE", active = "ACTIVE", stale = "STALE"
    case conflict = "CONFLICT", grantExpired = "GRANT_EXPIRED", grantVoid = "GRANT_VOID"
    /// The receiver is still recognizing its open files.
    case checking = "CHECKING"
    /// The file is missing or unreadable, or another book is open.
    case fileUnavailable = "FILE_UNAVAILABLE"
    case noOutput = "NO_OUTPUT", audioBusy = "AUDIO_BUSY", lidClosed = "LID_CLOSED", notPlaying = "NOT_PLAYING"
    case busy = "BUSY", tapExpired = "TAP_EXPIRED"

    /// The device cannot play even its own place.
    var preventsPlayback: Bool { [.fileUnavailable, .noOutput, .audioBusy, .lidClosed].contains(self) }
}

public enum CopyMatch: String, Sendable { case same, noCopy = "NO_COPY", copyDiffers = "COPY_DIFFERS" }
public enum GrantCheck: String, Sendable { case none, valid, expired, void }

/// Nil when the receiver of `SYNC_SET` may set the place. `question` covers an open one and changes that need one.
/// While `recognizing` its open files, the receiver cannot tell whether it is playing this very book.
public func syncRefusal(
    recognizing: Bool, copy: CopyMatch, question: Bool, playing: Bool, grant: GrantCheck, basisIsCurrent: Bool
) -> SyncRefusal? {
    if recognizing { return .checking }
    switch copy {
    case .noCopy: return .noCopy
    case .copyDiffers: return .copyDiffers
    case .same: break
    }
    if question { return .conflict }
    switch grant {
    case .valid: return nil
    case .expired: return .grantExpired
    case .void: return .grantVoid
    case .none: return playing ? .active : basisIsCurrent ? nil : .stale
    }
}

extension Library {
    /// A shared file under another fingerprint means another copy of the same recording.
    public func match(_ state: BookState) -> CopyMatch {
        guard let book = state.book else { return .copyDiffers }
        if books[book]?.hashes != nil { return .same }
        let shares = state.trackHash.map { hash in books.values.contains { $0.hashes?.contains(hash) == true } }
        return shares == true ? .copyDiffers : .noCopy
    }
}
