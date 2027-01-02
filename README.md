# PG Audiobook Player

**Specyfikacja produktu · 2 stycznia 2027 · etap 6, parowanie i synchronizacja.** Osobisty odtwarzacz audiobooków na Androida i macOS. Użytkownik może zacząć słuchać na telefonie, jednym przyciskiem przenieść odtwarzanie na Maca i później wrócić na telefon. Obie aplikacje korzystają z lokalnych plików bez DRM.

Ten dokument jest źródłem wymagań po [18 rundach wywiadu, Q1–Q215](GRILL-ME.md). [Słownik](GLOSSARY.md) wyjaśnia pojęcia. Użytkownik potwierdził G0 i zgodził się na PoC 25 grudnia 2026. Pozostałe bramki czekają na weryfikację. Wyniki prób zawiera [raport PoC](poc/RAPORT.md).

**Najbliższy krok** to odbiór etapu 6, otwartego przez użytkownika 2 stycznia 2027. Obie aplikacje parują się kodem, uzgadniają katalog, okładki, ustawienia, miejsca, historię i usunięcia, pytają o konflikty i mają **Synchronizuj** oraz **Cofnij**. Sprawdzono to między Pixelem 9 i MacBookiem Pro na cichych próbkach, a kod QR użytkownik zeskanował aparatem Pixela 9 tego samego dnia. Przed odbiorem brakuje połączenia po wygaśnięciu 10 min od pauzy, zaniku Wi-Fi, Maca Pro i prawdziwej książki na obu urządzeniach. Przeniesienie słuchania należy do etapu 7. Z etapu 5 aplikacja w [`macos/`](macos) importuje książki, odtwarza je także po zamknięciu okna, reaguje na sterowanie systemowe i wraca do miejsca po zakończeniu procesu. Do jego odbioru brakuje prób na Macu Pro z macOS 14, zamknięcia pokrywy, uśpienia i odłączenia słuchawek, rzeczywistych M4B lub M4A z rozdziałami i MP3 VBR oraz stałego certyfikatu (D-12). Aplikacja na Androida z etapu 4 jest w [`android/`](android). Zostały jej próby na tych samych rodzajach plików, rozmowa i słuchawki na Pixelu 9 oraz stały klucz podpisu. Przepływy w [makietach ekranów](makiety/index.html) z etapu 3 użytkownik zaakceptował 31 grudnia 2026. [Architekturę](architektura/ARCHITEKTURA.md) i [model danych](architektura/DANE.md) użytkownik zatwierdził 31 grudnia 2026. Zaległe próby etapu 1 nie blokowały makiet i mają [własne terminy](architektura/ARCHITEKTURA.md#czego-etap-1-nie-rozstrzygnął): POC-01 na rzeczywistych plikach M4B lub M4A z rozdziałami oraz MP3 VBR, a także dalsze próby POC-05 na Pixelu 9. Próbki syntetyczne sprawdzono na Pixelu 9, MacBooku Pro i [Macu Pro z macOS 14](poc/RAPORT.md#mac-pro-z-macos-14--31-grudnia-2026), który nie jest fabrycznym Makiem z Intelem. Pierwsze przeniesienia według [kontraktu komunikacji](poc/KONTRAKT.md) między Pixelem 9 i Makiem Pro się udały. Parowanie z POC-03 oraz uzgadnianie pozycji i **Synchronizuj** z POC-04 działają między Pixelem 9 i oboma komputerami. Wywiad zakończono na Q215. Nieprzyjęte propozycje Q216–Q231 nie rozszerzają zakresu.

## Spis treści

- [Zakres MVP](#zakres-mvp) · [Po MVP](#po-mvp)
- [Model biblioteki i pozycji](#model-biblioteki-i-pozycji) · [Import](#import-i-rozpoznawanie) · [Obsługa biblioteki](#obsługa-biblioteki)
- [Odtwarzanie](#odtwarzanie-i-integracje) · [Parowanie](#bezpieczeństwo-i-prywatność) · [Synchronizacja i transfer](#synchronizacja-i-przenoszenie-odtwarzania) · [Awarie](#awarie-i-odzyskiwanie-danych)
- [Architektura do walidacji](#architektura-do-walidacji) · [Backlog](#backlog-priorytetowy) · [PoC i testy](#plan-poc-i-testów-ryzyka)
- [Bramki jakości](#bramki-jakości) · [Decyzje i luki](#rejestr-decyzji-i-pytań) · [Nadzór prac](#nadzór-prac-i-raportowanie) · [Źródła](#źródła)

## Zakres MVP

**Jeden użytkownik, jeden Android i jeden Mac.** Każde urządzenie działa samodzielnie od pierwszego uruchomienia. Pierwsze parowanie, wymiana urządzenia, synchronizacja i przenoszenie odtwarzania działają bez Synology przez bezpośrednie połączenie w tej samej sieci lokalnej. Poza zasięgiem drugiego urządzenia użytkownik nadal słucha lokalnie. Dane uzgadniają się po ponownym połączeniu.

**Urządzenia docelowe.** Google Pixel 9 z Androidem 17, MacBook Pro M2 Pro z macOS 27 Golden Gate i Mac Pro z Intelem i macOS 14 Sonoma. Aplikacja na macOS jest uniwersalna i testowana na obu architekturach. Jednocześnie sparowany jest jeden Mac.

| Pierwsze wydanie | Warunek użytkowy |
| --- | --- |
| Biblioteka | Wspólny katalog z lokalną dostępnością, import wielu źródeł, serie, rozdziały, ręczne korekty i wyszukiwanie |
| Odtwarzanie | Praca offline i w tle, wznowienie po restarcie, właściwa pozycja w książce wieloplikowej, lokalne sterowanie systemowe |
| Współpraca | Automatyczne uzgadnianie danych, **Synchronizuj**, **Przenieś odtwarzanie** w obie strony i informacja o aktywnym urządzeniu |
| Trwałość | Historia, cofanie, aktualizacje zachowujące dane, lokalne kopie, odzyskiwanie, przenośny eksport i diagnostyka |
| Dystrybucja | Bezpośrednia instalacja APK i lokalnie zbudowanej aplikacji `.app` na własnych urządzeniach. Bez sklepów, płatnych usług, reklam, subskrypcji i zewnętrznej analityki |

Obowiązuje pełny zakres P0. Wcześniejsze wersje częściowe służą testom. Przesunięcie funkcji P0 wymaga uzgodnienia z użytkownikiem. Nie ma obowiązku posiadania konta ani dostępu do Internetu.

## Po MVP

- **P1, pilot (MVP-05).** Zdalne sterowanie z otwartej aplikacji w obu kierunkach oraz z ekranu blokady Androida do Maca. Pauza, wznowienie i przesunięcie o 15 s w obie strony, gdy pozwala na to system. Lokalne przyciski ekranu blokady pozostają w P0.
- **Opcjonalny Synology DS218+ (MVP-06).** Trwały stan, historia, kopie, synchronizacja urządzeń dostępnych w różnym czasie i droga zapasowa. Połączenie bezpośrednie ma pierwszeństwo. Zakres usługi opisano [poniżej](#opcjonalny-koordynator-synology).
- **Dalsze rozszerzenia.** Ulubione, własne kolekcje, rozszerzone metadane JSON/OPF, docelowy wspólny wygląd, mechanizm aktualizacji i ewentualna dystrybucja publiczna. Poza MVP pozostają też opisy książek, automatycznie generowane okładki, ręczne scalanie i rozdzielanie zaimportowanych książek oraz pobieranie metadanych z Internetu.
- **Pomysły bez zobowiązania do realizacji.** Serwer plików audio, strumieniowanie, panel WWW, chmura, dostęp internetowy, rozpoznawanie dźwięku, timer snu, zakładki, dodatkowe sterowanie Bluetooth i Android Auto. Zwykłe odtwarzanie przez wyjście Bluetooth jest uwzględnione w testach MVP.

## Model biblioteki i pozycji

Q4–Q5, Q12–Q29, Q38–Q48, Q110, Q123, Q158–Q159, Q170, Q196–Q197 · MVP-02, MVP-03, MVP-04 · G1, G2, G4

| Pojęcie | Reguła |
| --- | --- |
| Książka i wydanie | Różne nagrania tego samego tytułu to osobne pozycje z własnym postępem, historią, rozdziałami i prędkością. Wyróżnia je lektor lub długość. |
| Kopia lokalna | Jedno wydanie może mieć kilka identycznych kopii na urządzeniu. Wspólne dane, wybór preferowanej lokalizacji i dostęp do kolejnej po utracie pierwszej. Ścieżka dostępu może się zmienić. |
| Ścieżka | Jeden plik w ustalonej kolejności. Zachować identyfikator, długość, źródło czasu, rozmiar i skrót zawartości. Lokalizacja zostaje na urządzeniu. |
| Rozdział | Nazwany fragment na osi wydania. Może przechodzić przez pliki. **Dodaj rozdział** zapisuje bieżące miejsce podczas słuchania. Nazwę i rozdział można edytować, usunąć oraz synchronizować. |
| Cykl słuchania | **Rozpocznij ponownie** otwiera nowy cykl z własnym postępem i zachowuje poprzednią historię. Koniec ostatniej ścieżki lub ręczna decyzja oznacza ukończenie. Ukończenie można cofnąć. |

**Dopasowanie kopii.** Gwarancja precyzji dotyczy identycznych plików w zgodnej kolejności. Porównywać zawartość (np. SHA-256) i kolejność ścieżek. Sam tytuł nigdy nie wystarcza. Inny skrót, podział, kolejność, transkodowanie lub podmiana pliku wstrzymują automatyczne przenoszenie postępu. Przy niepewności wymagane jest ręczne powiązanie z wydaniem. Powiązanie nie włącza przenoszenia pozycji między różnymi plikami (D-03).

**Pozycja globalna w ms** = suma długości poprzedzających ścieżek + czas w bieżącym pliku. Dla trzeciej ścieżki przykładowy wynik to 600 000 + 1 200 000 + 345 000 = **2 145 000 ms**. Czas pochodzi z dekodera albo indeksu kontenera. Nie wyliczać długości MP3 VBR ze stałej przepływności. Dla MP3 wzorcem jest własny indeks ramek (D-13). Nie sumować zaokrąglonych wskazań interfejsu. Przy nieznanej długości obowiązują [reguły awaryjne](#awarie-i-odzyskiwanie-danych).

### Postęp i wznowienie

1. **Bieżąca pozycja** służy do kontynuacji i transferu, także podczas powtarzania fragmentu. **Najdalszy postęp** wyznacza procent ukończenia w tym cyklu. Ręczne cofnięcie zachowuje oba miejsca i możliwość powrotu do najdalszego.
2. Sam skok do przodu nie zwiększa postępu. Po dużym skoku, czyli ponad 5 min za najdalszy postęp (D-07), wymagane jest 30 s słuchania lub jawna akceptacja.
3. **Punkt przerwania** sprzed automatycznego cofnięcia pozostaje do ponownego osiągnięcia. Kolejne krótkie wznowienia nie kumulują cofnięć. Granicą jest początek rozdziału, także w poprzednim pliku. Bez rozdziałów granicą jest początek bieżącego pliku.
4. Użytkownik może zmieniać wspólne progi i czasy, wyłączyć cofanie oraz przywrócić wartości domyślne. Wznowienie z pauzy na drugim urządzeniu stosuje te same reguły. Aktywny transfer nie cofa nagrania.

| Przerwa | Domyślne cofnięcie |
| --- | ---: |
| Do 30 s włącznie | 0 s |
| Powyżej 30 s i poniżej 5 min | 3 s |
| Od 5 min do 1 godziny włącznie | 10 s |
| Powyżej 1 godziny | 180 s |

**Trwałość.** Wstępne interwały do pomiaru to zapis lokalny co 5 s i próba synchronizacji co 15 s. Pauza, przewinięcie i zmiana rozdziału wywołują oba działania natychmiast. Regularny zapis nie tworzy wpisu historii. Istotne zmiany pozycji zachować przez 90 dni z akcją **Cofnij**, logi przez 7 dni, postęp i historię ukończeń do potwierdzonego usunięcia danych książki.

**Przykład odbioru.** Użytkownik dotarł do 42. minuty, cofnął nagranie i w 37. minucie przenosi aktywne słuchanie na Maca. Mac zaczyna od finalnego miejsca w 37. minucie z prędkością telefonu. Najdalszy postęp pozostaje na 42. minucie. Nie dolicza się cofnięcia za przerwę.

## Import i rozpoznawanie

Q30–Q49, Q164, Q168–Q176, Q183–Q198 · MVP-01, MVP-02, MVP-07 · G1, G4

**Dodaj bibliotekę** skanuje rekurencyjnie wiele niezależnie zarządzanych źródeł, płyt i plików. **Dodaj książkę** traktuje wskazany folder z podfolderami jako jedną książkę. Pliki źródłowe są tylko do odczytu. Wszystkie korekty trafiają do danych aplikacji.

| Przypadek przy automatycznym imporcie | Wynik |
| --- | --- |
| Katalog nagrania, podkatalogi CD, Disc, Disk, Płyta, Part, Część, Vol. | Zwykle jedna książka. Sprawdzić numerację, strukturę i metadane, żeby nie połączyć tomów serii. |
| Kilka M4B w jednym folderze | Osobne książki, z wyjątkiem jednoznacznych części jednego nagrania |
| Różne książki MP3 we wspólnym katalogu | Grupować tylko przy zgodnych przesłankach z nazw, numeracji i metadanych |
| Niejednoznaczność | Użytkownik wybiera jedną książkę, książkę na podkatalog, książkę na plik albo **Pomiń**. Zapamiętać wybór dla źródła i zbioru. |

- **Kolejność ścieżek** od najwyższego priorytetu obejmuje ręczną korektę, poprawną lokalną playlistę M3U/M3U8, spójne numery płyt i ścieżek, następnie naturalną kolejność katalogów i plików (1, 2, 10). Odrzucić sprzeczną numerację. Obsłużyć osadzone rozdziały i lokalne CUE.
- **Metadane** rozstrzygać osobno dla każdego pola. Pierwszeństwo ma ręczna korekta, następnie spójne tagi, nazwa katalogu, nazwa pliku i wartość zastępcza. Rozpoznawać autora, tytuł, serię, tom i rok. Przy niskiej pewności zachować oryginalną nazwę. Edycja tylko tytułu, autora, okładki z pliku, serii i numeru tomu. Lektor, język i rok bez ręcznej edycji. Ręczne dane obowiązują do użycia **Przywróć dane z plików**.
- **Okładka** w kolejności od wskazanej ręcznie, przez osadzoną, cover (JPG, PNG, WebP), folder lub front (JPG, PNG), do grafiki o nazwie książki. Ignorować wielkość liter. Synchronizować zoptymalizowaną wersję. Przy braku grafiki pokazać neutralną ikonę. Po wyłączeniu okładek wykorzystać całą szerokość wiersza.
- **Odświeżanie** przy starcie, powrocie i ręcznie, bez ciągłego skanowania. Analizować szczegółowo przede wszystkim nowe i zmienione pliki. Import, skróty i okładki w tle, z niższym priorytetem niż słuchanie. Pokazać postęp, umożliwić korzystanie z gotowej części biblioteki, anulowanie i wznowienie. Po przerwaniu sprawdzić dotychczasowe wyniki i kontynuować bez duplikatów. Po anulowaniu czekać na użytkownika.
- **Wykluczenie podkatalogu** jest odwracalne. Nie usuwa plików ani historii. Dopóki istnieje choć jedna kopia, dane pozostają. Po usunięciu ostatniej kopii trwałe usunięcie danych wymaga potwierdzenia. Potwierdzone usunięcie synchronizować, aby stary stan go nie odwrócił. Niedostępność, brak uprawnień, zmiana nazwy lub błąd skanu nie dowodzą usunięcia.

## Obsługa biblioteki

Q8–Q11, Q33–Q34, Q46–Q47, Q75–Q86, Q199–Q215 · MVP-01, MVP-07 · G5

Po imporcie domyślnie otwiera się odtwarzacz ostatniej książki. Biblioteka jest listą. Domyślnie widać pozycje lokalne, z możliwością wglądu we wspólny katalog. Widoki to **Kontynuuj**, **Wszystkie książki**, **Ostatnio dodane**, **Autorzy**, **Serie**, **Ukończone** i **Wymaga uwagi**.

- Wiersz pokazuje miniaturę, tytuł, autora, serię i tom, pasek oraz procent postępu, pozostały czas z uwzględnieniem prędkości i ewentualne problemy. Kliknięcie otwiera odtwarzacz bez autostartu. Szczegóły są dostępne z menu lub przycisku informacji.
- Osobny przycisk w wierszu rozpoczyna, wznawia lub pauzuje. Ukończoną książkę można świadomie rozpocząć ponownie. Niedostępna pozycja pokazuje przyczynę. **Odłożona** znika z **Kontynuuj**, zachowuje pozycję, postęp i historię. Wznowienie przywraca **W trakcie**.
- Wyszukiwanie lokalne podczas pisania łączy fragmenty tytułu, autora, serii, lektora, nazwy pliku i katalogu. Ignoruje wielkość liter i polskie znaki. Nazwy lokalnych ścieżek nie opuszczają urządzenia.
- Sortowanie w obu kierunkach według tytułu, autora, serii i tomu, daty dodania, ostatniego słuchania, długości, pozostałego czasu i postępu. Domyślnie **Wszystkie książki** według tytułu A–Z z polskim porządkiem. Filtry, sortowanie i przewinięcie każdego widoku są lokalne i wracają również po restarcie.
- Łączone filtry obejmują stan (**Nierozpoczęta**, **W trakcie**, **Ukończona**, **Odłożona**), dostępność (lokalnie, tylko na drugim, na obu, niedostępne), autorów, serię lub jej brak, lektora, format, źródło i problemy. Jeden przycisk czyści filtry.
- Jedna seria na książkę, dopuszczalne numery 0 i ułamkowe. Grupowanie rozwijane, domyślnie włączone, z przełączeniem na płaską listę. Pokazać liczbę ukończonych tomów, bieżący tom, sumę czasów, postęp ważony długością i pozostały czas przy prędkościach tomów. Oznaczyć niepełne dane i możliwe luki w numeracji bez sprawdzania w Internecie. Po ukończeniu zaproponować następny lokalny tom bez autostartu.
- Zbiorczo można oznaczać jako ukończone, odłożyć, odświeżyć metadane, sprawdzić pliki i przypisać serię. **Wymaga uwagi** gromadzi uszkodzenia, braki, utratę dostępu, nieznane długości, niejednoznaczny import, różnice kopii i konflikty z opisem i akcją naprawczą.

## Odtwarzanie i integracje

Q48–Q86, Q93–Q101, Q157 · MVP-08, MVP-09, POC-06 · G1, G4, G5

| Powierzchnia | Zachowanie w MVP |
| --- | --- |
| Odtwarzacz | Suwak rozdziału lub pliku i suwak całej książki, ochrona przed dużym skokiem. Poprzedni, cofnięcie, odtwarzanie/pauza, przewinięcie, następny. Po ponad 5 s rozdziału poprzedni wraca do jego początku, kolejne kliknięcie do poprzedniego rozdziału. |
| Przewijanie | Domyślnie ±15 s. Osobno dla obu kierunków 5, 10, 15, 30, 60, 120 lub 180 s. Wartości synchronizowane. Przytrzymanie przyspiesza przewijanie z podglądem, puszczenie przywraca poprzedni stan. |
| Prędkość | 0,5–3,0× co 0,05×, globalnie domyślnie 1,0×. Szybki wybór 1,0 / 1,1 / 1,2 / 1,25 / 1,5 / 1,75 / 2,0×. Zachować wysokość głosu. Synchronizować prędkość książki. Eksponować pozostały czas, bez prognozy godziny zakończenia. |
| Granice plików | Przygotować następną ścieżkę z wyprzedzeniem. Zachować prędkość i naturalną ciszę, bez dodawania wyciszeń i efektów. |
| Oba systemy | Kompaktowy odtwarzacz w bibliotece i ustawieniach. Głośność i wyjście audio pozostają lokalne. Utrata wyjścia lub odłączenie słuchawek powoduje pauzę i zapis. Ponowne połączenie bez autostartu. Utrata priorytetu na rzecz innego odtwarzacza wymaga ręcznego wznowienia. |
| Android | Praca w tle i lokalna sesja na ekranie blokady. Pauza na czas rozmowy. Wznowienie tylko gdy wcześniej grało, użytkownik nie zatrzymał, słuchawki pozostały podłączone i Mac nie przejął sesji. |
| macOS | Układ wielokolumnowy z ukrywaną nawigacją i rozdziałami. Miniodtwarzacz z opcją zawsze na wierzchu, preferowany przy notchu po PoC, klasyczny również na monitorze zewnętrznym. Osobny widżet. Pasek menu obsługuje odtwarzanie, przewijanie, transfer, otwarcie okna i zakończenie. |
| Cykl życia Maca | Klawisze multimedialne, zamknięcie okna pozostawia aplikację aktywną, bez startu przy logowaniu. Podczas słuchania powstrzymać automatyczne uśpienie, pozwolić wygasić ekran. Uśpienie powoduje pauzę, zapis i próbę synchronizacji. Wybudzenie samo nie uruchamia dźwięku. Zamknięcie pokrywy bez monitora zewnętrznego powoduje pauzę i zapis pozycji, a z monitorem dopuszcza dalsze słuchanie (D-14). |

Interfejs MVP po polsku, teksty w zasobach do tłumaczenia. Prosty wygląd i ergonomia właściwa dla platformy. Lokalny motyw systemowy, jasny lub ciemny. Bez kolorów z okładek, gestów na okładce, własnych skrótów klawiaturowych i dekoracyjnych animacji. Stan synchronizacji dyskretny, problemy wymagające reakcji wyraźne.

## Bezpieczeństwo i prywatność

Q99, Q102–Q109, Q112, Q115–Q117, Q121–Q123, Q135–Q137, Q145–Q146 · POC-03, MVP-04 · G2, G3

1. **Dodaj telefon** na Macu pokazuje jednorazowy kod QR ważny 2 minuty. Telefon skanuje, użytkownik potwierdza. Dostępny ręczny kod awaryjny. Odrzucić kod wygasły lub wykorzystany. Instalacyjny kod koordynatora nie uczestniczy w MVP.
2. Po sparowaniu urządzenia używają własnych danych uwierzytelniających bez logowania. Dostęp tylko dla zaakceptowanej pary w LAN, także poza domem, jeśli sieć pozwala urządzeniom się komunikować. Bez publicznych portów, VPN i pośredników zewnętrznych. Bez przesyłania audio i surowych ścieżek.
3. **Odłącz urządzenie** unieważnia zaufanie bez kasowania wspólnych danych. Pozostałe urządzenie może sparować następcę i przekazać mu dostępny katalog, okładki, postęp, historię, rozdziały i ustawienia. Użytkownik kopiuje audio samodzielnie. Aplikacja ponownie rozpoznaje pliki.
4. Połączenie jest szyfrowane i uwierzytelniane przez TLS z kluczami obu urządzeń zapamiętanymi przy parowaniu (D-05). Zastępuje to odłożenie szyfrowania z Q107 i Q121. Pozostałe ryzyko opisuje [model zagrożeń](poc/KONTRAKT.md#model-zagrożeń). Brak wyniku G3 nie pozwala uznać komunikacji za zweryfikowaną.

## Synchronizacja i przenoszenie odtwarzania

Q1–Q5, Q8–Q24, Q87–Q101, Q115–Q123, Q177 · POC-03–POC-05, MVP-03, MVP-04 · G2–G4

### Dane trwałe i konflikty

**Wspólne** są katalog, ręczne metadane, zoptymalizowane okładki, struktura i identyfikatory nagrań, rozdziały, dostępność, pozycje, postęp, historia, prędkość książki, uzgodnione ustawienia cofania i przewijania oraz potwierdzone usunięcia. **Lokalne** pozostają pliki i ich lokalizacje, uprawnienia, wyjście, głośność, motyw i stan widoków.

Wymiana pozycji obejmuje urządzenie, wydanie, ścieżkę, czas w pliku i globalny w ms (gdy znany), prędkość i rewizje bazową oraz nową. Trwały postęp przeżywa rozłączenie i wygaśnięcie polecenia. Po odzyskaniu połączenia uzgodnić zmiany automatycznie. Wykrywać rozbieżności względem wspólnej rewizji, niezależnie od zegarów urządzeń.

| Sytuacja | Reguła |
| --- | --- |
| Zmiana jednostronna | Zachować także celowe cofnięcie. Nie zastępować bieżącego miejsca najdalszym przy każdym połączeniu. |
| Niezależne zmiany offline w tym samym cyklu, oba urządzenia zatrzymane | Wygrywa najdalszy rzeczywisty postęp. Zachować obie pozycje w historii. Przy równym najdalszym postępie i różnych miejscach albo przy rozbieżnych cyklach zapytać użytkownika (D-08). |
| Aktywny odbiorca | Chronić słuchanie. Pokazać konflikt lub poprosić o potwierdzenie przed zmianą. Połączony system dopuszcza jedną aktywną sesję, także przy różnych książkach. Offline oba urządzenia działają niezależnie. Gdy po połączeniu grają oba, telefon gra dalej, a Mac pauzuje i zapisuje pozycję (D-08). |
| **Synchronizuj** | Po aktywacji ustawić i zapisać właściwe miejsce odbiorcy bez rozpoczynania odtwarzania. Akcja dodatkowa w obu kierunkach. |
| **Kontynuuj na telefonie** lub odpowiednik na Macu | Wznowienie z pauzy uwzględnia inteligentne cofanie. |

### Przenieś odtwarzanie

Jeden przycisk zawsze w tym samym miejscu, np. **Przenieś na telefon**, **Przejmij z Maca**, **Kontynuuj tutaj**. Pokazać aktywne urządzenie, gotowość, niedostępność, brak plików, trwający transfer i wynik. Dodatkowe potwierdzenie tylko przy konflikcie, zagrożeniu postępu lub wymogu systemu.

1. Źródło nadal gra. Odbiorca sprawdza gotowość, dostęp do właściwej kopii i możliwość startu. Inna książka w pauzie nie blokuje przejęcia. Zapisać jej pozycję.
2. Gdy Android wymaga dotknięcia powiadomienia, Mac gra do potwierdzenia gotowości. Powiadomienie jest ciche i ważne 60 s (D-09). Późniejsze dotknięcie otwiera odtwarzacz z aktualnym stanem, bez dźwięku. **Wybudź i przenieś** daje Macowi do 30 s na wybudzenie. Telefon gra dalej przy niepowodzeniu. Mac z zamkniętą pokrywą i bez monitora zewnętrznego zgłasza niedostępność (D-14). Obsługiwane konfiguracje potwierdzić pomiarami, pozostałe opisać.
3. Po potwierdzeniu gotowości źródło pauzuje i trwale zapisuje finalną pozycję. Błąd zapisu blokuje transfer. Odbiorca startuje od tej pozycji z tą samą prędkością, bez cofnięcia. Sukces wymaga ACK potwierdzającego rzeczywiste odtwarzanie.
4. Polecenie startu ma unikalny identyfikator, stan, wynik i ważność **10 s** niezależnie od oczekiwania na gotowość. Ponowienie zachowuje ID i pierwotny termin. Powtórzenie nie uruchamia ponownie dźwięku. Po wygaśnięciu odrzucić start także po wybudzeniu.
5. Przy braku ACK lub nieznanym wyniku źródło pozostaje w pauzie do weryfikacji. Sam upływ terminu nie dowodzi braku startu. Automatycznie wznowić źródło tylko po potwierdzonym braku startu i przy braku późniejszej akcji użytkownika.

## Awarie i odzyskiwanie danych

Q38–Q40, Q108–Q111, Q143, Q165, Q168–Q182 · MVP-01, MVP-03, MVP-10 · G3, G4

| Objaw | Zachowanie i powrót do pracy |
| --- | --- |
| Uszkodzona ścieżka | Zaimportować sprawne części, oznaczyć problem i umożliwić ponowną weryfikację. Podczas słuchania zatrzymać i pokazać **Spróbuj ponownie**, **Pomiń plik**, **Pokaż szczegóły**. Bez cichego pomijania. |
| Nieznana długość | Odtwarzać dostępne pliki, podać znany czas lokalny, oznaczyć nieznaną sumę. Ograniczyć operacje zależne od brakujących czasów. Synchronizacja według ścieżki i czasu w pliku tylko przy pewnym dopasowaniu identycznej ścieżki. |
| Zmiana nazwy lub lokalizacji | Rozpoznać zawartość i zachować dane. **Zmień lokalizację** wiąże przeniesione źródło ponownie. Nowa zawartość pod starą nazwą wymaga analizy i zachowania poprzedniej pozycji w historii. |
| Utrata dostępu | Zachować widoczny wpis i akcję **Przywróć dostęp** bez ponownego importu. Przy utracie aktualnego pliku pauza i ostatnia poprawna pozycja. Powrót nośnika bez autostartu. |
| Brak miejsca lub błąd zapisu | Można słuchać dalej. Pozycja w pamięci, stałe ostrzeżenie o ryzyku utraty, ponawianie zapisu do skutku. Zablokować działania wymagające trwałego zapisu, w tym transfer. |
| Uszkodzona baza | Zabezpieczyć oryginał. Sprawdzić lokalne kopie i dane drugiego urządzenia, przedstawić opcje, przywrócić po akceptacji. Bez samoczynnego wyzerowania bazy. |

**Kopie lokalne.** Na obu urządzeniach co 24 godziny, gdy aplikacja ma możliwość wykonania, rotacja trzech ostatnich i dodatkowa kopia przed migracją. Weryfikować kopie i odtwarzanie. Aktualizacje od pierwszej wersji użytkowej zachowują dane. Prototypy używają odizolowanych danych testowych.

**Ręczny eksport i import.** Wspólny wersjonowany format Android ↔ macOS zawiera katalog, metadane, okładki, postęp, historię, rozdziały, kolejność ścieżek, ustawienia i ukończenia. Bez audio i danych uwierzytelniających. Po imporcie wskazać lokalizacje i zweryfikować kopie. Ustawienia platformowe rozpatrywać oddzielnie. Konflikt z nowszym stanem rozstrzyga D-10.

**Eksportuj raport diagnostyczny** tylko na żądanie. Wersje systemu i aplikacji, urządzenie, ostatnie błędy, stan bazy, synchronizacji i transferów, problemy plików i dane odtwarzania potrzebne do diagnozy. Bez audio, danych uwierzytelniających, pełnych ścieżek i domyślnie bez tytułów. Bez automatycznej wysyłki.

## Architektura do walidacji

Q126–Q134, Q139, Q145–Q154 · POC-01–POC-06 · G0–G3

**Ustalono** jedno repozytorium i niezależny rozwój obu aplikacji przy zgodnych regułach domeny. Pierwszeństwo mają jakość integracji, działanie na własnym sprzęcie i małe stałe obciążenie przyszłego NAS. Reguły pozycji i konfliktów muszą dać się sprawdzić niezależnie od odtwarzacza platformowego.

**Porównanie rozwiązań i wybór** zawiera [architektura](architektura/ARCHITEKTURA.md#wybór-stosu), zatwierdzona 31 grudnia 2026 (D-01, D-15). Tabela pokazuje, co oceniano. Otwarty pozostaje tylko późniejszy serwer.

| Obszar | Kandydaci i kryterium wyboru |
| --- | --- |
| Android i macOS | Kotlin, Jetpack Compose i Media3 oraz Swift, SwiftUI, AVFoundation i AppKit. Ocenić integracje systemowe i koszty względem Fluttera z natywnymi adapterami. |
| Reguły wspólne | Dwie implementacje, w Kotlinie i Swifcie, sprawdzane wspólnymi przypadkami JSON. Obejmują pozycje, cofanie, rozpoznanie kopii, konflikty, synchronizację i awarie transferu. Kotlin Multiplatform odpada, bo od wersji 2.5 [zgłasza błędy dla Maców z Intelem](https://kotlinlang.org/docs/whatsnew25.html). |
| Dane i komunikacja | Sprawdzić SQLite, migracje, REST i WebSocket. Kontrakt ma zachować reguły trwałości, ważności i ACK niezależnie od wybranej technologii. |
| Dystrybucja | Przed instalacją sprawdzić wymagania i koszty podpisywania na docelowych urządzeniach. |
| Późniejszy serwer | Pierwszy kandydat Go z SQLite. Alternatywy to Node.js z TypeScript, Rust i Kotlin/JVM. Wybór dopiero po pomiarach DS218+. |

### Opcjonalny koordynator Synology

Q102–Q124 z korektami Q135–Q137 i Q145–Q146 · MVP-06 · po MVP

- Przed eksperymentem ustalić wersję DSM, dostępność Container Manager i zasoby DS218+. Sprawdzić jeden kontener z trwałym wolumenem, automatyczny restart, odtworzenie stanu, odrzucanie przeterminowanych komend i ponowne łączenie.
- Wykrywanie koordynatora w LAN z ręcznym adresem awaryjnym. Jednorazowy kod instalacyjny dla pierwszego urządzenia usługi. Odłączenie unieważnia również dostęp do NAS. Niedostępny w chwili odłączenia NAS otrzymuje zmianę po połączeniu.
- Przechowywać dane wspólne, rewizje, parowania i stan poleceń, bez plików audio, surowych ścieżek i głośności. Uzgodnić wersje po powrocie NAS bez nadpisania nowszych danych starszymi i bez przywracania potwierdzonych usunięć.
- Zmiana drogi komunikacji zachodzi automatycznie. Zachować ID, termin i pojedyncze wykonanie także przy zmianie trasy. Szczegóły trasy w diagnostyce. Zarządzanie w aplikacjach bez panelu WWW.
- Kopie NAS co 48 h w wydzielonym katalogu, trzy w rotacji i jedna dodatkowa tygodniowa. Ręczny eksport, weryfikacja poprawności i sprawdzone przywrócenie. To odrębna polityka od lokalnych kopii co 24 h.

## Backlog priorytetowy

P0 obejmuje eksperymenty i pełne pierwsze wydanie. P1 i P2 są poza wydaniem. Historyczne ID MVP-05 i MVP-06 zachowano dla ciągłości odwołań. Przypisanie Synology do P1 jest propozycją porządkową. Ustalono tylko, że pozostaje opcjonalne i poza MVP. Zależności oznaczają warunki ukończenia, a kolejność prac określają [etapy](#nadzór-prac-i-raportowanie).

| ID | Priorytet | Zależności | Kryterium odbioru | Bramka |
| --- | --- | --- | --- | --- |
| POC-01 | P0 | G0 | Oba urządzenia offline odtwarzają próbki, przewijają i wznawiają po restarcie | G1 |
| POC-02 | P0 | POC-01 | Poprawny czas w trzecim pliku, rozdział przez granicę pliku, wiarygodność pomiaru VBR | G1 |
| POC-03 | P0 | POC-02, ocena D-05 | Bezpośrednie parowanie bez NAS, odrzucenie ponownie użytego i wygasłego kodu, weryfikacja odłączenia | G2, G3 |
| POC-04 | P0 | POC-03 | Synchronizacja w obu kierunkach bez autostartu, ochrona aktywnego odbiorcy i zachowanie pozycji offline | G2, G4 |
| POC-05 | P0 | POC-04 | Transfer w obie strony, właściwa prędkość, brak drugiego startu i późnego wykonania po utracie ACK | G2, G4 |
| POC-06 | P0 | POC-01 | Wyniki dla pracy w tle, notcha, widżetu, wybudzania, kosztu wspólnego modułu i zużycia zasobów | G1, G4 |
| MVP-01 | P0 | POC-02 | Obie aplikacje importują lokalne źródła, obsługują korektę kolejności, wykluczenia, przerwanie i błędy odczytu | G1, G4 |
| MVP-02 | P0 | MVP-01 | Trwałe wydania, kopie, cykle, ścieżki i rozdziały. Migracja zachowuje powiązania i dane | G1, G4 |
| MVP-03 | P0 | MVP-02, POC-04 | Historia i cofanie działają także przy dwóch zmianach offline. Brak utraty celowego cofnięcia lub poprzedniego cyklu | G2, G4 |
| MVP-04 | P0 | MVP-03, MVP-08, POC-05 | Parowanie i wymiana bez NAS, spójność katalogu i ustawień, obie akcje w trzecim pliku, obsługa konfliktów i awarii | G2–G4 |
| MVP-07 | P0 | MVP-02 | Lista, stany, wyszukiwanie, serie, metadane, rozdziały, operacje zbiorcze i naprawa problemów | G5 |
| MVP-08 | P0 | MVP-02, POC-06 | Lokalny odtwarzacz na obu platformach, suwaki, prędkość, wznowienie, obsługa błędów i wyjść audio | G1, G4 |
| MVP-09 | P0 | MVP-04, MVP-08 | Lokalne sterowanie Androida, integracje Maca, próba wybudzenia, udokumentowane ograniczenia systemów | G4, G5 |
| MVP-10 | P0 | MVP-02, MVP-03 | Rotacja kopii, odtworzenie, import między platformami, migracja, brak miejsca i prywatność raportu | G3, G4 |
| MVP-11 | P0 | MVP-07, MVP-09, MVP-10 | Manualna regresja, stabilizacja, instalacja oraz weryfikacja zakresu P0 i błędów blokujących | G5 |
| MVP-05 | P1 | MVP-11 | Pilot zdalny w obu aplikacjach i sterowanie Makiem z blokady Androida | Po MVP |
| MVP-06 | P1 | MVP-11, D-06 | Opcjonalna usługa DS218+, działanie po restarcie, uzgadnianie po rozłączeniu, odwołanie dostępu i odtworzenie kopii | Po MVP |
| FUT-01 | P2 | MVP-06 | Osobna ocena katalogu NAS tylko do odczytu, dostępu i kosztów obsługi audio | Po MVP |
| FUT-02 | P2 | MVP-11 | Ponowna ocena pozostałych rozszerzeń przed włączeniem do zakresu | Po MVP |

## Plan PoC i testów ryzyka

Q12, Q87–Q101, Q134, Q139, Q155–Q167 · POC-01–POC-06, MVP-11 · G1–G5

### Formaty i obsługa mediów

Na obu docelowych urządzeniach sprawdzić lokalne M4B lub M4A AAC, MP3 VBR oraz WAV/PCM. Zapisać wyniki oddzielnie dla sprawdzonych kontenerów i kodeków. FLAC, Ogg i Opus pozostają do późniejszej walidacji. Użyć legalnie posiadanych próbek, odizolowanych danych i reprezentatywnej książki z co najmniej trzema plikami. Nie zakładać zgodności na podstawie rozszerzenia.

### Scenariusze odbioru

| Próba | Oczekiwany wynik |
| --- | --- |
| Restart offline, VBR, rozdział przecinający pliki, wielokrotne zmiany prędkości i skoki | Pozycja z dekodera zgodna z wyliczeniem, bez narastającego dryfu. Sprawdzić dokładnie 30 s, 5 min i 1 h przerwy oraz kolejne wznowienia. |
| Niepełne tagi, zmieniona kolejność, CUE, różne kopie o tym samym tytule, podmiana pliku | Bez cichego połączenia wydań, nieuzasadnionego globalnego czasu lub automatycznego transferu do innego nagrania |
| Start na czystych urządzeniach bez serwera, nieważny QR, odłączenie i wymiana telefonu lub Maca | Lokalny odsłuch działa, nieważne dane nie dają dostępu, nowa para odzyskuje dostępny stan bez kopiowania audio |
| **Synchronizuj** na aktywnym odbiorcy, cofnięcie offline i zmiany na obu urządzeniach | Ochrona sesji, obie pozycje w historii, brak autostartu. Sprawdzić obie strony i powrót do wcześniejszego miejsca. |
| Zanik Wi-Fi przed gotowością, po pauzie i po starcie, ACK utracony, opóźniony lub powielony | Przed pauzą źródło gra, po pauzie przy niepewności pozostaje zatrzymane. Bez podwójnego audio i wykonania po terminie. |
| Zablokowany Android, ograniczenie pracy w tle, zakończony proces, rozmowa, utrata słuchawek, uśpiony Mac | Wynik odpowiada rzeczywistemu stanowi. Sprawdzić powiadomienie, pauzę, wybudzenie oraz brak nieuprawnionego wznowienia. |
| Utrata uprawnień, przerwany import, pełny dysk, awaria zapisu, uszkodzona baza, starszy eksport | Brak cichej utraty danych i modyfikacji audio. Sprawdzić przywracanie dostępu, migrację, kopię i odtworzenie w obu kierunkach. |
| Restart NAS i zmiana drogi podczas transferu (po MVP) | Zachowane rewizje, odrzucone wygasłe polecenia, brak ponownego wykonania i przywrócenia usuniętych danych |

### Cele pomiarowe

Najpierw poprawne działanie, potem optymalizacja. Q155 nie ustanawia limitu czasu startu. Poniższe wartości są celami do pomiaru, a nie potwierdzonymi osiągami. Odchylenia opisać razem z wpływem na użytkownika.

| Obszar | Cel i warunki |
| --- | --- |
| Reakcja na polecenie | Od akcji do efektu przy załadowanej książce, lokalnie bez opóźnienia Bluetooth. Reakcja wizualna ≤ 50 ms, pauza ≤ 100 ms, wznowienie, skok o 15 s i zmiana prędkości ≤ 200 ms, rozdział ≤ 300 ms, inna książka ≤ 500 ms |
| Audio i pozycja | Dodatkowa przerwa między plikami < 50 ms. Rozdzielczość zapisu 1 ms. Wznowienie, przewijanie, rozdziały, synchronizacja identycznych kopii i transfer w granicach ±100 ms od zamierzonego miejsca po uwzględnieniu celowego cofania |
| Transfer | Przy gotowych urządzeniach i sprawnym LAN ≤ 2 s od kliknięcia do odtwarzania i ≤ 500 ms przerwy w dźwięku. Pierwszeństwo mają właściwa pozycja i jedno źródło dźwięku. |
| Awaria procesu | Przy sprawnym zapisie utrata do 5 s postępu po awarii. Osobno sprawdzić natychmiastowy zapis przy normalnym zatrzymaniu, przewinięciu i zamknięciu. |
| Biblioteka | Główny scenariusz 200 książek / 5 000 plików. Dodatkowo 20 / 500, 1 000 / 25 000 i obciążeniowo 5 000 / 100 000 |
| Energia | Docelowo do 10% więcej niż odtwarzacz referencyjny na tym samym sprzęcie, nagraniu, wyjściu i prędkości z uwzględnieniem błędu pomiaru. Godzinne próby z wygaszonym ekranem, Bluetooth, aktywną synchronizacją i niedostępnym partnerem oraz 8 h bezczynności. |
| RAM | Warunkowe budżety Android / macOS w MB, jeśli osiągalne. Bezczynność 100 / 120, słuchanie 150 / 180, biblioteka 200 / 250, import 300 / 400. Uwzględnić pamięć natywną i dekoder, sprawdzić narastanie zużycia. |
| CPU i GPU | Bez odświeżania niewidocznego UI, częstego odpytywania partnera i zbędnych aktualizacji liczników. Ciężkie operacje poza wątkiem interfejsu. |

**Manualne próby długotrwałe przed wydaniem (Q166)** obejmują minimum 12 h ciągłego słuchania, 72 h działania bez restartu, 500 operacji pauzy i wznowienia, 1 000 przewinięć, 100 transferów obejmujących oba kierunki, 100 cykli utraty i odzyskania połączenia oraz 30 uśpień i wybudzeń Maca. Kontrolować pozycję, dane, pamięć i energię.

## Bramki jakości

| Bramka | Warunek przejścia |
| --- | --- |
| G0 · Zakres | Potwierdzony zakres pierwszego wydania, modele i wersje systemów urządzeń testowych, legalne próbki i zgoda użytkownika na przejście do PoC |
| G1 · Media | Dowody odtwarzania offline, czasów dekodera, granic i wznowienia na obu urządzeniach, w tym w trzecim pliku |
| G2 · Protokół | Opisane i sprawdzone stany obu akcji, rewizje, konflikty, terminy, powtórzenia i ACK |
| G3 · Bezpieczeństwo | Ocenione zagrożenia, sprawdzone parowanie i odwołanie dostępu, minimalne uprawnienia, brak portów publicznych, prywatność eksportu i odtwarzanie kopii |
| G4 · Niezawodność | Sprawdzone scenariusze awarii i powrotu do działania bez podwójnego audio i cichej utraty postępu |
| G5 · Gotowość | G0–G4 i P0 spełnione, manualne próby i regresja na obu systemach, opisane ograniczenia sprzętu i systemów, brak błędów blokujących |

**Wydanie blokują** znane powtarzalne przypadki utraty zapisanego postępu, uszkodzenia bazy, zmiany lub usunięcia audio przez aplikację, użycia niewłaściwego wydania, podwójnego dźwięku przy transferze, startu po wygaśnięciu, braku lokalnego słuchania bez sieci, regularne awarie i narastające wycieki pamięci. Brak wybudzania Maca w określonej konfiguracji nie blokuje MVP, jeżeli ograniczenie jest widoczne i telefon bezpiecznie kontynuuje słuchanie.

## Rejestr decyzji i pytań

### Rozstrzygnięte rozbieżności

| Temat | Obowiązujące rozstrzygnięcie | Wpływ |
| --- | --- | --- |
| D-02 · NAS | Q135–Q137 i Q145–Q146 zastępują wcześniejszy wymóg koordynatora i wątpliwości po Q114 i Q125. Q148 uwzględnia wyjątek Q146 B. | POC-03–POC-05 i MVP-04 bez NAS. MVP-06 po wydaniu. |
| D-04 · Pauza źródła | Q87–Q94 i Q100–Q101 wymagają gotowości odbiorcy przed pauzą, bez rutynowego drugiego kliknięcia. | POC-05, G4 |
| D-13 · Czas MP3 | Własny indeks ramek, budowany przy imporcie i powiązany ze skrótem pliku, wyznacza długość na obu urządzeniach i przewijanie na Androidzie. Na Macu przewija AVFoundation, a indeks wyznacza koniec pliku. Zatwierdzone 25 grudnia 2026 po [pomiarach](poc/RAPORT.md#krok-12--formaty--25-grudnia-2026). | POC-02, MVP-01, G1 |
| D-09 · Powiadomienie | Powiadomienie przejęcia jest ważne 60 s. Termin sprawdza aplikacja, bo Android pozwala uruchomić dźwięk także znacznie później. Zatwierdzone 26 grudnia 2026 po [pomiarach](poc/RAPORT.md#krok-13--osiągalność-telefonu-i-wybudzanie-maca--wykonany-na-pixelu-9-i-macbooku). | POC-05, MVP-09 |
| D-11 · Osiągalność telefonu | Po przeniesieniu słuchania na Maca telefon utrzymuje połączenie do końca tej sesji i pokazuje ciche powiadomienie „Gra na Macu · Przejmij”. Poza sesją jest niedostępny do otwarcia aplikacji, a Mac pokazuje to wprost. Zatwierdzone 26 grudnia 2026. Sesja trwa jeszcze 10 min po pauzie (K-7, 31 grudnia 2026). | POC-05, MVP-04, MVP-09 |
| D-14 · Zamknięta pokrywa | Mac z zamkniętą pokrywą i bez monitora zewnętrznego nie przyjmuje transferu, bo dźwięk cichnie po około 10 s. Telefon gra dalej i pokazuje przyczynę. Zamknięcie pokrywy podczas słuchania bez monitora zewnętrznego powoduje pauzę i zapis pozycji. Zatwierdzone 26 grudnia 2026. | POC-05, MVP-09 |
| D-12 · Podpis i instalacja | PoC zostaje przy podpisie ad hoc, bez konta Apple. Wersja użytkowa na Maca dostaje jeden własny, stały certyfikat, a aplikacja na Androida jeden stały klucz i instalację przez `adb`. Kopie certyfikatu i klucza leżą poza komputerem. Zatwierdzone 31 grudnia 2026 po [próbach](poc/RAPORT.md#krok-19--notch-widżet-energia-i-pamięć--wykonany-na-macbooku-i-pixelu-9). Przed MVP-11 sprawdzić, czy własny certyfikat kończy ponowne pytania filtra sieciowego po aktualizacji. | POC-06, MVP-09, MVP-11 |
| D-03 · Różne pliki | Pozycja przenosi się automatycznie tylko między identycznymi plikami w zgodnej kolejności. Inny skrót, podział, kolejność lub transkodowanie wstrzymuje przenoszenie także po ręcznym powiązaniu, bez szacowania miejsca. Aplikacja pokazuje pozycję drugiego urządzenia jako informację. Potwierdzone 26 grudnia 2026. Różny łączny czas przy tych samych skrótach nie wstrzymuje przenoszenia, bo może wynikać z innego pomiaru. Uzupełnione 27 grudnia 2026. | POC-04, G2 |
| D-05 · Zaufanie | TLS z wzajemnym uwierzytelnieniem i kluczami zapamiętanymi przy parowaniu. Zastępuje Q107 i Q121. Zatwierdzone 26 grudnia 2026. Działa między Pixelem 9 a MacBookiem Pro i Makiem Pro z macOS 14 bez Secure Enclave, który nie jest fabrycznym Makiem z Intelem. Mac z Secure Enclave szyfruje nim plik z kluczem, a Mac bez niego trzyma klucz w zwykłym pliku dostępnym tylko dla konta użytkownika i poza kopią Time Machine. Nowy sposób zapisu sprawdzono na obu komputerach. Uzupełnione 31 grudnia 2026 po [próbach](poc/RAPORT.md#mac-pro-z-macos-14--31-grudnia-2026). | POC-03, G3 |
| D-08 · Sesja, remis i cykle | Gdy po połączeniu grają oba urządzenia, Mac automatycznie pauzuje. Przy równym najdalszym postępie z różnymi miejscami albo rozbieżnych cyklach po niezależnych zmianach aplikacja zawsze pyta i do odpowiedzi niczego nie zmienia. Zatwierdzone 26 grudnia 2026. | POC-04, MVP-03, G2 |
| D-01 · Stos | Dwie aplikacje natywne: Kotlin, Compose i Media3 oraz Swift, SwiftUI, AppKit i AVFoundation. Bez Fluttera. Zatwierdzone 31 grudnia 2026 po [porównaniu](architektura/ARCHITEKTURA.md#wybór-stosu). | Etapy 4–9 |
| D-07 · Duży skok | Skok jest duży, gdy ląduje ponad 5 min za najdalszym postępem. Kolejne skoki liczą się łącznie. Po dużym skoku w ostatnie 30 s koniec pliku nie kończy książki. [Szczegóły](architektura/DANE.md#duży-skok-d-07). Zatwierdzone 31 grudnia 2026. | MVP-03, G4 |
| D-10 · Eksport i starszy import | Eksport to jeden plik SQLite bez danych lokalnych. Import porównuje rewizje, pokazuje podgląd i pyta o niezależne zmiany słuchania. Usunięte książki są na osobnej liście. [Szczegóły](architektura/DANE.md#eksport-i-import). Zatwierdzone 31 grudnia 2026. | MVP-04, MVP-10, G4 |
| D-15 · Baza | SQLite z jednym wyłącznym połączeniem i tymi samymi plikami SQL na obu urządzeniach. [Powody i pomiary](architektura/ARCHITEKTURA.md#baza-danych). Zatwierdzone 31 grudnia 2026. | MVP-02, MVP-10 |
| D-16 · Uzgadnianie katalogu | Po niezależnych zmianach tego samego pola obowiązuje telefon. Usunięcie nie kasuje książki, której drugie urządzenie ma pliki lub nowsze słuchanie. [Szczegóły](architektura/DANE.md#uzgadnianie-wspólnych-danych). Zatwierdzone 31 grudnia 2026. | MVP-04, G2 |
| D-17 · Dane PoC | Nie przechodzą do produktu. Miejsce w bieżącej książce użytkownik ustawia ręcznie. Zatwierdzone 31 grudnia 2026. | MVP-02 |
| Pilot a lokalne sterowanie | Q6, Q72–Q74, Q98–Q99 rozdzielają lokalne przyciski i funkcję pilota. | MVP-09 w P0, MVP-05 po wydaniu |
| Częściowe wersje a pełne wydanie | Q147 wyjaśnia Q138 i Q141. Etapy dostarczają wersje testowe. Q142 daje pierwszeństwo transferowi przed rozbudową biblioteki. | MVP-11, G5 |
| Historia i kopie | Q38–Q40 i Q123 określają usunięcie danych. Q178–Q181 dotyczą kopii lokalnych, Q124 przyszłego NAS. | MVP-03, MVP-10, później MVP-06 |
| Zakres importu i listy | Q188 dotyczy decyzji przy imporcie, Q44 wyklucza późniejszy ręczny podział. Q191 przyjmuje ograniczony zakres. Q192 i Q194 odrzucają opisy i generowanie okładek, Q201 wybiera ikonę. Q208–Q209 potwierdzają odroczenie ulubionych i kolekcji. | MVP-01, MVP-07, FUT-02 |

### Otwarte przypadki biznesowe

Brak. Ostatnie, D-07 i D-10, użytkownik rozstrzygnął 31 grudnia 2026.

### Weryfikacja techniczna i bezpieczeństwo

| ID | Co ustalić | Kiedy |
| --- | --- | --- |
| D-06 | DSM, Container Manager, pamięć, CPU, trwałość i koszt usługi na DS218+ | Dopiero przed MVP-06 |
| D-09 | Wybudzanie Maca Pro przez kabel i Wi-Fi oraz MacBooka po wielogodzinnym śnie. Termin powiadomienia jest rozstrzygnięty. | POC-05, POC-06, G4 |

## Nadzór prac i raportowanie

Q127, Q130–Q134, Q138–Q154 · G0–G5

Agent działa samodzielnie w ramach zatwierdzonego etapu. **Przejście do następnego etapu zatwierdza użytkownik** na podstawie wyników. Jakość ma pierwszeństwo przed terminem.

| Etap | Rezultat |
| --- | --- |
| 0 | Specyfikacja i G0. Zakończony 25 grudnia 2026. |
| 1 | PoC na obu platformach, w tym komunikacja bezpośrednia i ryzyka systemowe. Wyniki stanowią podstawę wyboru architektury. |
| 2 | Dokumentacja funkcjonalna i techniczna przed implementacją. Uzasadniony wybór stosu, model i migracje danych, kontrakty, awarie, kryteria odbioru, testy i zależności. |
| 3 | [Interaktywne makiety Androida i macOS](makiety/index.html) są źródłem prawdy dla układu ekranów, nawigacji i prezentacji stanów. Obejmują odtwarzacz, bibliotekę, szczegóły, rozdziały, ustawienia, parowanie, obie akcje między urządzeniami, miniodtwarzacz i notch. Przepływy zaakceptowane 31 grudnia 2026. |
| 4–5 | Najpierw Android, potem macOS. Wersje testowe z lokalnym importem, podstawową biblioteką, rozdziałami z plików, wznowieniem, prędkością, nawigacją, tłem i sterowaniem systemowym. |
| 6–7 | Parowanie i synchronizacja, następnie transfer w obu kierunkach |
| 8–9 | Kompletna biblioteka i ochrona danych, następnie pełne integracje systemowe |
| 10–11 | Stabilizacja, pomiary, optymalizacja, manualne próby i wydanie po G5 |
| Po wydaniu | Opcjonalne rozszerzenia według osobnej decyzji |

Każde zadanie wymaga kompletnej realizacji, sprawdzenia kryteriów, wpływu na istniejące funkcje i odpowiednich awarii. Dla zmian zachowania urządzeń konieczna jest weryfikacja na docelowym sprzęcie. Uaktualniać zmienione wymagania i decyzje. Zachować w repozytorium stan prac, zależności, znane ograniczenia i wyniki. Dodać instrukcje uruchomienia i testów wraz z pierwszą działającą wersją.

### Szablon raportu

```text
Data, etap i status
ID zadania, bramka i zależności
Cel, zakres i wynik
Urządzenia, systemy, wersje aplikacji, próbki i warunki LAN
Kroki odtworzenia, testy pozytywne i awaryjne
Wynik negatywnej próby przy zmianach danych lub synchronizacji
Dowód (log, pomiar, zrzut lub powtarzalna instrukcja)
Ograniczenia, ryzyko i wpływ na decyzje oraz backlog
Następny krok i stan akceptacji etapu
```

## Konkurencja i wyróżnik

To porównanie wynika z dokumentacji i zgłoszeń, nie z własnych testów na urządzeniach.

- [LibroPlayer](https://www.libroplayer.com/) opisuje połączenie Android–Mac w LAN przez QR oraz synchronizację postępu. Jest punktem odniesienia dla prostoty parowania, nie dowodem zgodności z wymaganiami projektu.
- [CrisperPlayer](https://github.com/CrispStrobe/crisperplayer/blob/master/docs/CLOUD_SYNC.md) opisuje lokalne kopie, szyfrowany folder, SHA-256 i akcję synchronizacji, a dla otwartej książki wskazuje potrzebę potwierdzenia.
- [Audiobookshelf](https://audiobookshelf.org/docs/documentation/introduction/) jest punktem odniesienia dla serwera biblioteki. Jego model serwerowy jest szerszy od MVP.
- [Audiobook Librarian Lite](https://www.ablibrarian.com/lite-server) jest oznaczony jako alfa i skupia się na danych, więc nie stanowi podstawy dla produkcyjnego odtwarzania.
- [Zgłoszenie Audiobookshelf #3213](https://github.com/advplyr/audiobookshelf/issues/3213) dotyczy przycisku kontynuacji. [Zgłoszenie BookPlayer #1731](https://github.com/TortugaPower/BookPlayer/issues/1731) prosi o eksport pozycji. [Dyskusja Reddit](https://www.reddit.com/r/audiobooks/comments/1hm641g/) dotyczy rzeczywiście używanego połączenia Android–Mac.

Wyróżnikiem planowanej aplikacji ma być lokalność bez DRM, jawne rozróżnienie kopii i wydania, bezpieczne dwa tryby zdalnej akcji oraz udokumentowane zachowanie przy braku ACK. To teza projektowa do sprawdzenia z użytkownikiem, a nie udowodniona przewaga rynkowa.

## Źródła

Poniższe odnośniki są źródłami wejściowymi podanymi w zleceniu. Wnioski w dokumencie są analizą dokumentacji, a nie wynikiem własnych testów.

- [LibroPlayer](https://www.libroplayer.com/)
- [CrisperPlayer synchronizacja](https://github.com/CrispStrobe/crisperplayer/blob/master/docs/CLOUD_SYNC.md)
- [Audiobookshelf introduction](https://audiobookshelf.org/docs/documentation/introduction/)
- [Audiobook Librarian Lite Server](https://www.ablibrarian.com/lite-server)
- [Audiobook Librarian Lite repository](https://github.com/Generation-i-Systems/audiobook-librarian-lite)
- [Audiobookshelf issue 3213](https://github.com/advplyr/audiobookshelf/issues/3213)
- [BookPlayer issue 1731](https://github.com/TortugaPower/BookPlayer/issues/1731)
- [Dyskusja społeczności audiobooks](https://www.reddit.com/r/audiobooks/comments/1hm641g/)
- [Android Media3 mobile surfaces](https://developer.android.com/media/implement/surfaces/mobile)
- [Android Media3 background playback](https://developer.android.com/media/media3/session/background-playback)
- [Android 17 background audio changes](https://developer.android.com/about/versions/17/changes/bg-audio)
- [ExoPlayer troubleshooting](https://developer.android.com/media/media3/exoplayer/troubleshooting)
- [ExoPlayer supported formats](https://developer.android.com/media/media3/exoplayer/supported-formats)
- [Apple AVPlayer](https://developer.apple.com/documentation/avfoundation/avplayer)
- [Synology Container Manager](https://www.synology.com/en-global/dsm/packages/ContainerManager)
