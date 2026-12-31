# Kontrakt komunikacji i model zagrożeń

**POC-03–POC-05 · G2, G3 · wersja 1, przyjęta 27 grudnia 2026.** Opisuje bezpośrednie połączenie telefonu z Makiem. Wymagania i decyzje określa [README](../README.md), pojęcia [słownik](../GLOSSARY.md), a pomiary [raport PoC](RAPORT.md). Parowanie i odłączenie sprawdzono między Pixelem 9 i MacBookiem Pro ([krok 1.6](RAPORT.md#krok-16--parowanie-i-tls--wykonany-na-pixelu-9-i-macbooku)), a stan, konflikty i **Synchronizuj** w [kroku 1.7](RAPORT.md#krok-17--stan-konflikty-i-synchronizuj--wykonany-na-pixelu-9-i-macbooku). K-3 i przenoszenie odtwarzania sprawdzono w testach i z prawdziwą aplikacją Maca ([krok 1.8](RAPORT.md#krok-18--przeniesienie-odtwarzania--kod-gotowy-próby-na-pixelu-9-czekają)), a pierwsze przeniesienia na Pixelu 9 [z Makiem Pro](RAPORT.md#pixel-9-i-mac-pro).

## Przyjęte reguły

Użytkownik rozstrzygnął D-03, D-05 i D-08 w [rejestrze decyzji](../README.md#rozstrzygnięte-rozbieżności). Poniższe reguły uzupełniają luki, których README ani te decyzje nie obejmują. Użytkownik przyjął wszystkie 27 grudnia 2026.

| Nr | Reguła | Dlaczego |
| --- | --- | --- |
| K-1 | Mac pauzuje na rzecz telefonu dopiero, gdy telefon potwierdzi rosnącą pozycję. | Inaczej oba urządzenia mogłyby ucichnąć. |
| K-2 | Po nieudanym przeniesieniu źródło wznawia samo tylko w ciągu 30 s od pauzy. Później pokazuje wynik i czeka. | Potwierdzenie może przyjść po godzinach. Dźwięk nie powinien wtedy ruszyć sam. |
| K-3 | Zwykłe naciśnięcie odtwarzania, gdy gra drugie urządzenie, pauzuje tamto. Ta sama książka przechodzi przez `TAKE`, inna przez `CLAIM`. Po odmowie `TAKE` lub `PREPARE`, na przykład z powodu innej kopii, urządzenie, które może odtwarzać, wysyła `CLAIM`. Po odmowie `CLAIM` nie rusza i pokazuje przyczynę. Po `RELEASED`, po `NOT_PLAYING` albo bez odpowiedzi w 2 s rusza lokalnie, od własnego miejsca. | Jedna aktywna sesja bez dwóch dźwięków po odmowie, ale brak sieci nie blokuje lokalnego słuchania. Gdy telefon nadal gra i wróci połączenie, Mac zapauzuje zgodnie z D-08. |
| K-4 | Prędkość książki ma osobną rewizję. Po niezależnych zmianach obowiązuje prędkość z telefonu. | Różnica samej prędkości nie uzasadnia pytania ani konfliktu pozycji. |
| K-5 | Kod ręczny ma 12 znaków i nie wymaga porównywania kodów na ekranach. | Zob. [parowanie](#parowanie). |
| K-6 | Po niezależnych zmianach w tym samym cyklu, gdy gra jedno urządzenie, jego bieżące miejsce zostaje, nawet jeśli drugie ma dalszy postęp. Drugie miejsce trafia do historii, a najdalszy postęp to większy z dwóch. Dotyczy to także przewinięcia na drugim urządzeniu w trakcie słuchania. | D-08 i README rozstrzygają tylko dwa zatrzymane albo dwa grające urządzenia. |

## Połączenie i tożsamość

- Mac nasłuchuje, telefon się łączy. TLS 1.3 z certyfikatami obu stron, bez 0-RTT, w nim WebSocket z komunikatami JSON do 1 MB.
- Każde urządzenie tworzy własną parę kluczy P-256. Klucz publiczny zapisuje się wszędzie jako SubjectPublicKeyInfo w DER. Tożsamością jest jego SHA-256. Liczy się tylko klucz pierwszego certyfikatu w łańcuchu, bo TLS dowodzi posiadania wyłącznie jego. Po sparowaniu liczy się wyłącznie zgodność z zapamiętanym kluczem, a nie nazwa, adres ani data certyfikatu.
- Mac odrzuca nieznany klucz podczas zestawiania połączenia. Wyjątkiem jest czas ważności kodu parowania. Nieznany klucz może wtedy wysłać tylko `PAIR_REQUEST`.
- Mac przyjmuje połączenia tylko z własnej podsieci, bez interfejsów VPN i bez otwierania portów na routerze. Dotyczy to też publicznych adresów IPv6.
- Telefon próbuje kolejno ostatniego adresu, wykrywania Bonjour i adresu wpisanego ręcznie. Ogłoszenie Bonjour zawiera losową nazwę, bez nazwy użytkownika i komputera.
- `HELLO` podaje wersję protokołu i nazwę urządzenia, a od Maca także bieżący adres sprzętowy interfejsu i adres w sieci, potrzebne do wybudzenia. Przy niezgodności synchronizacja się zatrzymuje, a aplikacja wskazuje urządzenie do aktualizacji. Lokalne słuchanie działa.
- Otwarte połączenie TCP nie dowodzi, że druga strona działa. Dowodem jest odpowiedź na komunikat. Stałego odpytywania nie ma.
- Po przeniesieniu na Maca telefon utrzymuje połączenie do końca sesji (D-11). Poza sesją i otwartą aplikacją Mac pokazuje telefon jako niedostępny.

### Parowanie

Kod to sekret `S` z 60 losowych bitów, zapisany jako 12 znaków w grupach po cztery. `S` w obliczeniach to 12 znaków kodu w ASCII, bez myślników. QR zawiera `S`, skrót klucza Maca, jego adresy IPv4, port i wersję protokołu, w postaci z [`pairing.json`](shared-cases/pairing.json). Telefon odrzuca Maca z innym kluczem niż w QR. Przy kodzie ręcznym telefon znajduje Maca przez Bonjour albo po wpisanym adresie. Dalszy przebieg jest wspólny.

1. Mac pokazuje kod ważny 2 min według zegara, który biegnie też w uśpieniu. Nowy kod unieważnia poprzedni. **Dodaj telefon** jest dostępne tylko bez aktywnej pary.
2. Użytkownik potwierdza na telefonie. Telefon wysyła `PAIR_REQUEST` z `HMAC-SHA256(S, "pg-pair-1|phone|" + klucz Maca + klucz telefonu)`. Klucze w obliczeniu pochodzą z bieżącego połączenia TLS.
3. Mac porównuje wynik w stałym czasie, trwale oznacza kod jako użyty i zapisuje parę jako tymczasową. Odpowiada `PAIR_ACCEPT` z takim samym obliczeniem dla roli `mac`.
4. Telefon czeka na odpowiedź najwyżej 10 s. Zapamiętuje klucz Maca dopiero po sprawdzeniu odpowiedzi i wysyła `PAIR_DONE`. Mac utrwala parę po `PAIR_DONE` albo po pierwszym poprawnym `HELLO`. Klucz pary tymczasowej może wysłać oba komunikaty. Bez nich Mac usuwa parę 2 min po `PAIR_ACCEPT` albo przy nowym kodzie. Telefon pokazuje sukces dopiero po odpowiedzi na `HELLO`.

Ponowienie z tym samym kluczem telefonu przed `PAIR_DONE` zwraca poprzednią odpowiedź, także po restarcie Maca. Każde inne użycie kodu Mac odrzuca. Błędny kod zamyka połączenie, ale nie unieważnia właściwego, żeby obce urządzenie nie mogło zablokować parowania.

**Dlaczego bez porównywania kodów.** Pośrednik ma inne klucze, więc bez `S` nie obliczy poprawnej odpowiedzi. Musiałby odgadnąć 60 bitów w 10 s. Krótszy kod wymagałby dodatkowego porównania na obu ekranach.

### Odłączenie

**Odłącz urządzenie** od razu usuwa zapamiętany klucz drugiej strony, zamyka otwarte połączenie i unieważnia zgody oraz oczekujące polecenia. Działa też bez połączenia. Dostępna druga strona dostaje wcześniej `UNPAIR` i robi to samo. Własny klucz zostaje, żeby Mac mógł wiarygodnie odrzucić odłączony telefon. Otwarte pytania i nierozstrzygnięte przeniesienia tej pary kończą się bez zmiany pozycji. Telefon odłączony na Macu przy następnej próbie pokaże „Mac nie rozpoznaje tego telefonu. Sparuj ponownie”. Mac odłączony na telefonie pokaże tylko niedostępność, dopóki użytkownik nie odłączy telefonu także na nim. Dane wspólne pozostają.

## Stan i rewizje

Każda trwała zmiana pozycji lub cyklu wydania ma rewizję, czyli zbiór liczników z identyfikatorami instalacji. Urządzenie zwiększa tylko własny. Licznik drugiego urządzenia wskazuje jego ostatnią znaną zmianę, czyli rewizję bazową wymaganą w README. Zegary nie biorą udziału w porównaniu.

Licznik należy do instalacji, a nie do telefonu lub Maca jako takiego. Nowa instalacja, wymiana urządzenia i odtworzenie kopii dostają nowy identyfikator z licznikiem od zera. Liczniki poprzednich instalacji pozostają w rewizji. Brak identyfikatora oznacza zero.

| Porównanie | Wynik |
| --- | --- |
| Równe | Nic do zrobienia |
| Jedna rewizja ma wszystkie liczniki większe lub równe | Zmiana jednostronna. Przyjąć ją, także gdy jest celowym cofnięciem lub nowym cyklem. Zastąpione miejsce zapisać w historii, gdy różnica jest istotna. Urządzenie, które gra tę książkę, najpierw zapisuje własne miejsce z nową rewizją. Cudza zmiana podlega wtedy regułom konfliktu i nie przestawia odtwarzacza. |
| Każda ma jakiś licznik większy | Zmiany niezależne. Zastosować [reguły konfliktu](#konflikty). |

`STATE` zawiera wydanie, odcisk kopii, cykl, rewizję, skrót SHA-256 i numer ścieżki, czas w pliku, czas globalny (gdy znany), najdalszy postęp, punkt przerwania, czas od pauzy, prędkość z jej rewizją oraz informację, czy urządzenie gra. Odcisk kopii to skrót uporządkowanej listy skrótów wszystkich jej ścieżek. Nie ma go, dopóki brakuje choć jednego skrótu. Nie zawiera nazw plików ani ścieżek dostępu.

**Ustalenia z kroku 1.7:**

- PoC nie ma biblioteki, więc wydanie oznacza odcisk kopii: SHA-256 skrótów plików zapisanych szesnastkowo i rozdzielonych znakiem nowego wiersza. Pole `open` wskazuje książkę otwartą w odtwarzaczu. Po połączeniu urządzenia wymieniają stany wszystkich znanych książek, także zmienionych bez połączenia i już zamkniętych.
- Pierwszy cykl ma na każdym urządzeniu ten sam identyfikator. Inaczej osobne rozpoczęcie książki na telefonie i Macu zawsze wymagałoby pytania. Kolejne cykle mają losowe identyfikatory.
- Dopóki urządzenie rozpoznaje pliki otwartej książki, nie wie, czy gra właśnie tę, której dotyczy komunikat. Słucha się wtedy normalnie, ale stany z drugiego urządzenia czekają, wyniku konfliktu telefon nie przyjmuje, a na `SYNC_SET` odpowiedzią jest `CHECKING`. Po rozpoznaniu urządzenie wysyła stany wszystkich książek i rozpatruje te, które czekały. Gdy brakuje pliku, trwa to do jego powrotu albo do otwarcia innej książki.
- Ponownie otwarta książka wraca do zapisanego miejsca i prędkości, chyba że przed rozpoznaniem użytkownik przewinął ją, słuchał od początku co najmniej minutę albo zmienił prędkość. Otwarcie kolejnej książki nie usuwa tych zmian, ale zamknięcie aplikacji przed rozpoznaniem poprzedniej już tak.
- Różnica do 100 ms w tym samym pliku nie jest zmianą, bo koniec pliku bywa podawany o ułamek milisekundy wcześniej.
- Prędkość jest całkowitym procentem, na przykład 125.
- Różnicę w jednym cyklu od 60 s uznaje się za istotną dla historii. Przegrane miejsce po konflikcie trafia tam zawsze, także początek nowego cyklu. Pomija się tylko nietknięty początek pierwszego.
- `STATE_ACK` podaje książkę i przyjętą rewizję, a powstaje tylko wtedy, gdy zapis zawiera już wszystko z tego stanu. Na starszy albo niezależny `STATE`, także z niezależną prędkością, urządzenie odpowiada własnym. Mac nie potwierdza, dopóki trwa konflikt.
- Przywróconą starszą kopię danych rozpoznaje znacznik zapisywany przy każdym uruchomieniu w stanie i w osobnym pliku. Niezgodność nadaje nowy identyfikator instalacji. Kopii przywróconej w trakcie działania aplikacji znacznik nie wykryje.

- Miejsce wyznacza ścieżka i czas w pliku. Odbiorca sam wylicza czas globalny. Różnica powyżej 100 ms trafia do diagnostyki.
- Najdalszy postęp porównuje się według numeru ścieżki, a potem czasu w pliku. Przy zgodnych kopiach nie wymaga to znanych długości.
- Wysyłka co 15 s podczas słuchania oraz natychmiast po połączeniu, starcie, pauzie, przewinięciu, zmianie cyklu, rozdziału i prędkości. `STATE_ACK` oznacza trwały zapis u odbiorcy.
- `SYNC_APPLIED` i przyjęty `RESOLVED` to wynik wspólnej operacji, a nie cudza zmiana. Urządzenie, które gra, nie przerywa słuchania. Nadawca `SYNC_SET`, który po jego wysłaniu zmienił miejsce lub cykl, też zachowuje swój stan. W obu przypadkach urządzenie bierze większy najdalszy postęp tego samego cyklu, od razu zapisuje własne miejsce z połączonymi licznikami i zwiększonym własnym, a potem wysyła `STATE`. Wyjątkiem jest pauza po [wyborze](#konflikty) drugiego urządzenia.
- Rewizję prędkości porównuje się osobno, także przy równych rewizjach pozycji. Po niezależnych zmianach łączy je tylko Mac. Przyjmuje prędkość telefonu, zwiększa własny licznik i odsyła `STATE`.

### Zgodność kopii (D-03)

| Kopie | Zachowanie |
| --- | --- |
| Ten sam odcisk, czyli te same skróty w tej samej kolejności | Pozycja przenosi się automatycznie, także gdy urządzenia podają różny łączny czas. |
| Brak odcisku albo inny skrót, podział, kolejność lub transkodowanie, także po ręcznym powiązaniu | Pozycja się nie przenosi. Aplikacja pokazuje miejsce z drugiego urządzenia jako informację, a użytkownik przewija ręcznie. **Synchronizuj** i przeniesienie zwracają `COPY_DIFFERS`. |

### Konflikty

**O wyniku decyduje tylko Mac**, także gdy telefon gra. Dzięki temu oba urządzenia nie policzą różnych wyników z różnych chwil. Reguły sprawdza się w podanej kolejności.

| Sytuacja po połączeniu | Zachowanie |
| --- | --- |
| 1. Oba urządzenia grają, dowolne książki (D-08) | Telefon gra dalej. Mac pauzuje, zapisuje pozycję i pokazuje „Gra na telefonie · Przejmij”. Obowiązuje K-1 i potwierdzenie przez `STATE_GET`. Potem sprawdzić kolejne wiersze. |
| 2. Różne cykle po niezależnych zmianach (D-08) | Pytanie do użytkownika. Każdy cykl zachowuje własny postęp i historię. |
| 3. Równy najdalszy postęp, różne bieżące miejsca (D-08) | Pytanie do użytkownika. |
| 4. Gra jedno urządzenie, różny najdalszy postęp (K-6) | Bieżące miejsce grającego pozostaje. Drugie trafia do historii. Najdalszy postęp to większy z dwóch. |
| 5. Oba zatrzymane, różny najdalszy postęp | Wygrywa stan z dalszym postępem. Drugie miejsce trafia do historii z akcją **Cofnij**. |
| 6. Równy najdalszy postęp i to samo miejsce | Połączyć rewizje bez pytania. |

**Potwierdzenie K-1.** Gdy grają oba urządzenia, Mac wysyła `STATE_GET`. Telefon sprawdza, czy pozycja rośnie, i od razu odpowiada `STATE`. Mac pauzuje tylko po tej odpowiedzi, a nie po wcześniejszym `STATE`, bo opóźniony `CLAIM` mógł już zatrzymać telefon.

**Wynik automatyczny.** Mac bierze większą wartość każdego licznika i zwiększa własny. Zapisuje wynik osobno jako propozycję i wysyła `RESOLVED` z rewizją telefonu, na której się oparł. Użyty numer licznika nie wraca do obiegu. Telefon zapisuje wynik tylko wtedy, gdy nadal ma tę rewizję i nie czeka na odpowiedź na własny `SYNC_SET`. Zawsze odpowiada bieżącym `STATE`. Kolejną propozycję Mac wysyła dopiero po tej odpowiedzi albo po ponownym połączeniu. Do tego czasu nie zaczyna **Synchronizuj** ani przeniesienia tego wydania, a w ich trakcie nie wysyła propozycji. Nigdy nie cofa własnego licznika.

Licznik Maca równy numerowi z propozycji oznacza przyjęcie, także po ponownym połączeniu i gdy telefon zwiększył już własny. Jeśli telefon ma dokładnie rewizję z propozycji, w której wygrało miejsce Maca lub oba były równe, a Mac po jej wysłaniu zmienił miejsce w tym samym cyklu albo nadal gra ten cykl, Mac zachowuje własne miejsce, tak jak nadawca `SYNC_SET`. W każdym innym przypadku, także bez przyjęcia, porównuje [rewizje](#stan-i-rewizje) rzeczywistych stanów obu urządzeń.

**Pytanie.** Mac nadaje konfliktowi trwałe ID, jedno na wydanie, i wysyła `CONFLICT` z oboma stanami. Pytanie pokazują oba urządzenia.

- Do odpowiedzi żadne dane się nie zmieniają, a reguły automatyczne dla tego wydania są wstrzymane. Każde urządzenie może słuchać od swojego miejsca, co nie zamyka pytania. Przeniesienie i **Synchronizuj** porównują najpierw stany obu urządzeń. Otwarte pytanie albo niezależne zmiany, które go wymagają, dają `CONFLICT` w `REFUSED` razem ze stanem odbiorcy. Nowe pytanie otwiera Mac.
- Odpowiedź wymaga połączenia i wybiera telefon albo Maca. Telefon wysyła ją w `RESOLVE`. Mac przyjmuje pierwszą, a kolejne pomija. Jeśli gra niewybrane urządzenie, pauzuje i zapisuje miejsce.
- Obowiązuje aktualne miejsce wybranego urządzenia. Mac przekazuje je w `RESOLVED` razem z wyborem, tak jak wynik automatyczny. Gdy telefon nie przyjął wyniku, bo zmienił w tym czasie stan, Mac liczy od nowa dla tego samego wyboru. Gdy stan się nie zmienił, a wyniku nie udało się zapisać na którymś urządzeniu, odpowiedź przepada i oba pozwalają wybrać ponownie. Gdy telefon już przyjął wynik, a zawiódł tylko zapis na Macu, wybór obowiązuje, a Mac ponawia zapis przy następnym stanie lub działaniu.
- Pytanie zamyka dopiero przyjęcie wyniku przez telefon. Zerwane połączenie unieważnia niedokończoną odpowiedź. Po powrocie Mac ponownie wysyła `CONFLICT`, jeśli zmiany nadal są niezależne.
- Gdy zmiany przestaną być niezależne, na przykład po `SYNC_APPLIED`, Mac zamyka pytanie przez `RESOLVED` z nowszym stanem i bez wyboru, tak jak wynik automatyczny, czyli z nowym numerem licznika.
- Niewybrane miejsce trafia do historii.

## Synchronizuj

1. `SYNC_SET` zawiera ID, stan nadawcy i rewizję odbiorcy, którą nadawca zna.
2. Odbiorca sprawdza kopię i [konflikt](#konflikty). Gdy gra tę samą książkę, odpowiada `ACTIVE` z jednorazową zgodą ważną 60 s. Inna grająca książka nie przeszkadza.
3. Nadawca prosi o potwierdzenie i wysyła nowe polecenie ze zgodą. Odbiorca wtedy pauzuje i ustawia miejsce bez porównywania rewizji, bo zmieniała się podczas słuchania. Pauza, przewinięcie lub zmiana książki u odbiorcy unieważnia zgodę.
4. Bez zgody rewizja inna niż podana daje `STALE`, więc opóźnione polecenie nie nadpisze nowszego miejsca. Nadawca odświeża stan i ponawia.
5. Odbiorca przenosi poprzednie miejsce do historii, łączy liczniki, zwiększa własny i zapisuje. Dopiero wtedy odpowiada `SYNC_APPLIED` z nowym stanem. Nadawca, który nie zmienił swojego, przyjmuje go bez zmian. Najdalszy postęp w cyklu nie maleje, także po **Cofnij**. Dźwięk się nie uruchamia. Powtórzone ID zwraca poprzedni wynik.

Odbiorca, który nigdy nie otworzył tej kopii, odpowiada `NO_COPY`, a gdy zna inny zestaw z tym samym plikiem, `COPY_DIFFERS`. Zapisuje też odmowy, żeby powtórzone polecenie nie zadziałało później, na przykład po otwarciu brakującej książki. Nieważna zgoda daje `GRANT_VOID` albo `GRANT_EXPIRED` i wymaga nowego naciśnięcia. Po `STALE` nadawca ponawia sam najwyżej dwa razy.

Bez połączenia akcja jest niedostępna i nie trafia do kolejki. Trwały postęp uzgodni się po połączeniu.

## Przenieś odtwarzanie

Źródłem jest urządzenie, które gra. Odbiorca może zainicjować przejęcie komunikatem `TAKE`, po którym przebieg jest taki sam. Jedno ID obowiązuje przez całe przeniesienie. Drugie w tym samym czasie dostaje `BUSY`. Gdy odbiorca w 2 s nie dostanie `PREPARE` (K-3), trwale anuluje ID i odrzuca późniejsze `PREPARE`. Po `PREPARE` limit 2 s już nie obowiązuje, bo źródło mogło zapauzować. Do końca przejęcia, czyli najdłużej do wygaśnięcia zgody, kolejne naciśnięcie odtwarzania tej samej książki nie uruchamia dźwięku ani nie unieważnia zgody. Bez `START` aplikacja pokazuje potem wynik, a użytkownik może ruszyć lokalnie.

**Ustalenia z kroku 1.8:**

- ID przeniesienia jest w polu `transfer` każdego komunikatu. `CLAIM` go nie ma, a odpowiedź na niego wskazuje `re`.
- PoC nie ma biblioteki, więc odbiorca przejmuje tylko otwartą książkę. Gdy otwarta jest inna, odpowiada `FILE_UNAVAILABLE`. Samo przełączenie książki należy do MVP-02.
- `BUSY` dostaje też źródło, gdy odbiorca sam gra albo czeka na wynik `RESOLVED` lub **Synchronizuj**. `SYNC_SET` w trakcie przeniesienia dostaje `BUSY`.
- Gdy odbiorca czeka na odpowiedź na `TAKE`, a źródło w tej samej chwili wysłało własne `PREPARE`, przyjmuje je zamiast odmawiać, a swoje ID anuluje.
- W trakcie przeniesienia stany tej książki czekają po obu stronach i rozpatruje się je po jego zakończeniu.
- Do potwierdzenia dźwięku odbiorca pokazuje i zapisuje swoje dotychczasowe miejsce. Dowodem dźwięku jest pozycja większa o ponad 50 ms.
- Gdy użytkownik zatrzyma odbiorcę podczas uruchamiania, odpowiedzią jest `FAILED` z przyczyną `INTERRUPTED`. Inaczej źródło wznowiłoby dźwięk tuż po prośbie o ciszę.
- Prędkość źródła obowiązuje także wtedy, gdy odbiorca zmienił ją później. Zapisuje się ją jako nową zmianę odbiorcy.
- Poprzednie miejsce odbiorcy trafia do historii od 60 s różnicy, a po niezależnych zmianach zawsze. Bez tego progu każde przeniesienie dodawałoby wpis.
- Zgodę i jej termin odbiorca sprawdza przy przyjęciu `START`, po kontroli pliku. Samo uruchomienie dźwięku ma potem własny limit 3 s, a uśpienie i zmiana wyjścia je przerywają.
- Uśpienie, zmiana wyjścia audio lub rozmowa po naciśnięciu odtwarzania, a przed `READY` albo `RELEASED`, anuluje oczekujący start. Bez tego dźwięk ruszyłby sam po wybudzeniu albo z głośnika. Przeniesienia rozpoczętego na źródle to nie dotyczy, bo wybudzany Mac może sam zmienić wyjście.
- Gdy zgoda wygaśnie albo połączenie zerwie się podczas kontroli po `START`, odbiorca od razu zapisuje odmowę. Startu na pewno nie było, więc nie jest to `INTERRUPTED`.
- Anulowanie lub otwarcie innej książki u odbiorcy po `READY` od razu wysyła `REFUSED` z przyczyną `GRANT_VOID`, więc nie blokuje lokalnego słuchania.
- Odłączenie urządzenia zatrzymuje też odbiorcę, który nie potwierdził jeszcze dźwięku. Jego miejsce się nie zmienia.
- `CANCEL` bez odpowiedzi powtarza się co 5 s, dopóki trwa połączenie.
- Naciśnięcie odtwarzania na telefonie, gdy czeka powiadomienie, działa jak jego dotknięcie.
- Dotknięcie powiadomienia jest potrzebne tylko wtedy, gdy telefon nie ma ani widocznego ekranu, ani usługi pierwszoplanowej.

**Czas połączenia (K-7, przyjęte 31 grudnia 2026).** D-11 nie określał, kiedy kończy się sesja po pauzie. PoC utrzymuje połączenie telefonu przy otwartej aplikacji, a poza nią podczas słuchania na telefonie albo, po przeniesieniu, na Macu, i jeszcze 10 min po pauzie. Tyle samo Media3 utrzymuje usługę odtwarzania. Zerwane połączenie telefon ponawia przez około 11 min, coraz rzadziej, najczęściej co minutę.

| Krok | Źródło | Odbiorca |
| --- | --- | --- |
| 1. `PREPARE` | Gra, wysyła swój stan | Sprawdza kopię, [konflikt](#konflikty), zapis, wyjście audio i pokrywę (D-14). Budzi się i przygotowuje odtwarzacz. |
| 2a. `WAITING` | Gra | Czeka na dotknięcie powiadomienia, najwyżej 60 s (D-09). |
| 2b. `READY` | Gra | Wydaje jednorazową zgodę na start, ważną 10 s według własnego zegara, który biegnie też w uśpieniu. Zgoda istnieje tylko w pamięci, więc restart ją unieważnia. Unieważnia ją też utrata wyjścia audio, zamknięcie pokrywy, rozmowa, uśpienie i działanie użytkownika u odbiorcy, inne niż to ponowne naciśnięcie. |
| 3. Pauza | Sprawdza, czy nadal gra to samo wydanie i cykl. Pauzuje i trwale zapisuje miejsce oraz ID. Przy błędzie zapisu wysyła `CANCEL` i gra dalej. | Czeka |
| 4. `START` | W pauzie, wysyła zgodę i stan z finalnym miejscem | Trwale zapisuje samo ID jako rozpoczęte. Tuż przed dźwiękiem sprawdza anulowanie, zgodę i jej termin, [konflikt](#konflikty) z otrzymanym stanem, kopię wskazanej ścieżki, wyjście, pokrywę i priorytet audio. Odmowa nie zmienia pozycji ani rewizji. Uruchamia odtwarzanie z prędkością źródła, bez cofnięcia. |
| 5. `STARTED` | Kończy przeniesienie i porównuje [rewizje](#stan-i-rewizje). Bez zmian u źródła nowy stan jest zmianą jednostronną. | Po potwierdzeniu rosnącej pozycji przenosi swoje poprzednie miejsce do historii, bierze większy najdalszy postęp tego samego cyklu, łączy liczniki, zwiększa własny, trwale zapisuje i wysyła nowy stan. Brak ruchu przez 3 s oznacza zatrzymanie i `FAILED`, a błąd zapisu po starcie zatrzymanie i `FAILED` z przyczyną `INTERRUPTED`. |

**Wybudź i przenieś.** Telefon od razu wysyła pakiet wybudzający na bieżące adresy z ostatniego `HELLO` i gra dalej. `PREPARE` wysyła po połączeniu. Bez połączenia w 30 s zgłasza niedostępność.

**Przerwanie przed pauzą.** Źródło kończy przeniesienie, wysyła `CANCEL` i nie zmienia własnego odtwarzania, gdy użytkownik je zatrzyma, zmieni książkę lub cykl albo anuluje. Tak samo po rozłączeniu, restarcie, 10 s bez `READY` i `WAITING` oraz 70 s od `WAITING` bez `READY`. Późniejsze `READY` pomija. Odbiorca zwalnia `BUSY` po `CANCEL`, odmowie oraz wygaśnięciu powiadomienia lub zgody.

### Brak odpowiedzi

Od kroku 3 źródło pozostaje w pauzie. Po 5 s bez wyniku, a także po każdym ponownym połączeniu, wysyła `CANCEL` z tym samym ID.

| Stan u odbiorcy | Odpowiedź |
| --- | --- |
| ID nieznane lub `START` jeszcze nie dotarł | Trwale zapisuje anulowanie i odpowiada `CANCELLED`. Każdy późniejszy `START` z tym ID odrzuca. |
| Trwa uruchamianie | Czeka na wynik, najwyżej 3 s, i odpowiada `STARTED` albo `FAILED`. |
| Odtwarzanie ruszyło, także gdy potem je zatrzymano | `STARTED` z aktualnym stanem |
| Odtwarzanie nie ruszyło, a wynik jest zapisany | Zapisane `REFUSED` albo `FAILED` |
| Proces zakończył się między zapisem ID a zapisem `STARTED` | Po restarcie zapisuje i odpowiada `FAILED` z przyczyną `INTERRUPTED`. Dźwięk mógł już ruszyć, więc źródło nie wznawia samo. Odbiorca też nie. |

- Powtórzony `START` zwraca zapisany wynik. Zachowuje ID i pierwotny termin.
- Źródło wznawia samo tylko po `REFUSED`, `CANCELLED` lub `FAILED` bez `INTERRUPTED`, w terminie K-2. Warunkiem jest brak działania użytkownika, zmiany wyjścia, utraty priorytetu audio i uśpienia od chwili pauzy. Odpowiedź podaje, czy odbiorca gra. Jeśli gra cokolwiek, źródło pozostaje w pauzie.
- Użytkownik może wznowić źródło ręcznie, zanim wynik jest znany. Aplikacja ostrzega, że drugie urządzenie może grać. Po połączeniu działa reguła D-08 dla dwóch grających urządzeń.
- Po połączeniu nierozstrzygnięte przeniesienia wyjaśnia się przed wymianą pozycji.
- Wyniki przeniesień i **Synchronizuj** przechowywać 7 dni, tak jak logi. Zgoda ważna 10 s nie pozwala wykonać starszego polecenia.

## Komunikaty

Koperta zawiera `v`, `type`, `id`, `re` (ID komunikatu, na który odpowiada) i `body`, obecne także wtedy, gdy jest puste. Tożsamość nadawcy pochodzi z TLS, nigdy z treści. Nieznany typ daje `ERROR`, a niepoprawna struktura zamyka połączenie.

| Grupa | Komunikaty |
| --- | --- |
| Parowanie | `PAIR_REQUEST`, `PAIR_ACCEPT`, `PAIR_DONE`, `UNPAIR` |
| Połączenie | `HELLO`, `ERROR` |
| Stan | `STATE`, `STATE_ACK`, `STATE_GET`, `CONFLICT`, `RESOLVE`, `RESOLVED` |
| Sesja (K-3) | `CLAIM`, `RELEASED` po pauzie i zapisie, `REFUSED`. `CLAIM` obowiązuje tylko w połączeniu, w którym go wysłano, i nie jest ponawiany. Spóźnione `RELEASED` niczego nie uruchamia. Przy jednoczesnych `CLAIM` pierwszeństwo ma telefon. |
| Synchronizuj | `SYNC_SET`, `SYNC_APPLIED`, `REFUSED` |
| Przeniesienie | `TAKE`, `PREPARE`, `WAITING`, `READY`, `START`, `STARTED`, `FAILED`, `CANCEL`, `CANCELLED`, `REFUSED` |

**Przyczyny `REFUSED`**, każda z własnym polskim tekstem: `NO_COPY`, `COPY_DIFFERS`, `FILE_UNAVAILABLE`, `STORAGE`, `NO_OUTPUT`, `AUDIO_BUSY`, `LID_CLOSED`, `NOT_PLAYING`, `ACTIVE`, `STALE`, `CONFLICT`, `BUSY`, `GRANT_EXPIRED`, `GRANT_VOID`, `TAP_EXPIRED`, `CHECKING`.

Wymianę katalogu, okładek, historii, rozdziałów, ustawień i usunięć w MVP-04 oraz zmiany w wersji 2 protokołu opisuje [model danych](../architektura/DANE.md#uzgadnianie-wspólnych-danych).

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
| Dostęp do kluczy na urządzeniu | Android Keystore, a na Macu plik zaszyfrowany kluczem z Secure Enclave. Klucze poza kopią i eksportem. Użytkownik przyjął plik zamiast Pęku kluczy dla MacBooka Pro ([pomiary](RAPORT.md#klucz-maca)). Mac bez Secure Enclave trzyma klucz w zwykłym pliku z prawami `0600`, poza kopią Time Machine (decyzja z 31 grudnia 2026). | Przejęty system lub konto użytkownika nie są objęte ochroną. Bez Secure Enclave skopiowany plik pozwala podszyć się pod tego Maca. |
| Obcy pakiet wybudzający | Brak, to cecha systemu i sieci | Mac może się obudzić. Dźwięk wymaga sparowanego urządzenia. |

**Zmiana wobec wywiadu.** TLS zastępuje odłożenie szyfrowania z Q107 i Q121. Nie wymaga konta, Internetu ani dodatkowych kroków.

## Próby w krokach 1.6–1.8

| Krok | Najpierw sprawdzić | Próby negatywne |
| --- | --- | --- |
| 1.6 · POC-03 | Certyfikat i klucz P-256 na Macu bez płatnego konta, także na macOS 14. TLS 1.3 z kluczem z Android Keystore przy zablokowanym ekranie. Zachowanie Pęku kluczy i filtra sieciowego po przebudowie aplikacji. | Kod wygasły, użyty i błędny, zerwanie przed `PAIR_DONE`, także tuż przed końcem ważności kodu, pośrednik z własnym certyfikatem, QR z innym kluczem Maca, obca aplikacja, także ze skopiowanym certyfikatem telefonu, połączenie spoza podsieci, odłączenie przy niedostępnej drugiej stronie i przy otwartym połączeniu |
| 1.7 · POC-04 | Wspólne przypadki JSON dla rewizji i konfliktów przed kodem w Kotlinie i Swifcie | Utracony `STATE_ACK`, cofnięcie offline, zmiany po obu stronach, remis, dwa cykle, dwie odpowiedzi naraz, słuchanie przy otwartym pytaniu, zgubiony `RESOLVED`, wybór grającego telefonu, `RESOLVED` mijający się z `SYNC_SET`, zmiana na Macu przed przyjęciem propozycji i u nadawcy przed `SYNC_APPLIED`, nowa instalacja i odtworzona kopia, aktywny odbiorca, zmiana jednostronna w pierwszych sekundach słuchania, `SYNC_SET` przed wymianą stanów, niezależna zmiana prędkości, różne kopie z tą samą bieżącą ścieżką, te same skróty z różnym łącznym czasem, opóźnione `SYNC_SET`, błąd zapisu |
| 1.8 · POC-05 | Wspólne przypadki JSON dla stanów przeniesienia, następnie czas przerwy w dźwięku | Utrata, opóźnienie i powtórzenie każdego komunikatu, w obu kierunkach. Restart procesu w każdym kroku, uśpienie i odłączenie słuchawek po `READY`, działanie użytkownika na źródle przed `READY` i u odbiorcy po `READY`, nowy cykl u odbiorcy podczas `WAITING`, przeniesienie zaraz po połączeniu z niezależnymi zmianami, zgubione `READY`, ponowne naciśnięcie odtwarzania w trakcie `TAKE`, ręczne wznowienie źródła przed spóźnionym `STARTED`, awaria tuż po starcie dźwięku, odmowa `TAKE` przy innej kopii, odmowa `CLAIM`, późny `CLAIM`, późne `PREPARE` po rezygnacji z `TAKE`, `CANCEL` przed `START`, późne dotknięcie powiadomienia, zamknięta pokrywa. |

Gdy TLS z zapamiętanym kluczem okaże się niewykonalny na urządzeniu docelowym, D-05 wraca do użytkownika. Nie zastępować go połączeniem bez szyfrowania.
