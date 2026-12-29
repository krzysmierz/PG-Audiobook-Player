import Foundation
import Testing
@testable import Domain

private struct TransferCase: Decodable {
    struct Step: Decodable {
        let at: Int64
        let event: String
        let refusal: SyncRefusal?
        let needsTap, playing: Bool?
        let effects: [String]
    }

    let name, role: String
    let steps: [Step]
}

private struct PrepareCase: Decodable {
    let name, copy: String
    let busy, recognizing, isOpen, question, saved: Bool
    let device, refusal: SyncRefusal?
}

private func outgoing(_ step: TransferCase.Step) throws -> OutgoingTransfer.Event {
    switch step.event {
    case "WAITING": .waiting
    case "READY": .ready
    case "REFUSED": .refused(step.refusal)
    case "CANCELLED": .cancelled
    case "FAILED": .failed
    case "INTERRUPTED": .interrupted
    case "STARTED": .started
    case "notSaved": .notSaved
    case "stopped": .stopped
    case "touched": .touched
    case "disconnected": .disconnected
    case "connected": .connected
    case "tick": .tick
    default: throw CocoaError(.formatting)
    }
}

private func incoming(_ step: TransferCase.Step) throws -> IncomingTransfer.Event {
    switch step.event {
    case "REFUSED": .refused(step.refusal)
    case "offered": .offered
    case "checked": .checked(step.refusal, needsTap: step.needsTap ?? false)
    case "tap": .tapped(step.refusal)
    case "start": .start(step.refusal)
    case "grows": .grows
    case "saved": .saved
    case "notSaved": .notSaved
    case "CANCEL": .cancel
    case "disturbed": .disturbed
    case "acted": .acted
    case "closed": .closed
    case "disconnected": .disconnected
    case "tick": .tick
    default: throw CocoaError(.formatting)
    }
}

@Test func transfersMatchSharedCases() throws {
    let cases: [TransferCase] = try load("transfer.json")
    #expect(!cases.isEmpty)
    for c in cases {
        var source: OutgoingTransfer?
        var receiver: IncomingTransfer?
        for step in c.steps {
            let effects: [TransferEffect]
            switch (c.role, step.event) {
            case ("source", "begin"): (source, effects) = (OutgoingTransfer(id: "t", at: step.at), [.prepare])
            case ("source", "restored"): (source, effects) = (OutgoingTransfer(restored: "t"), [])
            case ("source", _):
                effects = try source!.on(outgoing(step), receiverPlays: step.playing ?? false, at: step.at)
            case (_, "take"): (receiver, effects) = (IncomingTransfer(taking: "t", at: step.at), [.take])
            case (_, "offered") where receiver == nil: (receiver, effects) = (IncomingTransfer(offered: "t"), [])
            default: effects = try receiver!.on(incoming(step), at: step.at)
            }
            #expect(effects.map(\.description) == step.effects, "\(c.name), \(step.at) \(step.event)")
        }
    }
}

@Test func prepareRefusalMatchesSharedCases() throws {
    let cases: [PrepareCase] = try load("transfer-prepare.json")
    #expect(!cases.isEmpty)
    for c in cases {
        let refusal = prepareRefusal(
            busy: c.busy, recognizing: c.recognizing, copy: try #require(CopyMatch(rawValue: c.copy)), isOpen: c.isOpen,
            question: c.question, saved: c.saved, device: c.device)
        #expect(refusal == c.refusal, "\(c.name)")
    }
}

@Test func libraryWrittenBeforeTransfersIsStillReadable() throws {
    let old = Data(#"{"installation": "mac", "books": {}, "results": {}}"#.utf8)
    let library = try JSONDecoder().decode(Library.self, from: old)
    #expect(library == Library(installation: "mac"))
}
