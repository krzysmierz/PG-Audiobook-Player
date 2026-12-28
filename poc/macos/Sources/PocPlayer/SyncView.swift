import Domain
import Link
import Media
import SwiftUI

/// The same book on both devices: its place on the phone, **Synchronizuj**, conflicts and **Cofnij**.
struct SyncView: View {
    let sync: MacSync
    let engine: PlayerEngine

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            if sync.isConnected, engine.openRecord != nil {
                Text(phonePlace)
                Button("Synchronizuj", action: sync.sync)
                    .disabled(engine.openBook == nil || sync.isSyncing || sync.questions.contains { $0.book == engine.openBook })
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
        case .refused(let reason):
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
            case nil: "Telefon odrzucił zmianę."
            }
        }
    }
}
