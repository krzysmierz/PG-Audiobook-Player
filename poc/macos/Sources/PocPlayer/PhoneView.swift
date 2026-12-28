import CoreImage.CIFilterBuiltins
import Domain
import Link
import SwiftUI

/// Starts the link beside playback, which works the same when this fails.
@MainActor @Observable final class PhoneLink {
    private(set) var server: LinkServer?
    private(set) var error: String?
    private(set) var sync: MacSync?

    private let folder = URL.applicationSupportDirectory.appending(path: "PG Audiobook PoC")
    private var keyFile: URL { folder.appending(path: "link-key.json") }
    private var phoneFile: URL { folder.appending(path: "phone.json") }

    func start(player: any SyncedPlayer) {
        if sync == nil { sync = MacSync(player: player) }
        start()
    }

    func start() {
        guard server == nil else { return }
        error = nil
        do {
            let server = try LinkServer(
                identity: .stored(in: keyFile), file: phoneFile, name: Host.current().localizedName ?? "Mac")
            server.sync = sync
            try server.start(port: 47820)
            self.server = server
        } catch {
            self.error = "Połączenie z telefonem jest wyłączone. \(error.localizedDescription)"
        }
    }

    func restart() {
        server?.stop()
        server = nil
        start()
    }

    /// The way out when the key cannot be read, for example after restoring a backup on another Mac.
    func reset() {
        for file in [keyFile, phoneFile] { try? FileManager.default.removeItem(at: file) }
        start()
    }
}

struct PhoneView: View {
    let link: PhoneLink
    @State private var asksToUnpair = false
    @State private var asksToReset = false

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Telefon").font(.headline)
            if let server = link.server {
                if let phone = server.phone {
                    Text("\(phone.name ?? "Telefon") · \(server.isConnected ? "połączony" : "niedostępny")")
                    Button("Odłącz urządzenie…") { asksToUnpair = true }
                } else {
                    Text("Brak sparowanego telefonu").foregroundStyle(.secondary)
                    Button("Dodaj telefon", action: server.addPhone).disabled(!server.isListening)
                }
                if let device = server.needsUpdate {
                    Text(device == .mac ? "Zaktualizuj aplikację na tym Macu" : "Zaktualizuj aplikację na telefonie")
                        .foregroundStyle(.red)
                }
                if let error = server.error { Text(error).foregroundStyle(.red) }
                if let error = server.listenError {
                    Text(error).foregroundStyle(.red)
                    Button("Spróbuj ponownie", action: link.restart)
                }
            }
            if let error = link.error {
                Text(error).foregroundStyle(.red)
                HStack {
                    Button("Spróbuj ponownie", action: link.start)
                    Button("Usuń parowanie i zacznij od nowa…") { asksToReset = true }
                }
            }
        }
        .sheet(isPresented: Binding(get: { link.server?.offer != nil }, set: { if !$0 { link.server?.cancelOffer() } })) {
            if let offer = link.server?.offer { OfferView(offer: offer) { link.server?.cancelOffer() } }
        }
        .confirmationDialog("Odłączyć telefon?", isPresented: $asksToUnpair) {
            Button("Odłącz urządzenie", role: .destructive) { link.server?.unpair() }
            Button("Anuluj", role: .cancel) {}
        } message: {
            Text("Telefon straci dostęp do tego Maca. Biblioteka i postęp zostaną na obu urządzeniach.")
        }
        .confirmationDialog("Usunąć parowanie?", isPresented: $asksToReset) {
            Button("Usuń parowanie", role: .destructive, action: link.reset)
            Button("Anuluj", role: .cancel) {}
        } message: {
            Text("Telefon trzeba będzie sparować ponownie. Biblioteka i postęp zostaną.")
        }
    }
}

private struct OfferView: View {
    let offer: LinkServer.Offer
    let cancel: () -> Void

    var body: some View {
        VStack(spacing: 16) {
            Text("Dodaj telefon").font(.title2)
            Text("W aplikacji na telefonie wybierz „Dodaj Maca” i zeskanuj kod.").multilineTextAlignment(.center)
            if let image = qrCode(offer.link) {
                Image(decorative: image, scale: 1).interpolation(.none).resizable()
                    .frame(width: 240, height: 240).padding(12).background(.white)
            }
            Text("Albo wpisz kod").foregroundStyle(.secondary)
            Text(offer.code.grouped).font(.title.monospaced()).textSelection(.enabled)
            Text("Kod wygaśnie za \(Text(timerInterval: .now...max(offer.expires, .now), countsDown: true))").monospacedDigit()
            Button("Anuluj", role: .cancel, action: cancel).keyboardShortcut(.cancelAction)
        }
        .padding(24)
        .frame(width: 360)
    }
}

private func qrCode(_ text: String) -> CGImage? {
    let filter = CIFilter.qrCodeGenerator()
    filter.message = Data(text.utf8)
    return filter.outputImage.flatMap { CIContext().createCGImage($0, from: $0.extent) }
}
