import Domain
import Foundation
import Network
import Observation

/// Listens for the paired phone. Pairing rules live in `PairingHost`, playback never depends on this class.
@MainActor @Observable public final class LinkServer {
    public struct Offer: Equatable, Sendable {
        public let code: PairingCode
        /// Text of the QR code.
        public let link: String
        public let expires: Date
    }

    public private(set) var phone: PairedPhone?
    public private(set) var isListening = false
    public private(set) var isConnected = false
    public private(set) var offer: Offer?
    /// The device whose app has the older protocol.
    public private(set) var needsUpdate: Device?
    public private(set) var problem: Problem?
    /// The port could not be opened. Only a new server helps.
    public private(set) var listenError: String?

    public enum Device: Sendable { case phone, mac }
    public enum Problem: Sendable {
        /// The disk refused to save the pair.
        case storage
        /// The Mac has no address that the code could show.
        case noAddress
    }

    /// For typing by hand on the phone when the network blocks discovery.
    public var addresses: [String] { LocalInterface.current().filter { $0.subnet.address.count == 4 }.map(\.text) }

    /// Set before `start`. Without it the link only pairs.
    @ObservationIgnored public var sync: MacSync?
    @ObservationIgnored private var syncPeer: ObjectIdentifier?

    @ObservationIgnored private var host: PairingHost
    @ObservationIgnored private let identity: MacIdentity
    @ObservationIgnored private let file: URL
    @ObservationIgnored private let name: String
    @ObservationIgnored private let now: () -> PairingHost.Instant
    @ObservationIgnored private let wall: () -> Date
    @ObservationIgnored private let allowsLoopback: Bool
    @ObservationIgnored private var listener: NWListener?
    @ObservationIgnored private var port: UInt16 = 0
    @ObservationIgnored private var peers: [ObjectIdentifier: Peer] = [:]
    @ObservationIgnored private var expiry: Task<Void, Never>?

    /// The phone needs one. The rest is room for strangers during pairing, who are cut off after 10 s.
    private static let maximumPeers = 16

    private struct Peer {
        let connection: NWConnection
        var key: Data?
        var greeted = false
    }

    public init(
        identity: MacIdentity, file: URL, name: String, allowsLoopback: Bool = false,
        now: @escaping () -> PairingHost.Instant = { .now }, wall: @escaping () -> Date = { .now }
    ) throws {
        self.identity = identity
        self.file = file
        self.name = name
        self.now = now
        self.wall = wall
        self.allowsLoopback = allowsLoopback
        let saved = FileManager.default.fileExists(atPath: file.path)
            ? try JSONDecoder().decode(PairedPhone.self, from: Data(contentsOf: file)) : nil
        let remaining = saved?.expires.map { Duration.seconds($0.timeIntervalSince(wall())) }
        host = PairingHost(phone: saved, now: now(), remaining: remaining ?? PairingHost.validity)
        update()
    }

    public func start(port: UInt16) throws {
        let listener = try NWListener(using: parameters(), on: NWEndpoint.Port(rawValue: port)!)
        // A random name, because Bonjour announces it to the whole network.
        listener.service = NWListener.Service(name: "pg-\(UInt32.random(in: 0...UInt32.max))", type: "_pgaudiobook._tcp")
        listener.stateUpdateHandler = { [weak self] state in
            MainActor.assumeIsolated {
                switch state {
                case .ready: self?.isListening = true
                case .failed(let error): self?.stop()
                    self?.listenError = error.localizedDescription
                default: break
                }
            }
        }
        listener.newConnectionHandler = { [weak self] connection in
            MainActor.assumeIsolated { self?.accept(connection) }
        }
        listener.start(queue: .main)
        self.listener = listener
        self.port = port
    }

    public func stop() {
        listener?.cancel()
        listener = nil
        isListening = false
        for peer in peers.values { peer.connection.cancel() }
        peers = [:]
        endSync()
        host.cancelOffer()
        update()
    }

    public func addPhone() {
        let addresses = addresses
        guard !addresses.isEmpty else {
            problem = .noAddress
            return
        }
        var next = host
        guard isListening, let code = next.makeOffer(now: now()), save(next) else { return }
        update()
        offer = Offer(
            code: code, link: pairingLink(code: code, macKey: identity.publicKey, addresses: addresses, port: port),
            expires: .now + Double(PairingHost.validity.components.seconds))
    }

    public func cancelOffer() {
        host.cancelOffer()
        update()
    }

    public func unpair() {
        let key = host.phone?.key
        var next = host
        next.unpair()
        guard save(next) else { return }
        needsUpdate = nil
        for (id, peer) in peers where peer.key == key {
            send(LinkMessage(type: LinkMessage.Kind.unpair), to: id, thenClose: true)
        }
        syncPeer = nil
        sync?.unpaired()
        update()
    }

    // MARK: Connection

    private func parameters() -> NWParameters {
        let tls = NWProtocolTLS.Options()
        let options = tls.securityProtocolOptions
        sec_protocol_options_set_local_identity(options, sec_identity_create(identity.identity)!)
        sec_protocol_options_set_min_tls_protocol_version(options, .TLSv13)
        sec_protocol_options_set_peer_authentication_required(options, true)
        // A resumed session skips the key check, so an unpaired phone could come back.
        sec_protocol_options_set_tls_resumption_enabled(options, false)
        sec_protocol_options_set_tls_tickets_enabled(options, false)
        sec_protocol_options_set_verify_block(options, { [weak self] metadata, _, done in
            MainActor.assumeIsolated {
                done(peerKey(metadata).map { key in self.map { $0.host.admits(key, now: $0.now()) } ?? false } ?? false)
            }
        }, .main)
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        let parameters = NWParameters(tls: tls, tcp: tcp)
        parameters.prohibitedInterfaceTypes = [.other] // VPN tunnels
        parameters.allowLocalEndpointReuse = true // Restarting the app must not wait for old connections to time out.
        let webSocket = NWProtocolWebSocket.Options()
        webSocket.maximumMessageSize = 1 << 20
        webSocket.autoReplyPing = true
        parameters.defaultProtocolStack.applicationProtocols.insert(webSocket, at: 0)
        return parameters
    }

    private func isLocal(_ endpoint: NWEndpoint) -> Bool {
        guard let address = addressBytes(endpoint) else { return false }
        let subnets = LocalInterface.current().map(\.subnet)
            + (allowsLoopback ? [LocalSubnet(address: [127, 0, 0, 1], mask: [255, 0, 0, 0])] : [])
        return subnets.contains { $0.contains(address) }
    }

    private func accept(_ connection: NWConnection) {
        guard isLocal(connection.endpoint), peers.count < Self.maximumPeers else { return connection.cancel() }
        let id = ObjectIdentifier(connection)
        peers[id] = Peer(connection: connection)
        connection.stateUpdateHandler = { [weak self] state in
            MainActor.assumeIsolated {
                switch state {
                case .ready:
                    guard let tls = connection.metadata(definition: NWProtocolTLS.definition) as? NWProtocolTLS.Metadata,
                          let key = peerKey(tls.securityProtocolMetadata) else { return connection.cancel() }
                    self?.peers[id]?.key = key
                    self?.receive(from: id)
                case .failed: connection.cancel()
                case .cancelled:
                    self?.peers[id] = nil
                    if self?.syncPeer == id { self?.endSync() }
                    self?.update()
                default: break
                }
            }
        }
        connection.start(queue: .main)
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(10))
            // Holding the connection keeps its identifier from passing to a newer one, which would be closed instead.
            guard let self, peers[id]?.key.map({ self.host.knows($0, now: self.now()) }) != true else { return }
            connection.cancel()
        }
    }

    private func receive(from id: ObjectIdentifier) {
        peers[id]?.connection.receiveMessage { [weak self] data, context, _, error in
            MainActor.assumeIsolated {
                guard let self, let peer = self.peers[id] else { return }
                let metadata = context?.protocolMetadata(definition: NWProtocolWebSocket.definition) as? NWProtocolWebSocket.Metadata
                guard error == nil, metadata?.opcode == .text, let data,
                      let message = try? JSONDecoder().decode(LinkMessage.self, from: data)
                else { return peer.connection.cancel() }
                self.handle(message, from: id)
                if self.peers[id] != nil { self.receive(from: id) }
            }
        }
    }

    private func handle(_ message: LinkMessage, from id: ObjectIdentifier) {
        guard let key = peers[id]?.key else { return }
        typealias Kind = LinkMessage.Kind
        // Checked for every message, because the phone can be unpaired while its connection is open.
        let known = host.knows(key, now: now())
        switch message.type {
        case Kind.pairRequest:
            var next = host
            let proof = message.v == protocolVersion ? message.body.proof.flatMap { Data(hex: $0) } : nil
            guard let proof, let answer = next.request(from: key, proof: proof, macKey: identity.publicKey, now: now())
            else { return reject(message, from: id, reason: "PAIR_REJECTED") }
            guard save(next) else { return reject(message, from: id, reason: "STORAGE") }
            update()
            send(LinkMessage(type: Kind.pairAccept, re: message.id, body: .init(proof: answer.hex)), to: id)
        case _ where !known: reject(message, from: id, reason: "NOT_PAIRED")
        case Kind.pairDone where message.v == protocolVersion: confirm(key)
        case Kind.hello:
            guard message.v == protocolVersion else {
                needsUpdate = message.v < protocolVersion ? .phone : .mac
                return send(hello(re: message.id, to: id), to: id, thenClose: true)
            }
            needsUpdate = nil
            guard confirm(key, name: message.body.name.map { String($0.prefix(100)) }) else {
                return reject(message, from: id, reason: "STORAGE")
            }
            // The phone keeps one connection. An older one may be dead without the Mac knowing.
            for (other, peer) in peers where other != id && peer.key == key { peer.connection.cancel() }
            peers[id]?.greeted = true
            update()
            greet(message, from: id)
        case Kind.unpair where message.v == protocolVersion: unpair()
        case Kind.error: break
        case _ where syncPeer == id && sync != nil && MacSync.kinds.contains(message.type):
            sync?.receive(message)
        default: send(LinkMessage(type: Kind.error, re: message.id, body: .init(reason: "UNKNOWN_TYPE")), to: id)
        }
    }

    /// The Mac answers with the last numbers from the database, which it has to read first.
    private func greet(_ message: LinkMessage, from id: ObjectIdentifier) {
        guard let sync, let installation = message.body.installation, (1...64).contains(installation.utf8.count) else {
            return send(hello(re: message.id, to: id), to: id)
        }
        let partner = Greeting(installation: installation, received: message.body.received ?? [:])
        Task { [weak self] in
            let me = await sync.greeting()
            // The phone can have been unpaired in the meantime.
            guard let self, let peer = peers[id], let key = peer.key, host.knows(key, now: now()) else { return }
            var answer = hello(re: message.id, to: id)
            (answer.body.installation, answer.body.received) = (me.installation, me.received)
            send(answer, to: id)
            syncPeer = id
            sync.connected(partner, send: { [weak self] in self?.send($0, to: id) }, close: { peer.connection.cancel() })
        }
    }

    private func hello(re: String, to id: ObjectIdentifier) -> LinkMessage {
        var body = LinkMessage.Body(name: name)
        let local = addressBytes(peers[id]?.connection.currentPath?.localEndpoint)
        if let interface = LocalInterface.current().first(where: { $0.subnet.address == local }) {
            body.address = interface.text
            body.hardwareAddress = interface.hardwareAddress
        }
        return LinkMessage(type: LinkMessage.Kind.hello, re: re, body: body)
    }

    @discardableResult private func confirm(_ key: Data, name: String? = nil) -> Bool {
        var next = host
        guard next.confirm(key, name: name, now: now()), next.phone == host.phone || save(next) else { return false }
        host = next
        update()
        return true
    }

    private func reject(_ message: LinkMessage, from id: ObjectIdentifier, reason: String) {
        send(LinkMessage(type: LinkMessage.Kind.error, re: message.id, body: .init(reason: reason)), to: id, thenClose: true)
    }

    private func send(_ message: LinkMessage, to id: ObjectIdentifier, thenClose: Bool = false) {
        guard let connection = peers[id]?.connection, let data = try? JSONEncoder().encode(message) else { return }
        let context = NWConnection.ContentContext(
            identifier: message.type, metadata: [NWProtocolWebSocket.Metadata(opcode: .text)])
        if thenClose { peers[id]?.key = nil }
        connection.send(content: data, contentContext: context, completion: .contentProcessed { _ in
            if thenClose { connection.cancel() }
        })
    }

    private func endSync() {
        syncPeer = nil
        sync?.disconnected()
    }

    // MARK: State

    /// Keeps the previous state when the disk refuses, so the Mac never answers with a pair it would forget.
    private func save(_ next: PairingHost) -> Bool {
        do {
            if var phone = next.phone {
                phone.expires = phone.confirmed ? nil : next.deadline.map { wall() + Double(now().duration(to: $0).components.seconds) }
                try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
                try JSONEncoder().encode(phone).write(to: file, options: .atomic)
            } else if FileManager.default.fileExists(atPath: file.path) {
                try FileManager.default.removeItem(at: file)
            }
            host = next
            problem = nil
            return true
        } catch {
            problem = .storage
            return false
        }
    }

    private func update() {
        var next = host
        next.expire(now: now())
        if next.phone != host.phone { _ = save(next) }
        host = next
        phone = host.isPaired ? host.phone : nil
        isConnected = peers.values.contains { $0.greeted && $0.key == phone?.key }
        if !host.hasOffer { offer = nil }
        expiry?.cancel()
        guard let deadline = host.deadline else { return }
        expiry = Task { [weak self, now] in
            try? await Task.sleep(for: now().duration(to: deadline), clock: .continuous)
            guard !Task.isCancelled else { return }
            self?.update()
        }
    }
}

/// Reads only the first certificate. TLS proves possession of its key, while anyone can append a copied certificate.
private func peerKey(_ metadata: sec_protocol_metadata_t) -> Data? {
    var first: sec_certificate_t?
    sec_protocol_metadata_access_peer_certificate_chain(metadata) { first = first ?? $0 }
    return first.flatMap { SecCertificateCopyKey(sec_certificate_copy_ref($0).takeRetainedValue()) }.flatMap(subjectPublicKeyInfo)
}
