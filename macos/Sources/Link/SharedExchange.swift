import Domain
import Foundation

/// What a device says about itself in `HELLO`.
struct Greeting: Sendable {
    let installation: String
    let received: [String: Int64]
}

/// Brings the shared data of both devices together over one connection. Each side sends what the other has not received,
/// one portion at a time, and goes on with changes made later. The same on both devices.
@MainActor final class SharedExchange {
    private let books: any SyncedBooks
    private let partner: Greeting
    private let send: (LinkMessage) -> Void
    /// Both sides have everything from before the connection, so the files of every book are known in their order.
    private let onReady: () async -> Void
    /// The other device has just learned about these editions.
    private let onAnnounced: ([String]) async -> Void

    private var sent, target: Int64
    private var sentCopies: [String: Copies]?
    private var waiting: [SharedPart] = []
    private var inFlight: String?
    private var announced: [String] = []
    /// A received portion whose pictures are still on their way.
    private var incomplete: (id: String, part: SharedPart, covers: [String])?
    private var hasSentAll = false
    private var hasReceivedAll = false
    var isReady: Bool { hasSentAll && hasReceivedAll }

    init(
        books: any SyncedBooks, partner: Greeting, send: @escaping (LinkMessage) -> Void, onReady: @escaping () async -> Void,
        onAnnounced: @escaping ([String]) async -> Void
    ) {
        (self.books, self.partner, self.send, self.onReady, self.onAnnounced) = (books, partner, send, onReady, onAnnounced)
        sent = partner.received[books.installation] ?? 0
        target = sent
    }

    func pump() async {
        guard inFlight == nil else { return }
        if waiting.isEmpty { await collect() }
        guard !waiting.isEmpty else { return }
        let part = waiting.removeFirst()
        announced += part.editions.map(\.uid)
        let message = LinkMessage(type: LinkMessage.Kind.shared, body: .init(shared: part))
        inFlight = message.id
        send(message)
    }

    private func collect() async {
        let copies = await books.copies()
        guard let series = await books.changed(since: sent) else { return }
        var changed: [String: Copies]
        if let known = sentCopies {
            let gone = known.keys.filter { copies[$0] == nil }.map { ($0, Copies.none) }
            changed = copies.filter { known[$0] != $1 }.merging(gone) { $1 }
            // The other device may not have known these books when it heard about their files.
            for edition in series.parts.flatMap(\.editions) { changed[edition.uid] = copies[edition.uid] ?? Copies.none }
            if series.isEmpty, changed.isEmpty { return }
        } else {
            changed = copies
        }
        waiting = series.parts
        waiting[waiting.count - 1].copies = changed
        waiting[waiting.count - 1].areCopiesComplete = sentCopies == nil
        sentCopies = copies
        target = series.seq
    }

    /// `false` when the message is damaged or cannot be saved, so the connection has to close.
    func handle(_ message: LinkMessage) async -> Bool {
        typealias Kind = LinkMessage.Kind
        switch message.type {
        case Kind.shared:
            guard let part = message.body.shared, part.isValid, incomplete == nil else { return false }
            incomplete = (message.id, part, await books.missingCovers(part))
            return await askForCover()
        case Kind.sharedAck:
            guard let inFlight, message.re == inFlight else { return true }
            self.inFlight = nil
            if waiting.isEmpty {
                sent = target
                let wasReady = isReady
                hasSentAll = true
                let editions = announced
                announced = []
                if !wasReady, isReady { await onReady() } else if wasReady, !editions.isEmpty { await onAnnounced(editions) }
            }
            await pump()
        case Kind.coverGet:
            guard let hash = message.body.cover else { return false }
            let jpeg = await books.cover(hash)?.base64EncodedString()
            send(LinkMessage(type: Kind.cover, re: message.id, body: .init(cover: hash, jpeg: jpeg)))
        case Kind.cover:
            guard let hash = incomplete?.covers.first, message.body.cover == hash else { return true }
            if let text = message.body.jpeg {
                guard let jpeg = Data(base64Encoded: text) else { return false }
                await books.saveCover(hash, jpeg)
            }
            incomplete?.covers.removeFirst()
            return await askForCover()
        default: break
        }
        return true
    }

    private func askForCover() async -> Bool {
        guard let waits = incomplete else { return true }
        if let hash = waits.covers.first {
            send(LinkMessage(type: LinkMessage.Kind.coverGet, body: .init(cover: hash)))
            return true
        }
        guard await books.take(waits.part, from: partner.installation) else { return false }
        incomplete = nil
        send(LinkMessage(type: LinkMessage.Kind.sharedAck, re: waits.id))
        if waits.part.seq != nil, !hasReceivedAll {
            hasReceivedAll = true
            if isReady { await onReady() }
        }
        // What came may have to go back under a new number.
        await pump()
        return true
    }

    static let kinds: Set = [LinkMessage.Kind.shared, LinkMessage.Kind.sharedAck, LinkMessage.Kind.coverGet, LinkMessage.Kind.cover]
}
