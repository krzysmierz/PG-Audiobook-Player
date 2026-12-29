import Domain
import Link
import Media
import SwiftUI

/// One button in one place for **Przenieś odtwarzanie**, in either direction.
struct TransferView: View {
    let sync: MacSync
    let engine: PlayerEngine

    private var transfer: MacTransfer { sync.transfer }
    private var phonePlays: Bool { sync.phone?.playing == true }
    private var isSameBook: Bool { engine.openBook != nil && sync.phone?.book == engine.openBook }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                if !engine.isPlaying, phonePlays {
                    Button("Przejmij z telefonu", action: transfer.takeOver).disabled(transfer.isActive || !isSameBook)
                } else {
                    Button("Przenieś na telefon", action: transfer.handOver)
                        .disabled(transfer.progress != nil || !engine.isPlaying || !sync.isConnected || engine.openBook == nil)
                }
                if transfer.progress != nil, transfer.progress != .unresolved, transfer.progress != .startingThere {
                    Button("Anuluj", role: .cancel, action: transfer.cancel)
                }
            }
            Text(status).font(.callout).foregroundStyle(.secondary)
            if transfer.progress == nil, let notice = transfer.notice {
                Text(text(notice)).foregroundStyle([.startedThere, .startedHere, .pausedForPhone].contains(notice) ? .primary : Color.red)
            }
        }
        .frame(maxWidth: 460, alignment: .leading)
        .fixedSize(horizontal: false, vertical: true)
    }

    private var status: String {
        switch transfer.progress {
        case .preparing: "Sprawdzanie, czy telefon jest gotowy. Mac gra dalej."
        case .waitingForTap: "Dotknij powiadomienia na telefonie. Mac gra dalej."
        case .startingThere: "Uruchamianie na telefonie…"
        case .unresolved: "Nie wiadomo, czy telefon zaczął grać. Mac czeka na odpowiedź. Możesz wznowić tutaj, ale telefon może też grać."
        case .taking: "Przejmowanie z telefonu…"
        case .startingHere: "Uruchamianie na tym Macu…"
        case nil:
            if !sync.isConnected {
                "Telefon jest niedostępny. Otwórz na nim aplikację."
            } else if phonePlays {
                isSameBook ? "Gra na telefonie." : "Na telefonie gra inna książka lub kopia. Otwórz tu tę samą, żeby ją przejąć."
            } else {
                engine.isPlaying ? "Telefon jest połączony." : "Przenieść można książkę, która właśnie gra."
            }
        }
    }

    private func text(_ notice: MacTransfer.Notice) -> String {
        switch notice {
        case .startedThere: "Telefon gra od tego miejsca."
        case .startedHere: "Mac gra od miejsca z telefonu."
        case .pausedForPhone: "Zapauzowano, bo słuchanie przejmuje telefon."
        case .refused(let reason): "\(transferRefusalText(reason)) Mac gra dalej."
        case .noAnswer: "Telefon nie odpowiedział. Mac gra dalej."
        case .disconnected: "Połączenie z telefonem zostało przerwane. Mac gra dalej."
        case .resumed(let reason): "Telefon nie zaczął grać, więc Mac gra dalej.\(reason.map { " " + transferRefusalText($0) } ?? "")"
        case .notStarted(let reason): "Telefon nie zaczął grać. Wznów na Macu, gdy zechcesz.\(reason.map { " " + transferRefusalText($0) } ?? "")"
        case .interrupted: "Telefon przerwał uruchamianie i nie gra. Wznów tam, gdzie chcesz słuchać."
        case .storage: "Mac nie zapisał miejsca, więc nie przeniesiono słuchania. Zwolnij miejsce na dysku i spróbuj ponownie."
        case .failedHere(let reason): "Nie udało się uruchomić dźwięku na Macu.\(reason.map { " " + ownRefusalText($0) } ?? "")"
        case .notReleased(let reason): "Telefon nie zapauzował. \(refusalText(reason))"
        }
    }

    private func transferRefusalText(_ reason: SyncRefusal?) -> String {
        switch reason {
        case .grantExpired: "Polecenie dotarło do telefonu za późno."
        case nil: "Telefon nie przyjął słuchania."
        default: refusalText(reason)
        }
    }

    private func ownRefusalText(_ reason: SyncRefusal) -> String {
        switch reason {
        case .fileUnavailable: "Brakuje pliku tej książki."
        case .noOutput: "Mac nie ma wyjścia audio."
        case .lidClosed: "Pokrywa jest zamknięta."
        case .conflict: "Najpierw wybierz właściwe miejsce poniżej."
        case .busy: "Trwa uzgadnianie miejsca z telefonem. Spróbuj ponownie za chwilę."
        case .grantExpired: "Telefon odpowiedział za późno. Spróbuj ponownie."
        case .grantVoid: "Zmieniło się wyjście audio albo odtwarzanie. Spróbuj ponownie."
        default: "Spróbuj ponownie."
        }
    }
}

/// The same book on both devices: its place on the phone, **Synchronizuj**, conflicts and **Cofnij**.
struct SyncView: View {
    let sync: MacSync
    let engine: PlayerEngine

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            if sync.isConnected, engine.openRecord != nil {
                Text(phonePlace)
                Button("Synchronizuj", action: sync.sync)
                    .disabled(engine.openBook == nil || sync.isSyncing || sync.transfer.progress != nil || sync.questions.contains { $0.book == engine.openBook })
                Text(engine.openBook == nil
                    ? "Sprawdzanie plików książki. Synchronizacja ruszy po zakończeniu."
                    : "Ustawia na telefonie miejsce z tego Maca, bez uruchamiania dźwięku.")
                    .font(.callout).foregroundStyle(.secondary)
            }
            if sync.isSyncing { Text("Ustawianie miejsca na telefonie…") }
            if let notice = sync.notice {
                Text(text(notice)).foregroundStyle([.setOnPhone, .setByPhone].contains(notice) ? .primary : Color.red)
            }
            if let question = sync.questions.first { questionView(question) }
            if let last = engine.openRecord?.history.last {
                HStack {
                    Text("Poprzednie miejsce: \(text(last.place))")
                    Button("Cofnij", action: engine.undo)
                }
            }
        }
        .monospacedDigit()
        .frame(maxWidth: 460, alignment: .leading)
        .fixedSize(horizontal: false, vertical: true)
        .confirmationDialog(
            "Telefon odtwarza tę książkę", isPresented: Binding(get: { sync.needsConfirmation }, set: { _ in })
        ) {
            Button("Zapauzuj i ustaw", action: sync.confirm)
            Button("Anuluj", role: .cancel, action: sync.cancel)
        } message: {
            Text("Zapauzować ją i ustawić miejsce z tego Maca? Obecne miejsce z telefonu trafi do historii.")
        }
    }

    private var phonePlace: String {
        guard let phone = sync.phone else { return "Na telefonie nie otwarto książki." }
        guard phone.book != nil, phone.book == engine.openBook else {
            return "Na telefonie jest inna książka lub inna kopia: \(text(phone.place))"
        }
        return (phone.playing ? "Gra na telefonie: " : "Na telefonie: ") + text(phone.place)
    }

    @ViewBuilder private func questionView(_ question: MacSync.Question) -> some View {
        Text("Które miejsce zachować?").font(.headline)
        Text(question.book != engine.openBook
            ? "Dotyczy innej książki niż otwarta. Drugie miejsce trafi do historii."
            : question.mac.cycle != question.phone.cycle
                ? "Na jednym urządzeniu książka zaczęła się od nowa. Drugie miejsce trafi do historii."
                : "Miejsce w książce zmieniło się na obu urządzeniach. Drugie trafi do historii.")
        HStack {
            Button("Mac · \(text(question.mac.place))") { sync.answer(question.id, with: .mac) }
            Button("Telefon · \(text(question.phone.place))") { sync.answer(question.id, with: .phone) }
        }
        .disabled(question.isAnswered)
        if question.isAnswered { Text("Zapisywanie wyboru na obu urządzeniach…") }
    }

    private func text(_ place: TrackPosition) -> String {
        let seconds = place.offsetMs / 1000
        return "plik \(place.track + 1), " + String(format: "%lld:%02lld:%02lld", seconds / 3600, seconds / 60 % 60, seconds % 60)
    }

    private func text(_ notice: MacSync.Notice) -> String {
        switch notice {
        case .setOnPhone: "Telefon ma teraz miejsce z tego Maca."
        case .setByPhone: "Ustawiono miejsce z telefonu."
        case .pausedForPhone: "Zapauzowano, bo gra telefon."
        case .noAnswer: "Telefon nie potwierdził zmiany. Po ponownym połączeniu urządzenia uzgodnią miejsce."
        case .busy: "Trwa uzgadnianie miejsca z telefonem. Spróbuj ponownie za chwilę."
        case .storage: "Mac nie zapisał zmiany, więc miejsce pozostało bez zmian. Zwolnij miejsce na dysku i spróbuj ponownie."
        case .refused(let reason): refusalText(reason)
        }
    }
}

/// Why the phone refused.
private func refusalText(_ reason: SyncRefusal?) -> String {
    switch reason {
    case .noCopy: "Telefon nie ma tych samych plików tej książki. Otwórz ją najpierw na telefonie."
    case .copyDiffers: "Pliki na telefonie różnią się od plików na Macu, więc miejsca nie można przenieść."
    case .storage: "Telefon nie mógł zapisać zmiany. Sprawdź wolne miejsce."
    case .active: "Telefon odtwarza tę książkę."
    case .stale: "Miejsce na telefonie właśnie się zmieniło. Spróbuj ponownie."
    case .conflict: "Najpierw wybierz właściwe miejsce poniżej."
    case .grantExpired: "Minęła minuta na potwierdzenie. Spróbuj ponownie."
    case .grantVoid: "Na telefonie zmieniło się odtwarzanie. Spróbuj ponownie."
    case .checking: "Telefon jeszcze sprawdza pliki otwartej książki. Spróbuj ponownie za chwilę."
    case .fileUnavailable: "Na telefonie otwarta jest inna książka albo brakuje pliku. Otwórz tam tę samą książkę i spróbuj ponownie."
    case .noOutput: "Telefon nie ma wyjścia audio."
    case .audioBusy: "Na telefonie trwa rozmowa."
    case .lidClosed: "Pokrywa drugiego urządzenia jest zamknięta."
    case .notPlaying: "Telefon już nie gra."
    case .busy: "Trwa inna operacja z telefonem. Spróbuj ponownie za chwilę."
    case .tapExpired: "Nikt nie dotknął powiadomienia na telefonie przez minutę."
    case nil: "Telefon odrzucił zmianę."
    }
}
