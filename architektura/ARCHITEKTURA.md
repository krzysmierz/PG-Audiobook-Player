# Architektura

**Etap 2 · D-01, D-15 · wejście do G2 · zatwierdzona 31 grudnia 2026.** Wymagania i decyzje określa [README](../README.md#rejestr-decyzji-i-pytań), pojęcia [słownik](../GLOSSARY.md). Model danych, uzgadnianie katalogu i eksport opisuje [DANE.md](DANE.md), połączenie, pozycje i przenoszenie słuchania [kontrakt](../poc/KONTRAKT.md), a pomiary [raport PoC](../poc/RAPORT.md).

## Czego etap 1 nie rozstrzygnął

Użytkownik otworzył etap 2 przed zamknięciem tych prób. Żadna nie blokuje projektu, ale każda może zmienić wskazaną część.

| Brakuje | Może zmienić | Najpóźniej |
| --- | --- | --- |
| Reszta POC-05 na Pixelu 9: powiadomienie z prośbą o dotknięcie, Doze, zanik Wi-Fi, słyszalna przerwa, **Wybudź i przenieś**. Pierwsze przeniesienia w obie strony, także przy zablokowanym ekranie, [się udały](../poc/RAPORT.md#pixel-9-i-mac-pro). | Przebieg przeniesienia, K-7. Bez tego G2 pozostaje otwarta. | Przed etapem 7 |
| Rzeczywiste MP3 VBR i M4B lub M4A z rozdziałami | D-13, odczyt rozdziałów, G1 | Przed odbiorem etapu 4 |
| Mac Pro z macOS 14: paczka z Xcode 27.3, widżet, miniodtwarzacz, wybudzanie. Formaty, TLS i klucz [sprawdzono](../poc/RAPORT.md#mac-pro-z-macos-14--31-grudnia-2026), ale ten komputer nie jest fabrycznym Makiem z Intelem. | D-09, G1 i G3 | Przed odbiorem etapu 5 |

## Wybór stosu

| Kryterium | Natywnie | Flutter z adapterami natywnymi |
| --- | --- | --- |
| Mac Pro z Intelem i macOS 14 | Xcode 27.3 nadal buduje aplikację uniwersalną | [Wycofuje obsługę Maców z Intelem](https://docs.flutter.dev/reference/supported-platforms) |
| Dokładność MP3 (D-13) | Własny ekstraktor Media3 i koniec pliku w AVFoundation, sprawdzone w PoC | Ten sam kod natywny za dodatkową warstwą |
| Integracje systemowe | Notch, widżet i słuchanie w tle działają w PoC. Pokrywa, uśpienie i powiadomienia mają kod bez prób na urządzeniach, a paska menu jeszcze nie ma. | Ten sam kod natywny za dodatkową warstwą |
| TLS z kluczem w Android Keystore i Secure Enclave, a bez niej w pliku | Działa w PoC | Ten sam kod natywny |
| Pamięć na Macu podczas słuchania | 34–38 MB, cel 180 MB | Nie mierzono |
| Powielony kod | Reguły w dwóch językach: 1 096 z 5 049 wierszy na Androidzie i 1 239 z 4 757 na Macu | Reguły i większość ekranów raz |

**Wniosek.** Flutter oszczędziłby reguły, czyli około jednej czwartej kodu, i ekrany, które i tak mają być różne na telefonie i Macu. Trudna część pozostałaby natywna, a jeden z dwóch docelowych Maców straciłby wsparcie. Zgodności reguł pilnują wspólne przypadki JSON. Kotlin Multiplatform odpadł [wcześniej](../README.md#architektura-do-walidacji) z tego samego powodu co Flutter.

To porównanie dokumentacji z wynikami natywnego PoC. Wersji we Flutterze nie zbudowano.

| Obszar | Android | macOS |
| --- | --- | --- |
| Interfejs | Compose, Material 3 | SwiftUI, AppKit dla panelu przy notchu i paska menu |
| Dźwięk i sesja systemowa | Media3 z własnym ekstraktorem MP3 | AVFoundation, MediaPlayer dla klawiszy multimedialnych |
| Baza | `androidx.sqlite` ze sterownikiem dołączanym | GRDB z systemowym SQLite |
| Połączenie | OkHttp, `NsdManager` | Network.framework |
| Komunikaty | kotlinx.serialization | Codable |
| Klucz urządzenia | Android Keystore | Plik zaszyfrowany kluczem z Secure Enclave, a na Macu bez niej zwykły plik `0600` (D-05) |
| Budowanie | Gradle, Java 21 z `mise` | SwiftPM i skrypt pakujący, Xcode 27.3 |

Nowe wobec PoC są tylko biblioteki bazy. Pozostałych nie dodawać bez potrzeby, której nie spełnia system.

## Baza danych

**Jedno połączenie w trybie wyłącznym.** Wszystkie odczyty i zapisy przechodzą przez jedną kolejkę. Są ku temu dwa powody:

- SQLite do wersji 3.51.2 ma [błąd WAL-reset](https://sqlite.org/wal.html#walresetbug), który może uszkodzić bazę. Wymaga dwóch połączeń. Sterownik AndroidX 2.7.1 zawiera podatną wersję 3.50.1, a dla systemowych bibliotek [Androida 17](https://developer.android.com/reference/android/database/sqlite/package-summary) (3.50) i macOS 14 poprawki nie potwierdzono. Z jednym połączeniem błąd nie może wystąpić.
- Drugie połączenie nic by nie dało. Zmierzono na MacBooku Pro z macOS 27.2.1 przez GRDB 7.12.1, z `journal_mode=WAL`, `synchronous=FULL` i `fullfsync`:

| Pomiar | 200 książek, 5 000 plików | 5 000 książek, 100 000 plików |
| --- | ---: | ---: |
| Zapis miejsca, mediana / p99 / najdłużej | 1,1 / 4,0 / 11,4 ms | 1,0 / 2,1 / 4,2 ms |
| Lista wszystkich książek z postępem i dostępnością | 5–7 ms | 47–71 ms |
| Kopia przez `VACUUM INTO` | 21 ms | 141 ms |
| Sprawdzenie kopii (`quick_check`) | 13 ms | 150 ms |
| Rozmiar bez okładek | 3 MB | 54 MB |

Drugi proces dostaje „database is locked”, więc regułę wymusza sama baza. Widżet czyta osobny plik, tak jak w PoC. Sterownik AndroidX działa na Pixelu 9 z Androidem 17, ale czasów na nim nie zmierzono.

**Te same pliki SQL na obu platformach.** Schemat powstaje z [`migracje/`](migracje/0001.sql). Room i podobne biblioteki opisują schemat klasami jednego języka, więc byłyby dwa opisy, a [eksport](DANE.md#eksport-i-import) wymaga jednego. Sterownik AndroidX wykonuje tylko pierwsze polecenie z podanego tekstu i nie zgłasza reszty. Dlatego każde polecenie kończy się średnikiem na końcu wiersza, a program dzieli plik i po migracji sprawdza `user_version`.

**Poza bazą** pozostają klucze i dane pary, dzienniki, plik dla widżetu oraz punkty przewijania MP3. Te ostatnie zajęłyby według wyliczenia około 70 MB przy 5 000 plików po 24 min, a każda kopia bazy by je powielała. Leżą w pamięci podręcznej pod skrótem pliku i odtwarzają się w ułamku sekundy. Mac ich nie używa, bo przewijaniem zajmuje się AVFoundation. Liczba ramek, czyli długość, jest w bazie.

## Podział kodu

```text
android/                                macos/
  app       ekrany, usługa odtwarzania    App       ekrany, panel, pasek menu
  link      TLS, komunikaty               Link      TLS, komunikaty
  media     Media3, wyjście audio         Media     AVFoundation, wyjście, pokrywa
  library   import, baza, kopie, eksport  Library   import, baza, kopie, eksport
  domain    reguły                        Domain    reguły
                    ▲                                  ▲
                    └── wspólne: migracje SQL, przypadki JSON, próbki ──┘
```

- `domain` nie zna systemu, bazy, sieci ani zegara. Dostaje dane i czas, zwraca wynik.
- `app` łączy pozostałe moduły, które nie znają się nawzajem. `link` widzi odtwarzacz i bazę tylko przez interfejsy `SyncedPlayer` i `SyncedBooks` z `domain`. Drugi z nich realizuje `BookSync` w `library`. Dzięki temu testy łączą oba kody i obie bazy przez prawdziwy TLS bez urządzeń.
- Miejsce otwartej książki należy do odtwarzacza, a pozostałych do bazy. Zmiana z drugiego urządzenia trafia najpierw do odtwarzacza, potem na dysk, a potwierdzenie czeka na zapis. Inaczej zapis odtwarzacza w tej samej chwili cofnąłby przyjętą zmianę.
- Odtwarzanie nie czeka na bazę, sieć ani import. Przy braku bazy gra dalej i trzyma miejsce w pamięci.
- Zapis miejsca i zmiana rewizji są jedną transakcją. `STATE_ACK`, `READY` i pauza źródła przed `START` czekają na jej zatwierdzenie.

### Import

1. Przejść po katalogach i porównać rozmiar oraz datę z bazą. Bez zmian nic nie czytać.
2. Dla nowych i zmienionych plików jednym odczytem policzyć SHA-256 i ramki MP3, a potem odczytać tagi, rozdziały i okładkę.
3. Zgrupować pliki w książki, ustalić kolejność i zapisać każdą książkę osobną transakcją. Przerwany import kontynuuje od plików w stanie `new`.
4. Niejednoznaczny zbiór czeka jako `undecided` w **Wymaga uwagi**.

Książkę można odtwarzać, zanim powstaną skróty. Do tego czasu nie uczestniczy w synchronizacji. Grupowanie, kolejność, tagi, playlisty i CUE to reguły wspólne, więc zaczynają się od przypadków JSON.

## Awarie

Zachowanie widoczne dla użytkownika określa [README](../README.md#awarie-i-odzyskiwanie-danych). Tu jest sposób wykonania.

| Awaria | Wykrycie | Reakcja |
| --- | --- | --- |
| Pełny dysk lub błąd zapisu | Błąd przy zatwierdzaniu transakcji | Wycofać całą transakcję, zachować miejsce w pamięci, ponawiać przy każdym następnym zapisie. Do udanego zapisu odmawiać przeniesienia i **Synchronizuj** z przyczyną `STORAGE`. |
| Uszkodzona baza | Błąd otwarcia, `quick_check` przy każdym otwarciu albo pusta baza obok istniejącego znacznika | Odłożyć `pg.db` **razem z plikiem `-wal`**, bo zawiera on ostatnie zapisy. SQLite może go usunąć już przy nieudanym otwarciu, więc skopiować go wcześniej. Pokazać opcje: ostatnia poprawna kopia, dane z drugiego urządzenia, plik eksportu, pusta biblioteka. Nic nie wybierać samodzielnie. |
| Nieudana migracja | Błąd SQL, `foreign_key_check` albo inna liczba książek lub miejsc | Wycofać, zostawić starą bazę i kopię sprzed migracji. Pokazać, jak wrócić do poprzedniej wersji aplikacji. |
| Baza nowsza niż aplikacja | `user_version` większe od znanego | Nie otwierać i nie zmieniać. Poprosić o aktualizację. |
| Przywrócona starsza kopia | Znacznik w bazie różni się od pliku obok | Nowy identyfikator instalacji, więc stare liczniki nie wrócą do obiegu |
| Zerwane uzgadnianie katalogu | Brak ostatniego komunikatu serii | Zacząć serię od poprzedniego miejsca. Powtórzone rekordy niczego nie zmieniają. |
| Różne wersje protokołu | `HELLO` | Wstrzymać synchronizację i wskazać urządzenie do aktualizacji. Lokalne słuchanie działa. |
| Zmieniony plik pod starą nazwą | Inny skrót po odświeżeniu | Zachować wydanie, miejsce i historię. Plik oznaczyć `changed` i zapytać, czy to ta sama książka. |
| Zakończony proces | Brak czystego zamknięcia | Wrócić do ostatniego zapisu bez autostartu. Nierozstrzygnięte przeniesienie wyjaśnić według [kontraktu](../poc/KONTRAKT.md#brak-odpowiedzi). |

## Testy i komendy

| Warstwa | Czym sprawdzić | Kiedy |
| --- | --- | --- |
| Reguły | Wspólne przypadki JSON w obu językach. Wartości oczekiwane liczy niezależny skrypt albo człowiek, nie sprawdzana implementacja. | Każda zmiana reguły |
| Schemat, eksport, migracje | `architektura/sprawdz-schemat.sh`, a od schematu 2 baza testowa z każdej wydanej wersji | Każda zmiana w `architektura/` |
| Uzgadnianie i przeniesienie | Kotlin i Swift przez prawdziwy TLS z prawdziwymi bazami, z utratą, opóźnieniem i powtórzeniem komunikatów. Mac działa jako `SyncProbe`. | Zmiany protokołu, bazy i reguł wspólnych |
| Odtwarzacz | Robolectric z Media3, AVFoundation na Macu | Zmiany odtwarzacza |
| Urządzenia | [Scenariusze odbioru](../README.md#scenariusze-odbioru), Pixel 9 i oba Maki, raport według szablonu | Koniec każdego etapu |

Kryteria odbioru każdego zadania są w [backlogu](../README.md#backlog-priorytetowy), a komendy w [AGENTS.md](../AGENTS.md#verification).

## Co zostaje z PoC

| Część | Decyzja |
| --- | --- |
| `domain` w obu językach i `shared-cases/` | Przenieść z testami. Zamienić odcisk jako tożsamość książki na [identyfikator wydania](DANE.md#tożsamość). |
| Indeks i ekstraktor MP3, `link`, testy między językami | Przenieść po przeglądzie, w etapach 4, 6 i 7 |
| Odtwarzacze, ekrany, `StateStore` | Napisać od nowa. Służą jako opis znanych pułapek systemów. |
| Panel przy notchu, widżet, skrypty pakowania | Wykorzystać w etapach 5 i 9 |
| Dane aplikacji PoC | Nie przenosić (D-17). Na telefonie to jeden folder z 551 plikami różnych książek na wspólnej osi 248 h, więc nie da się z niego odczytać postępu osobnych książek. Miejsce w bieżącej książce użytkownik ustawi ręcznie. |

`poc/` pozostaje bez zmian, dopóki trwają zaległe próby. Produkt dostaje własny identyfikator aplikacji, więc może działać obok.
