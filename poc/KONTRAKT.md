# Kontrakt komunikacji i model zagrożeń

**POC-03–POC-05 · G2, G3 · wersja 1, do akceptacji.** Opisuje bezpośrednie połączenie telefonu z Makiem. Wymagania i decyzje określa [README](../README.md), pojęcia [słownik](../GLOSSARY.md), a pomiary [raport PoC](RAPORT.md). Kod protokołu powstaje dopiero po akceptacji tego dokumentu. Żadnej z opisanych reguł nie sprawdzono jeszcze na urządzeniach.

## Do akceptacji

Użytkownik rozstrzygnął D-03, D-05 i D-08 w [rejestrze decyzji](../README.md#rozstrzygnięte-rozbieżności). Poniższe reguły uzupełniają luki, których README ani te decyzje nie obejmują.

| Nr | Reguła | Dlaczego |
| --- | --- | --- |
| K-1 | Mac pauzuje na rzecz telefonu dopiero, gdy telefon potwierdzi rosnącą pozycję. | Inaczej oba urządzenia mogłyby ucichnąć. |
| K-2 | Po nieudanym przeniesieniu źródło wznawia samo tylko w ciągu 30 s od pauzy. Później pokazuje wynik i czeka. | Potwierdzenie może przyjść po godzinach. Dźwięk nie powinien wtedy ruszyć sam. |
| K-3 | Zwykłe naciśnięcie odtwarzania, gdy gra drugie urządzenie, pauzuje tamto. Ta sama książka przechodzi przez `TAKE`, inna przez `CLAIM`. Bez odpowiedzi w 2 s albo po odmowie odtwarzanie rusza lokalnie, od własnego miejsca. | Jedna aktywna sesja, ale sieć nie blokuje lokalnego słuchania. Gdy telefon nadal gra i wróci połączenie, Mac zapauzuje zgodnie z D-08. |
| K-4 | Prędkość książki ma osobną rewizję. Po niezależnych zmianach obowiązuje prędkość z telefonu. | Różnica samej prędkości nie uzasadnia pytania ani konfliktu pozycji. |
| K-5 | Kod ręczny ma 12 znaków i nie wymaga porównywania kodów na ekranach. | Zob. [parowanie](#parowanie). |

## Połączenie i tożsamość

- Mac nasłuchuje, telefon się łączy. TLS 1.3 z certyfikatami obu stron, bez 0-RTT, w nim WebSocket z komunikatami JSON do 1 MB.
- Każde urządzenie tworzy własną parę kluczy P-256. Tożsamością jest SHA-256 klucza publicznego. Po sparowaniu liczy się wyłącznie zgodność z zapamiętanym kluczem, a nie nazwa, adres ani data certyfikatu.
- Mac odrzuca nieznany klucz podczas zestawiania połączenia. Wyjątkiem jest czas ważności kodu parowania. Nieznany klucz może wtedy wysłać tylko `PAIR_REQUEST`.
- Mac przyjmuje połączenia tylko z własnej podsieci, bez interfejsów VPN i bez otwierania portów na routerze. Dotyczy to też publicznych adresów IPv6.
- Telefon próbuje kolejno ostatniego adresu, wykrywania Bonjour i adresu wpisanego ręcznie. Ogłoszenie Bonjour zawiera losową nazwę, bez nazwy użytkownika i komputera.
- `HELLO` podaje wersję protokołu. Przy niezgodności synchronizacja się zatrzymuje, a aplikacja wskazuje urządzenie do aktualizacji. Lokalne słuchanie działa.
- Otwarte połączenie TCP nie dowodzi, że druga strona działa. Dowodem jest odpowiedź na komunikat. Stałego odpytywania nie ma.
- Po przeniesieniu na Maca telefon utrzymuje połączenie do końca sesji (D-11). Poza sesją i otwartą aplikacją Mac pokazuje telefon jako niedostępny.

### Parowanie

Kod to sekret `S` z 60 losowych bitów, zapisany jako 12 znaków w grupach po cztery. QR zawiera `S`, skrót klucza Maca, jego adresy, port i wersję protokołu. Telefon odrzuca Maca z innym kluczem niż w QR. Przy kodzie ręcznym telefon znajduje Maca przez Bonjour albo po wpisanym adresie. Dalszy przebieg jest wspólny.

1. Mac pokazuje kod ważny 2 min według zegara, który biegnie też w uśpieniu. Nowy kod unieważnia poprzedni. **Dodaj telefon** jest dostępne tylko bez aktywnej pary.
2. Użytkownik potwierdza na telefonie. Telefon wysyła `PAIR_REQUEST` z `HMAC-SHA256(S, "pg-pair-1|phone|" + klucz Maca + klucz telefonu)`. Klucze w obliczeniu pochodzą z bieżącego połączenia TLS.
3. Mac porównuje wynik w stałym czasie, trwale oznacza kod jako użyty i zapisuje parę jako tymczasową. Odpowiada `PAIR_ACCEPT` z takim samym obliczeniem dla roli `mac`.
4. Telefon czeka na odpowiedź najwyżej 10 s. Zapamiętuje klucz Maca dopiero po sprawdzeniu odpowiedzi i wysyła `PAIR_DONE`. Mac utrwala parę po `PAIR_DONE` albo po pierwszym poprawnym `HELLO`. Bez nich usuwa ją po wygaśnięciu kodu.

Ponowienie z tym samym kluczem telefonu przed `PAIR_DONE` zwraca poprzednią odpowiedź. Każde inne użycie kodu Mac odrzuca. Błędny kod zamyka połączenie, ale nie unieważnia właściwego, żeby obce urządzenie nie mogło zablokować parowania.

**Dlaczego bez porównywania kodów.** Pośrednik ma inne klucze, więc bez `S` nie obliczy poprawnej odpowiedzi. Musiałby odgadnąć 60 bitów w 10 s. Krótszy kod wymagałby dodatkowego porównania na obu ekranach.

### Odłączenie

**Odłącz urządzenie** od razu usuwa zapamiętany klucz drugiej strony i własną parę kluczy. Działa też bez połączenia. Dostępna druga strona dostaje `UNPAIR`. Telefon odłączony na Macu przy następnej próbie pokaże „Mac nie rozpoznaje tego telefonu. Sparuj ponownie”. Mac odłączony na telefonie pokaże tylko niedostępność, dopóki użytkownik nie odłączy telefonu także na nim. Dane wspólne pozostają.

## Stan i rewizje

Każda trwała zmiana pozycji lub cyklu wydania ma rewizję z dwoma licznikami, po jednym na urządzenie. Urządzenie zwiększa tylko własny. Licznik drugiego urządzenia wskazuje jego ostatnią znaną zmianę, czyli rewizję bazową wymaganą w README. Zegary nie biorą udziału w porównaniu.

Licznik należy do instalacji, a nie do telefonu lub Maca jako takiego. Nowa instalacja, wymiana urządzenia i odtworzenie kopii dostają nowy identyfikator z licznikiem od zera. Brak identyfikatora w rewizji oznacza zero. Poniżej zapis (telefon, Mac) dotyczy bieżącej pary.

| Porównanie | Wynik |
| --- | --- |
| Równe | Nic do zrobienia |
| Jedna rewizja ma wszystkie liczniki większe lub równe | Zmiana jednostronna. Przyjąć ją, także gdy jest celowym cofnięciem lub nowym cyklem. Zastąpione miejsce zapisać w historii, gdy różnica jest istotna. |
| Każda ma jakiś licznik większy | Zmiany niezależne. Zastosować [reguły konfliktu](#konflikty). |

`STATE` zawiera wydanie, cykl, rewizję, skrót SHA-256 i numer ścieżki, czas w pliku, czas globalny (gdy znany), najdalszy postęp, prędkość z jej rewizją oraz informację, czy urządzenie gra. Nie zawiera nazw plików ani ścieżek dostępu.

- Miejsce wyznacza ścieżka i czas w pliku. Odbiorca sam wylicza czas globalny. Różnica powyżej 100 ms trafia do diagnostyki.
- Najdalszy postęp porównuje się według numeru ścieżki, a potem czasu w pliku. Nie wymaga to znanych długości.
- Wysyłka co 15 s podczas słuchania oraz natychmiast po pauzie, przewinięciu i zmianie rozdziału. `STATE_ACK` oznacza trwały zapis u odbiorcy.

### Zgodność kopii (D-03)

| Kopie | Zachowanie |
| --- | --- |
| Te same skróty w tej samej kolejności | Pozycja przenosi się automatycznie. |
| Brakuje części plików lub ich długości, ale wskazana ścieżka jest identyczna, a jej dopasowanie pewne | Przenosi się tylko bieżące miejsce w tej ścieżce. Najdalszego postępu nie porównywać, a po niezależnych zmianach zapytać użytkownika. |
| Inny skrót, czas, podział, kolejność lub transkodowanie, także po ręcznym powiązaniu | Pozycja się nie przenosi. Aplikacja pokazuje miejsce z drugiego urządzenia jako informację, a użytkownik przewija ręcznie. **Synchronizuj** i przeniesienie zwracają `COPY_DIFFERS`. |

### Konflikty

**O wyniku decyduje tylko Mac**, także gdy telefon gra. Dzięki temu oba urządzenia nie policzą różnych wyników z różnych chwil. Reguły sprawdza się w podanej kolejności.

| Sytuacja po połączeniu | Zachowanie |
| --- | --- |
| 1. Oba urządzenia grają, dowolne książki (D-08) | Telefon gra dalej. Mac pauzuje, zapisuje pozycję i pokazuje „Gra na telefonie · Przejmij”. Obowiązuje K-1. Potem sprawdzić kolejne wiersze. |
| 2. Różne cykle po niezależnych zmianach (D-08) | Pytanie do użytkownika. Każdy cykl zachowuje własny postęp i historię. |
| 3. Równy najdalszy postęp, różne bieżące miejsca (D-08) | Pytanie do użytkownika. |
| 4. Gra jedno urządzenie, różny najdalszy postęp | Bieżące miejsce grającego pozostaje. Drugie trafia do historii. Najdalszy postęp to większy z dwóch. |
| 5. Oba zatrzymane, różny najdalszy postęp | Wygrywa stan z dalszym postępem. Drugie miejsce trafia do historii z akcją **Cofnij**. |
| 6. Równy najdalszy postęp i to samo miejsce | Połączyć rewizje bez pytania. |

**Wynik automatyczny.** Mac bierze większą wartość każdego licznika, zwiększa własny, zapisuje i wysyła `RESOLVED` z rewizją telefonu, na której się oparł. Telefon stosuje go tylko wtedy, gdy nadal ma tę rewizję. W innym razie odsyła bieżący `STATE`, a Mac liczy od nowa.

**Pytanie.** Mac nadaje konfliktowi trwałe ID, jedno na wydanie, i wysyła `CONFLICT` z oboma stanami. Pytanie pokazują oba urządzenia.

- Do odpowiedzi żadne dane się nie zmieniają, a reguły automatyczne dla tego wydania są wstrzymane. Każde urządzenie może słuchać od swojego miejsca, co nie zamyka pytania. Przeniesienie i **Synchronizuj** najpierw je pokazują.
- Odpowiedź `RESOLVE` wymaga połączenia i wybiera telefon albo Maca. Obowiązuje aktualne miejsce wybranego urządzenia. Jeśli gra niewybrane, pauzuje.
- Pierwsza odpowiedź przyjęta przez Maca zamyka konflikt. Kolejna dostaje zapisany wynik.
- Telefon stosuje wybór do swojego bieżącego stanu, także gdy słuchał dalej. Łączy liczniki, zwiększa własny i odsyła `STATE`, który dla Maca jest zmianą jednostronną.
- Niewybrane miejsce trafia do historii. Telefon, który nie dostał wyniku, pyta o niego po połączeniu na podstawie ID.

## Synchronizuj

1. `SYNC_SET` zawiera ID, stan nadawcy i rewizję odbiorcy, którą nadawca zna.
2. Odbiorca sprawdza kopię i nierozstrzygnięty konflikt. Gdy gra tę samą książkę, odpowiada `ACTIVE` z jednorazową zgodą ważną 60 s. Inna grająca książka nie przeszkadza.
3. Nadawca prosi o potwierdzenie i wysyła nowe polecenie ze zgodą. Odbiorca wtedy pauzuje i ustawia miejsce bez porównywania rewizji, bo zmieniała się podczas słuchania. Pauza, przewinięcie lub zmiana książki u odbiorcy unieważnia zgodę.
4. Bez zgody rewizja inna niż podana daje `STALE`, więc opóźnione polecenie nie nadpisze nowszego miejsca. Nadawca odświeża stan i ponawia.
5. Odbiorca przenosi poprzednie miejsce do historii, łączy liczniki, zwiększa własny i zapisuje. Dopiero wtedy odpowiada `SYNC_APPLIED`. Najdalszy postęp w cyklu nie maleje. Dźwięk się nie uruchamia. Powtórzone ID zwraca poprzedni wynik.

Bez połączenia akcja jest niedostępna i nie trafia do kolejki. Trwały postęp uzgodni się po połączeniu.

## Przenieś odtwarzanie

Źródłem jest urządzenie, które gra. Odbiorca może zainicjować przejęcie komunikatem `TAKE`, po którym przebieg jest taki sam. Jedno ID obowiązuje przez całe przeniesienie. Drugie w tym samym czasie dostaje `BUSY`. Gdy odbiorca zrezygnuje z `TAKE` po 2 s (K-3), trwale anuluje jego ID i odrzuca późniejsze `PREPARE` oraz `START`.

| Krok | Źródło | Odbiorca |
| --- | --- | --- |
| 1. `PREPARE` | Gra | Sprawdza kopię, zapis, wyjście audio i pokrywę (D-14). Budzi się i przygotowuje odtwarzacz. |
| 2a. `WAITING` | Gra | Czeka na dotknięcie powiadomienia, najwyżej 60 s (D-09). |
| 2b. `READY` | Gra | Wydaje jednorazową zgodę na start, ważną 10 s według własnego zegara, który biegnie też w uśpieniu. Zgoda istnieje tylko w pamięci, więc restart ją unieważnia. Unieważnia ją też utrata wyjścia audio, zamknięcie pokrywy, rozmowa, uśpienie i działanie użytkownika u odbiorcy. |
| 3. Pauza | Pauzuje i trwale zapisuje miejsce oraz ID. Przy błędzie zapisu wysyła `CANCEL` i gra dalej. | Czeka |
| 4. `START` | W pauzie, wysyła zgodę, miejsce, prędkość i rewizję | Przenosi swoje poprzednie miejsce do historii. Trwale zapisuje ID i nowy stan z połączonymi licznikami i zwiększonym własnym. Tuż przed dźwiękiem ponownie sprawdza termin, wyjście, pokrywę i priorytet audio. Uruchamia odtwarzanie bez cofnięcia. |
| 5. `STARTED` | Kończy przeniesienie | Wysyła z nową rewizją dopiero po potwierdzeniu rosnącej pozycji. Brak ruchu przez 3 s oznacza zatrzymanie i `FAILED`. |

**Wybudź i przenieś.** Telefon od razu wysyła pakiet wybudzający na bieżące adresy z ostatniego `HELLO` i gra dalej. `PREPARE` wysyła po połączeniu. Bez połączenia w 30 s zgłasza niedostępność.

### Brak odpowiedzi

Po wysłaniu `START` źródło pozostaje w pauzie. Po 5 s bez wyniku, a także po każdym ponownym połączeniu, wysyła `CANCEL` z tym samym ID.

| Stan u odbiorcy | Odpowiedź |
| --- | --- |
| ID nieznane lub `START` jeszcze nie dotarł | Trwale zapisuje anulowanie i odpowiada `CANCELLED`. Każdy późniejszy `START` z tym ID odrzuca. |
| Trwa uruchamianie | Czeka na wynik, najwyżej 3 s, i odpowiada `STARTED` albo `FAILED`. |
| Odtwarzanie ruszyło, także gdy potem je zatrzymano | `STARTED` z aktualnym stanem |
| Proces zakończył się między zapisem ID a potwierdzeniem dźwięku | Po restarcie zapisuje i odpowiada `FAILED`. Aplikacja nie wznawia dźwięku sama. |

- Powtórzony `START` zwraca zapisany wynik. Zachowuje ID i pierwotny termin.
- Źródło wznawia samo tylko po `REFUSED`, `CANCELLED` lub `FAILED`, gdy użytkownik w tym czasie niczego nie zrobił i wynik przyszedł w terminie K-2.
- Użytkownik może wznowić źródło ręcznie, zanim wynik jest znany. Aplikacja ostrzega, że drugie urządzenie może grać. Po połączeniu działa reguła D-08 dla dwóch grających urządzeń.
- Po połączeniu nierozstrzygnięte przeniesienia wyjaśnia się przed wymianą pozycji.
- Wyniki przeniesień i **Synchronizuj** przechowywać 7 dni, tak jak logi. Zgoda ważna 10 s nie pozwala wykonać starszego polecenia.

## Komunikaty

Koperta zawiera `v`, `type`, `id`, `re` (ID komunikatu, na który odpowiada) i `body`. Tożsamość nadawcy pochodzi z TLS, nigdy z treści. Nieznany typ daje `ERROR`, a niepoprawna struktura zamyka połączenie.

| Grupa | Komunikaty |
| --- | --- |
| Parowanie | `PAIR_REQUEST`, `PAIR_ACCEPT`, `PAIR_DONE`, `UNPAIR` |
| Połączenie | `HELLO`, `ERROR` |
| Stan | `STATE`, `STATE_ACK`, `CONFLICT`, `RESOLVE`, `RESOLVED` |
| Sesja (K-3) | `CLAIM`, `RELEASED` po pauzie i zapisie. Przy jednoczesnych `CLAIM` pierwszeństwo ma telefon. |
| Synchronizuj | `SYNC_SET`, `SYNC_APPLIED`, `REFUSED` |
| Przeniesienie | `TAKE`, `PREPARE`, `WAITING`, `READY`, `START`, `STARTED`, `FAILED`, `CANCEL`, `CANCELLED`, `REFUSED` |

**Przyczyny `REFUSED`**, każda z własnym polskim tekstem: `NO_COPY`, `COPY_DIFFERS`, `FILE_UNAVAILABLE`, `STORAGE`, `NO_OUTPUT`, `LID_CLOSED`, `ACTIVE`, `STALE`, `CONFLICT`, `BUSY`, `GRANT_EXPIRED`, `GRANT_VOID`, `TAP_EXPIRED`.

Wymiana katalogu, okładek, historii, rozdziałów, ustawień i usunięć należy do MVP-04 i dostanie osobny opis w etapie 2.

## Model zagrożeń

**Chronione są** postęp i historia, tytuły i okładki, klucze urządzeń oraz kontrola nad dźwiękiem. Pliki audio i ich lokalizacje nie opuszczają urządzenia.

| Zagrożenie | Ochrona | Pozostałe ryzyko |
| --- | --- | --- |
| Podsłuch w obcej sieci | TLS 1.3 | Widać, że dwa urządzenia się łączą, kiedy i ile danych wymieniają. |
| Podszycie się lub pośrednik po poprawnym sparowaniu | Zapamiętane klucze obu stron | Brak znanego poza kradzieżą klucza |
| Pośrednik podczas parowania | Skrót klucza Maca w QR, `HMAC` z sekretu obejmuje klucze z połączenia | Znikome, dopóki kod nie jest znany pośrednikowi |
| Ktoś fotografuje kod QR i paruje się pierwszy | 2 min ważności, jedno użycie, Mac pokazuje nazwę sparowanego telefonu | Obcy telefon ma dostęp do odłączenia. Przy QR Twój telefon dostanie odmowę, co ujawnia problem. Przy kodzie ręcznym ktoś, kto zna kod i kontroluje sieć, może w ciągu 2 min podszyć się pod obie strony. |
| Zgadywanie kodu lub obca aplikacja w LAN | Nieznany klucz może tylko poprosić o parowanie, a błędna próba zamyka połączenie | Zalewanie połączeniami może utrudnić synchronizację. Lokalne słuchanie działa. |
| Powtórzenie starego polecenia | TLS, rewizje, jednorazowe zgody i zapisane ID | Brak znanego |
| Zgubiony telefon | **Odłącz urządzenie** na Macu, blokada ekranu | Do odłączenia telefon ma dostęp. Dane już na nim zapisane pozostają. |
| Błędny lub złośliwy komunikat od sparowanego urządzenia | Limit rozmiaru, sprawdzanie zakresów, historia z **Cofnij** | Przejęte urządzenie może zmieniać postęp. |
| Dostęp do kluczy na urządzeniu | Android Keystore i Pęk kluczy, wyłączenie kluczy z kopii i eksportu | Przejęty system lub konto użytkownika nie są objęte ochroną. |
| Obcy pakiet wybudzający | Brak, to cecha systemu i sieci | Mac może się obudzić. Dźwięk wymaga sparowanego urządzenia. |

**Zmiana wobec wywiadu.** TLS zastępuje odłożenie szyfrowania z Q107 i Q121. Nie wymaga konta, Internetu ani dodatkowych kroków.

## Próby w krokach 1.6–1.8

| Krok | Najpierw sprawdzić | Próby negatywne |
| --- | --- | --- |
| 1.6 · POC-03 | Certyfikat i klucz P-256 na Macu bez płatnego konta, także na macOS 14. TLS 1.3 z kluczem z Android Keystore przy zablokowanym ekranie. Zachowanie Pęku kluczy i filtra sieciowego po przebudowie aplikacji (D-12). | Kod wygasły, użyty i błędny, zerwanie przed `PAIR_DONE`, pośrednik z własnym certyfikatem, QR z innym kluczem Maca, obca aplikacja, połączenie spoza podsieci, odłączenie przy niedostępnej drugiej stronie |
| 1.7 · POC-04 | Wspólne przypadki JSON dla rewizji i konfliktów przed kodem w Kotlinie i Swifcie | Utracony `STATE_ACK`, cofnięcie offline, zmiany po obu stronach, remis, dwa cykle, dwie odpowiedzi naraz, słuchanie przy otwartym pytaniu, zgubiony `RESOLVED`, nowa instalacja i odtworzona kopia, aktywny odbiorca, różne kopie, opóźnione `SYNC_SET`, błąd zapisu |
| 1.8 · POC-05 | Wspólne przypadki JSON dla stanów przeniesienia, następnie czas przerwy w dźwięku | Utrata, opóźnienie i powtórzenie każdego komunikatu, w obu kierunkach. Restart procesu w każdym kroku, uśpienie i odłączenie słuchawek po `READY`, późne `PREPARE` po rezygnacji z `TAKE`, `CANCEL` przed `START`, późne dotknięcie powiadomienia, zamknięta pokrywa. |

Gdy TLS z zapamiętanym kluczem okaże się niewykonalny na urządzeniu docelowym, D-05 wraca do użytkownika. Nie zastępować go połączeniem bez szyfrowania.
