# Dane, uzgadnianie katalogu i eksport

**Etap 2 · MVP-02, MVP-03, MVP-04, MVP-10 · G2–G4 · zatwierdzone 31 grudnia 2026 (D-07, D-10, D-15, D-16).** Uzupełnia [architekturę](ARCHITEKTURA.md) i [kontrakt](../poc/KONTRAKT.md). Kolumny i warunki zawiera [schemat](migracje/0001.sql), którego ten dokument nie powtarza.

## Model

```text
source ─< file ── copy_file >── copy >── edition ─< track
                                            │
             listening ── cycle ─< history ─┤
          chapter, chapter_edit, override ──┘        removal, setting, cover
```

| Zasada | Skutek |
| --- | --- |
| Jednostką jest wydanie. Książka jako utwór nie ma tabeli, bo MVP nie łączy różnych nagrań. | Dwa nagrania tego samego tytułu to dwa wpisy z własnym postępem. |
| Miejsce wskazuje ścieżkę i czas w pliku. Czas globalny jest zawsze wyliczany. | Zmiana kolejności lub poprawiona długość nie przesuwa miejsca. |
| Klucze obce łączą ścieżkę z jej wydaniem. | Baza odrzuca miejsce w pliku innej książki. |
| Wartości z plików i ręczne korekty są osobno. | **Przywróć dane z plików** usuwa tylko korektę. |
| Dane wspólne i lokalne są w osobnych tabelach. | Ścieżki dostępu nie mogą trafić do eksportu przez przeoczenie. |
| Usunięcie kopii lub źródła nie rusza wydania. Usuwa je tylko potwierdzona akcja użytkownika. | Utrata dostępu nie kasuje postępu. |

**Status** nie jest zapisywany, bo wynika z danych: **Ukończona**, gdy bieżący cykl ma datę końca, **Odłożona** według korekty `shelved`, **Nierozpoczęta** bez postępu, w pozostałych przypadkach **W trakcie**. Tak samo powstaje **Wymaga uwagi**: ze stanów plików, źródeł i otwartych pytań.

**Wyszukiwanie i sortowanie** działają w pamięci na liście wydań. Polskiego porządku i pomijania znaków diakrytycznych SQLite nie zapewnia, a przy docelowej wielkości biblioteki indeks nie jest potrzebny.

### Tożsamość

| Nazwa | Co to jest | Kiedy się zmienia |
| --- | --- | --- |
| `uid` wydania | SHA-256 **posortowanych** skrótów plików z pierwszego pełnego rozpoznania | Nigdy przy zmianie kolejności, dodaniu lub podmianie pliku |
| Odcisk kopii | SHA-256 skrótów w **bieżącej kolejności**, jak w kontrakcie | Przy każdej zmianie plików lub kolejności |

Dwa urządzenia, które bez połączenia zaimportują te same pliki, nadadzą więc to samo `uid`, nawet gdy ustalą inną kolejność. Pozycję nadal przenosi wyłącznie zgodny odcisk (D-03).

- Ten sam odcisk przy różnych `uid` oznacza to samo wydanie, na przykład gdy jedno urządzenie najpierw miało niepełny folder. Mac przyjmuje `uid` telefonu. Gdy urządzenie zna już to wydanie z katalogu drugiego, łączy z nim swój wpis, gdy tylko ma komplet plików. Porzucone `uid` staje się usunięciem, żeby nie zostało na drugim urządzeniu jako książka bez plików.
- `uid` przeżywa podmianę pliku, więc o scaleniu dwóch wpisów na jednym urządzeniu decydują tylko bieżące skróty. Scalenie przenosi cykle, ukończenia i historię obu wpisów.
- Gdy obliczone `uid` ma już książka z podmienionymi plikami, nowa dostaje jego skrót. Gdy pod tym `uid` telefon ma pliki tej nowej, Mac zamienia nazwy obu książek.
- Ręczne powiązanie różnych nagrań to pole `linked`. Pozwala pokazać miejsce z drugiego urządzenia, ale go nie przenosi (D-03).
- Wydanie bez kompletu skrótów nie ma `uid`. Działa lokalnie, a eksport i synchronizacja je pomijają i to pokazują.

### Duży skok (D-07)

- Skok jest duży, gdy ląduje **ponad 5 min za najdalszym postępem**. Największy krok przewijania to 180 s, więc pojedyncze naciśnięcie nigdy nie jest dużym skokiem.
- Kolejne skoki liczą się łącznie, dopóki użytkownik nie posłucha 30 s bez przerwy.
- Po dużym skoku najdalszy postęp zmienia się po 30 s słuchania albo po akceptacji. Po małym skoku postęp obejmuje nowe miejsce od razu po rozpoczęciu słuchania.
- Po dużym skoku w ostatnie 30 s koniec pliku nie kończy książki. Aplikacja pyta, czy oznaczyć ją jako ukończoną.

PoC wymaga 30 s po każdym skoku poza postęp. W produkcie regułę określa [`progress.json`](../shared-cases/progress.json).

## Uzgadnianie wspólnych danych

Bieżące miejsce, cykl i prędkość nadal uzgadnia `STATE` według [kontraktu](../poc/KONTRAKT.md#stan-i-rewizje). Domyślna prędkość inna niż 1,0× liczy się przy imporcie jako własna zmiana, bo różnych prędkości bez rewizji nie dałoby się uzgodnić. Ten rozdział obejmuje resztę: katalog, okładki, korekty, rozdziały, zakończone cykle, historię, ustawienia i usunięcia.

### Przebieg

Każda zmiana wspólnego rekordu dostaje następny lokalny numer `seq`. **Odbiorca** pamięta ostatni przyjęty numer każdej instalacji i zapisuje go w tej samej transakcji co dane. Nadawca nie musi więc wiedzieć, co dotarło, a odtworzona starsza kopia sama poprosi o brakujące zmiany.

1. `HELLO` podaje identyfikator instalacji i ostatnie numery przyjęte od każdej instalacji drugiej strony, bo telefon wysyła go, zanim pozna instalację Maca. Dla nieznanej instalacji numerem jest zero.
2. Każda strona wysyła w `SHARED` rekordy z wyższym numerem, porcjami do 512 kB, najpierw wydania. Następną porcję wysyła po `SHARED_ACK`, czyli po trwałym zapisie.
3. Tylko ostatnia porcja podaje nowy numer oraz ten, od którego zaczęła się seria. Po zerwaniu seria zaczyna się od początku, a powtórzone rekordy mają równe rewizje i niczego nie zmieniają.
4. Brakujące okładki odbiorca pobiera pojedynczo przez `COVER_GET` i `COVER`, zanim zapisze i potwierdzi porcję. Pobrane zostają po zerwaniu połączenia.
5. Dopiero potem urządzenia wymieniają `STATE`, bo odcisk musi już uwzględniać wspólną kolejność. Stan wysyła strona, która ma potwierdzoną ostatnią własną porcję i zapisaną ostatnią cudzą.

Pierwsza seria w połączeniu podaje też, które książki nadawca może teraz odtworzyć. Później idą tylko zmiany dostępności. Dostępność nie ma numeru, bo odbiorca poznaje ją w każdym połączeniu od nowa.

W trakcie połączenia zmiany idą od razu tym samym komunikatem. Rozmiar wiadomości, sprawdzanie zakresów i brak ścieżek dostępu obowiązują jak w kontrakcie. Lista plików zawiera skrót, długość i rozmiar, bez nazw. Rekord wydania podaje też rewizję słuchania, potrzebną do oceny [usunięcia](#usunięcie-książki). Okładka ma najwyżej 500 kB.

Rozdział, cykl lub wpis historii wskazujący plik, którego odbiorca nie ma na liście, zostaje pominięty. Gdy lista plików wydania się zmieni albo drugie urządzenie rozpocznie nowy cykl, urządzenie zeruje przyjęty numer i przy następnym połączeniu dostaje wszystko od nowa. Bez tego data ukończenia poprzedniego cyklu, pominięta, dopóki był bieżący, nie dotarłaby nigdy. Seria, która zaczęła się przed wyzerowaniem, nie ustawia już numeru. Odwrotnie działa to samo: gdy książka odzyska komplet skrótów albo zostanie mimo usunięcia, wszystkie jej rekordy dostają nowe numery.

### Reguły

Rekordy z rewizją porównuje się jak pozycje. Zmiana jednostronna przechodzi zawsze. O niezależnych zmianach decyduje tylko Mac, który zwiększa własny licznik i odsyła wynik. Telefon pomija niezależny rekord z Maca, bo wynik dostanie z nowym numerem.

| Rekord | Niezależne zmiany po obu stronach |
| --- | --- |
| Pole metadanych, okładka, **Odłożona**, ustawienie | Osobne pola łączą się bez konfliktu. W tym samym polu obowiązuje wartość z telefonu, tak jak prędkość w K-4. |
| Rozdział | Osobne rozdziały łączą się. W tym samym obowiązuje telefon, ale edycja wygrywa z usunięciem. |
| Kolejność ścieżek | Uzgadnia się tylko przy tym samym zestawie skrótów. Obowiązuje telefon, także gdy automatyczny import ustalił różną kolejność i obie rewizje są puste. Miejsca zostają przy swoich plikach. Przy innym zestawie każde urządzenie z kopią zachowuje własną listę, a pozycji pilnuje D-03. |
| Zakończone cykle | Suma. Zakończony cykl się nie zmienia. Gdy drugie urządzenie wróci przez **Cofnij** do cyklu, o którym tutaj wiadomo więcej, zostaje większy postęp i data ukończenia, a wynik wraca jako nowa zmiana. |
| Historia | Suma wpisów. Wpis zostaje przy swojej książce, dopóki ona tu istnieje, także gdy drugie urządzenie scaliło ją z inną. **Cofnij** oznacza wpis jako użyty, a oznaczenia nie da się zdjąć. Wpisy starsze niż 90 dni każda strona usuwa sama. |
| Dane odczytane z plików | Nie ma konfliktu: urządzenie z kopią używa własnych, urządzenie bez kopii otrzymanych. Gdy własne pliki nie mają rozdziałów, na przykład z braku CUE, używa otrzymanych. |
| Dostępność | Każde urządzenie podaje tylko własną. |

**Zmiana wobec wersji 1 kontraktu.** Skoro historia jest wspólna, zastąpione miejsce zapisuje urządzenie, które je zmieniło, a odbiorca zmiany jednostronnej już go nie dopisuje. Autor zawsze zna to miejsce, bo inaczej zmiana nie byłaby jednostronna. Miejsce przegrane w konflikcie nadal zapisuje strona, która je traci. Gdy telefon zacznie grać, zanim dostanie wynik z miejscem Maca, zostaje przy swoim i sam zapisuje miejsce Maca, bo tylko on o tym wie.

### Usunięcie książki

Trwałe usunięcie jest dostępne, gdy to urządzenie nie ma żadnej kopii, a drugie nie zgłasza własnej. Wpis w `removal` przejmuje rewizję słuchania ze zwiększonym licznikiem.

| Stan u odbiorcy | Wynik |
| --- | --- |
| Brak kopii, a jego rewizja jest objęta usunięciem | Usuwa dane książki i zapamiętuje usunięcie |
| Ma kopię, także chwilowo niedostępną | Zachowuje książkę i zwiększa licznik. Książka wraca do katalogu urządzenia, które ją usunęło. |
| Słuchał niezależnie od usunięcia | Tak samo |

Wpis pozostaje bezterminowo, żeby stara kopia lub eksport nie przywróciły książki po cichu. Ponowny import tych samych plików zaczyna od rewizji usunięcia, więc jest od niej nowszy.

### Zmiany w komunikatach

Produkt zaczyna od wersji 2 protokołu. Nie łączy się z aplikacjami PoC.

| Komunikat | Zmiana |
| --- | --- |
| `HELLO` | Identyfikator instalacji i numery przyjęte od drugiej strony |
| `STATE` | `uid` wydania obok odcisku kopii, data ukończenia bieżącego cyklu |
| `SHARED`, `SHARED_ACK`, `COVER_GET`, `COVER` | Nowe. Okładka idzie w Base64. |
| `REFUSED` | `CHECKING` oznacza, że odbiorca czyta jeszcze pliki tej książki |
| `PREPARE` | Odbiorca sam otwiera wskazane wydanie. Znika ograniczenie do książki już otwartej. Miejsce poprzedniej zapisuje. |

Po odłączeniu urządzenia książki znane tylko z niego zostają w swoim widoku i można je usunąć bez jego zgody.

## Kopie lokalne

- `VACUUM INTO` do nowego pliku, `quick_check`, dopiero potem zmiana nazwy i usunięcie najstarszej z trzech. Nieudana kopia nie zastępuje poprzedniej.
- Raz na 24 godziny przy pracującej aplikacji, bez budzenia urządzenia. Przed każdą migracją dodatkowa, poza rotacją.
- Kopia zawiera całą bazę z okładkami. Nie zawiera audio, kluczy ani danych pary.
- **Ograniczenie Androida.** Odinstalowanie aplikacji lub utrata klucza podpisu kasuje też kopie. Chroni przed tym drugie urządzenie albo eksport zapisany poza aplikacją. Kopia systemowa Androida pozostaje wyłączona, bo wysyłałaby dane do chmury.
- Przywrócenie zamienia plik bazy przy zamkniętym połączeniu. Dotychczasowy zostaje obok.

## Migracje

1. Sprawdzić `user_version`. Nowszej bazy nie otwierać.
2. Wykonać i sprawdzić kopię.
3. W jednej transakcji wykonać kolejne pliki z `migracje/`, a potem `foreign_key_check` oraz porównanie liczby wydań, miejsc i wpisów historii z wartościami sprzed migracji.
4. Zatwierdzić albo wycofać całość.

Scalonego pliku migracji nie zmieniać. Przebudowa tabeli wymaga [wyłączenia kluczy obcych przed transakcją](https://sqlite.org/lang_altertable.html#otheralter). Od schematu 2 w repozytorium zostaje mała baza testowa każdej wydanej wersji, a oba programy migrują ją w testach. Powrót do starszej aplikacji zawsze oznacza przywrócenie kopii sprzed migracji.

## Eksport i import

**Eksport to baza SQLite z tym samym schematem**, w której wypełniono tylko tabele wspólne. Robi to [`eksport.sql`](eksport.sql) na obu urządzeniach. Osobny format wymagałby drugiego opisu danych i drugiego zestawu migracji. Paczka ZIP wymagałaby na Macu dodatkowej biblioteki.

Nowa tabela jest domyślnie lokalna. Trafia do eksportu dopiero po dopisaniu jej do tego pliku. Eksport nie zawiera audio, ścieżek dostępu, kluczy ani danych pary. Zawiera tytuły i postęp bez szyfrowania, o czym aplikacja informuje przed zapisem. Tytułem bywa nazwa folderu, gdy pliki nie mają tagów.

### Starszy eksport i nowsza biblioteka (D-10)

1. Pracować na tymczasowej kopii pliku. Sprawdzić wersję, spójność i to, że schemat jest dokładnie taki jak wydany, bez obcych wyzwalaczy i widoków. Starszą wersję zmigrować, nowszą odrzucić z prośbą o aktualizację.
2. Porównać rewizje jak przy połączeniu z drugim urządzeniem i pokazać podgląd.
3. Po akceptacji wykonać kopię bazy i wprowadzić wszystko jedną transakcją.

| W pliku | Wynik |
| --- | --- |
| Książka lub rekord, których nie ma | Dodać |
| Nowsza rewizja | Przyjąć |
| Starsza lub równa | Pominąć |
| Niezależna zmiana słuchania | Zapytać o każdą książkę. Niewybrane miejsce trafia do historii. |
| Niezależna zmiana metadanych, rozdziałów lub kolejności | Domyślnie zachować obecną. W podglądzie można wybrać wartość z pliku dla całej książki. |
| Książka usunięta później na tym urządzeniu | Osobna lista, domyślnie niezaznaczona. Zaznaczenie przywraca ją z rewizją nowszą od usunięcia. |
| Usunięcie zapisane w pliku | Nie usuwać. Pokazać jako informację. |

Import nigdy nie rozstrzyga niezależnych zmian za użytkownika, bo w przeciwieństwie do synchronizacji plik mógł powstać dawno. Po imporcie na nowym urządzeniu aplikacja prosi o wskazanie folderów i dopasowuje pliki po skrótach.

## Co sprawdzono

`architektura/sprawdz-schemat.sh`, 31 grudnia 2026, na SQLite 3.54.0 z macOS 27.2.1 oraz na 3.43.2 i 3.39.4 zbudowanych ze źródeł. Mac Pro z macOS 14.6.1 ma w systemie 3.43.2, ale schematu na nim nie uruchomiono. Schemat wczytał się też przez sterownik AndroidX 2.7.1 na komputerze i przez GRDB 7.12.1.

- **Próby negatywne.** Baza odrzuca miejsce i plik z innego wydania, nieistniejący cykl, złą prędkość, długość bez źródła czasu oraz usunięcie pliku, na który wskazuje miejsce. Przerwana migracja nie zostawia śladu.
- **Zachowanie danych.** Zmiana kolejności, usunięcie kopii i usunięcie źródła nie zmieniają miejsca. Potwierdzone usunięcie czyści wszystkie powiązane tabele.
- **Błędy znalezione przez sprawdzian.** Na 3.39.4 zwykłe pytanie o konflikt nie dawało się zapisać, bo starszy SQLite inaczej traktuje `json_valid(NULL)`. Poprawiono.
- **Eksport.** W pliku nie ma lokalnych ścieżek, a po celowym dopisaniu tabeli źródeł sprawdzian to wykrywa.

**Uzgadnianie** katalogu, usuwanie i historię sprawdzają od 2 stycznia 2027 próby między kodem obu aplikacji oraz wspólne przypadki `records.json`, `removals.json` i `track-order.json`. **Nie sprawdzono** importu eksportu, który należy do etapu 8, ani niczego z tego na Macu Pro.
