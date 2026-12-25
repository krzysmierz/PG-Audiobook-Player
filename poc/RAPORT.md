# Raport PoC

## Krok 1.1 · 25 grudnia 2026 · wykonany

**Zadania i bramka.** Przygotowanie do POC-01 i POC-02. Bramka G1 pozostaje otwarta.

**Środowisko.** Pixel 9 z Androidem 17 (poprawki z 5 grudnia 2026), MacBook Pro M2 Pro z macOS 27.2.1. Xcode 27.3, Java 21, Gradle 9.9.4, Kotlin 2.5.0, Media3 1.11.2. Obie aplikacje w wersji 0.1. Kontrolowane próby na wygenerowanych, cichych plikach WAV i M4A.

| Próba | Android | macOS (M2 Pro) |
| --- | --- | --- |
| Reguła cofania i pozycja globalna, 18 wspólnych przypadków | Zgodne | Zgodne |
| Zabicie procesu w trzecim pliku przy 1,25× | Powrót do ostatniego zapisu, 2,8 s nagrania przed ostatnim odczytem | Tak samo, 3,5 s |
| Start po ponownym uruchomieniu | Bez autostartu | Bez autostartu |
| Przejście M4A → WAV przy 1,25× | Odtwarzanie trwa, prędkość zachowana | Nie sprawdzono |
| Przerwa 2 h, pozycja 40 s w trzecim pliku | Cofnięcie do początku pliku, punkt przerwania zachowany | Nie sprawdzono w aplikacji |
| Usługa odtwarzania i sesja systemowa | Aktywne podczas słuchania | Nie dotyczy |
| Folder użytkownika, 551 MP3 | Wczytany, odczytane długości wszystkich plików, razem 248,6 h | Nie sprawdzono |

Odtwarzacz na Macu zbudowano też dla Intela, ale nie uruchomiono go na Macu Pro.

**Wnioski dla wymagań**

1. Zapis co 5 s zegara przy prędkości 3,0× mógł oznaczać utratę 15 s książki. Odstęp skraca się teraz razem z prędkością.
2. **[propozycja]** Przerwa liczy się od ostatniej ręcznej zmiany miejsca. Bez tego start po przewinięciu w pauzie cofał się o 3 s z miejsca, które użytkownik dopiero wybrał.
3. Zapis pozycji musi być oddzielony od listy ścieżek. Przy 551 plikach PoC za każdym razem zapisuje 140 KB.
4. Folder z wieloma książkami wczytany jako jedna całość daje oś 248 h. Rozróżnienie **Dodaj bibliotekę** i **Dodaj książkę** musi być widoczne już przy wyborze.

**Ograniczenia.** Na Androidzie długości, także MP3, podaje `MetadataRetriever` z Media3 na podstawie kontenera lub indeksu, a nie dekoder. Nie porównano ich z czasem dekodera, czego wymaga G1. Nie sprawdzono M4B, rozdziałów, rzeczywistego dźwięku ani macOS 14. Podczas pierwszej próby na Pixelu użytkownik wybrał własną książkę i skrypt odtworzył jej fragment. Plików źródłowych nie zmieniano, a stan aplikacji przywrócono.

**Poprawki po review, ta sama data.** Każdy błąd odtworzono najpierw na wersji sprzed poprawki. Próby automatyczne używają cichych plików WAV i danych w katalogu tymczasowym. Android działał w Robolectric z prawdziwym ExoPlayerem i sztucznym dekoderem, macOS z prawdziwym AVFoundation.

| Próba negatywna | Przed poprawką | Po poprawce |
| --- | --- | --- |
| Punkt przerwania osiągnięty w poprzednim pliku, przerwa 5 min | Cofnięcie do poprzedniego pliku | Cofnięcie najwyżej do początku bieżącego pliku |
| Skok +15 s tuż przed końcem | Brak ruchu, na Macu także utrata punktu przerwania | Koniec książki. Skok bez ruchu niczego nie kasuje |
| Uszkodzony lub niespójny zapis stanu | Android: wyjątek przy starcie. macOS: następny zapis usuwał oryginał | Widoczny błąd, można wczytać książkę, oryginał pod nazwą `state.json.uszkodzony-…` |
| Brak środkowego pliku | macOS: ciche pominięcie. Android: błąd, ale stan nadal „odtwarza” | Zatrzymanie na brakującym pliku i widoczny błąd |
| Koniec książki | macOS: stan nadal „odtwarza”. Android: ponowny start od ostatniego pliku, a skok wznawiał dźwięk | Zatrzymanie. **Odtwarzaj** zaczyna książkę od początku |
| Zmiana prędkości na Androidzie | Zapis dopiero przy następnej okazji, do 15 s książki przy 3,0× | Zapis od razu, krótszy odstęp od razu |
| Wczytanie innej książki podczas słuchania lub wczytywania | Android: autostart. macOS: pliki jednej książki z długościami drugiej | Bez autostartu, wygrywa ostatni wybór |

Reguły sprawdza teraz 36 wspólnych przypadków. W tej rundzie nie uruchamiano poprawek na Pixelu 9 ani na Macu z Intelem. PoC nie ma akcji **Pomiń plik**, więc nieczytelny plik zatrzymuje dalsze słuchanie do czasu jego przywrócenia. Akcję opisuje README, a realizacja należy do MVP-08.

**Odtworzenie.** Komendy zawiera [AGENTS.md](../AGENTS.md#verification).

## Ponowienie po błędzie i wznowienie · 25 grudnia 2026

**POC-01 i POC-02, po G0. G1 pozostaje otwarta.** Wersję z PR #2 (`a0e8288`) porównano z poprawkami w aplikacjach 0.1. Próby lokalne na Pixelu 9 z Androidem 17 (poprawki z 5 grudnia 2026) i MacBooku Pro M2 Pro z macOS 27.2.1, Xcode 27.3. Użyto wyłącznie wygenerowanych cichych nagrań, bez udziału usług sieciowych. Android miał osobny identyfikator instalacji. Po testach usunięto tę instalację i porównano stan oryginalnej aplikacji z kopią sprzed prób. Pliki były identyczne. Na Macu użyto osobnego katalogu domowego i tymczasowych danych silnika.

### R13 · Pixel 9

1. Wczytać M4A AAC (2 s), MP3 (3 s) i WAV PCM (60 s). W kopii stanu ustawić długość WAV na 30 s, pozycję w nim na 33 s i bieżący czas pauzy.
2. Uruchomić aplikację i nacisnąć **Odtwarzaj**. Przed poprawką odtwarzacz zapisał 0 ms pierwszego pliku. Po poprawce wznowił trzeci plik od 33 000 ms. Po pauzie i ponownym uruchomieniu procesu pokazał te same 35 818 ms w pliku i 40 818 ms globalnie, bez autostartu.
3. Dwa skoki o 15 s doprowadziły do 59 999 ms. Kolejne **Odtwarzaj** zaczęło pierwszy plik. Przejście M4A → MP3 → WAV zachowało 1,25×. Przy prawidłowej długości i starcie od 59 900 ms odtwarzacz sam zatrzymał się na końcu, a kolejne odtworzenie zaczęło książkę od początku.

**Wczesne wznowienie na Pixelu 9 i w Robolectric.** W osobnej instalacji testowej na telefonie wywołano `Util.handlePlayButtonAction` na wyciszonym ExoPlayerze w trakcie buforowania, zanim znał długość ostatniego WAV. Użyto plików 2, 3 i 4 s. Porównano `76fd855` z `e3e1ea0`. Po próbie ponownie sprawdzono zgodność oryginalnego stanu z kopią.

| Pozycja w trzecim pliku i długość z importu | Przed korektą po 301 s pauzy | Po korekcie |
| --- | --- | --- |
| 4000 ms, import 4100 ms | Start trzeciego pliku | Start pierwszego pliku, także bez przerwy |
| 3910 ms, import 3900 ms | Automatyczne cofnięcie kasowało punkt przerwania | Zachowany punkt 8910 ms globalnie, ręczny skok go usuwa |

Wariant kontrolny przy 3910 ms bez przerwy zachował trzeci plik. Testy regresji w Robolectric odtwarzają kolejność zdarzeń przy otwieraniu i ręcznym przewinięciu.

### R11 i R12 · MacBook Pro

- W oknie aplikacji z kolejką M4A → brakujący MP3 → WAV ponownie nacisnąć **Odtwarzaj** przed przywróceniem MP3. Po poprawce aplikacja pozostaje w pauzie na początku drugiego pliku i pokazuje jego nazwę w komunikacie błędu. Po przywróceniu pliku i naciśnięciu **Odtwarzaj** błąd zniknął. Pauza w trzecim pliku pokazała 1048 ms lokalnie i 6053 ms globalnie (1975 + 3030 + 1048).
- Próba silnika AVFoundation z WAV o długościach 1, 2 i 3 s, bez drugiego pliku. Przed poprawką ponowienie przekroczyło limit 12 s. W osobnej próbie bez przedwczesnego ponowienia po przywróceniu pliku długość środkowej ścieżki pozostała nieznana, a ponowne odtwarzanie nie ruszyło od początku. Po poprawce oba warianty dały 6000 ms na końcu i start od 0 ms po naciśnięciu **Odtwarzaj**.
- Na komplecie M4A → MP3 → WAV silnik po odtworzeniu stanu zachował pozycję globalną 38 000 ms w trzecim pliku i prędkość 1,25×, bez autostartu.

### POC-02 · Rozbieżność czasu MP3 VBR

Osobna próba z plikiem bez Xing. Połączono dwa strumienie cichych ramek MPEG-1 Layer III bez tagów i nagłówka Xing, mono 44,1 kHz, po 78 ramek przy 64 i 128 kb/s. Czas 156 × 1152 próbek przy 44,1 kHz wynosi 4075 ms po zaokrągleniu. Nie używano stałej przepływności do obliczenia czasu.

| Pomiar dla M4A → MP3 VBR → WAV | Pixel 9 | MacBook Pro |
| --- | ---: | ---: |
| Długość M4A | 2000 ms | 1975 ms |
| Długość MP3 podana przez aplikację | 6113 ms | 4075 ms |
| Początek WAV na osi książki | 8113 ms | 6050 ms |

Oba odtwarzacze przeszły do WAV. Różnica 2063 ms przekracza cel ±100 ms. R13 dotyczy decyzji o ponownym starcie ostatniego pliku. Nie koryguje długości poprzednich plików. Przed zamknięciem G1 trzeba zweryfikować źródło czasu na Androidzie dla MP3 bez Xing i porównać wynik z indeksem ramek na rzeczywistych nagraniach.

**Ograniczenia i następny krok.** Ciche próbki sprawdzają pozycję i stan odtwarzacza. Nie oceniano jakości dźwięku, rozdziałów, M4B ani pracy na Macu z Intelem i macOS 14. Do wykonania pozostają POC-01 na rzeczywistych nagraniach i porównanie czasów w POC-02. Etap 1 czeka na akceptację.

## Krok 1.2 · formaty · 25 grudnia 2026

**POC-01, po G0. G1 pozostaje otwarta.** Aplikacje 0.1 z gałęzi głównej po PR #3, bez zmian w odtwarzaniu. Pixel 9 z Androidem 17 (poprawki z 5 grudnia 2026), MacBook Pro M2 Pro z macOS 27.2.1, Xcode 27.3, Media3 1.11.2.

**Próbki.** `poc/make-samples.sh` tworzy dwa komplety po pięć plików, każdy plik trwa 300 s. Komplet `pomiar` zawiera szum, którego treść wyznacza czas, więc po przewinięciu wiadomo, które miejsce nagrania rzeczywiście odczytano. Komplet `cisza` służy do odtwarzania na urządzeniach. Obu nie zapisano w repozytorium. To nagrania syntetyczne, nie rzeczywiste audiobooki.

### Czas i przewijanie

Dla pięciu miejsc (10, 37, 50, 83 i 97% pliku) zapisano osobno żądany czas, znacznik czasu zwrócony przez API i rzeczywiste położenie odczytanej treści. Błąd w tabeli to największa różnica między treścią a znacznikiem. Znacznik różnił się od żądanego miejsca najwyżej o 31 ms, z wyjątkiem MP3 bez Xing opisanego niżej.

To pomiar API, z których korzystają odtwarzacze, a nie dźwięku na ich wyjściu. Dla macOS porównano dźwięk zdekodowany przez `AVAssetReader` z oryginałem. Dla Media3 użyto na komputerze ekstraktorów z konfiguracją aplikacji, bez dekodera, i policzono ramki.

| Plik, 300 000 ms | Długość macOS | Błąd macOS | Długość Media3 | Błąd Media3 |
| --- | ---: | ---: | ---: | ---: |
| M4B z trzema rozdziałami | 300 000 | 0 ms | 300 000 | 0 ms |
| MP3 VBR z Xing | 300 042 | 13 ms | 300 000 | **1,2 s** |
| MP3 VBR bez Xing | 300 042 | 13 ms | **87 294** | **73,8 s** przy 30 s, **212,7 s** na końcu |
| M4A | 299 975 | 0 ms | 300 000 | 0 ms |
| WAV | 300 000 | 0 ms | 300 000 | 0 ms |
| MP3 VBR z Xing, 2 h, osobna próba | Nie mierzono | Nie mierzono | 7 200 000 | **16,1 s** |

- **MP3 bez Xing.** Żądanie 30 004 ms zwróciło znacznik 30 001 ms i treść z 103 837 ms. Każde miejsce za podanym końcem dało znacznik 87 273 ms i treść z końca pliku.
- **MP3 z Xing, 2 h.** Różnice treści względem znacznika w kolejnych miejscach to −16,1, +7,0, 0,0, +13,7 i −9,0 s. Próbkę tworzy `ffmpeg -stream_loop 23 -i "samples/pomiar/5 pcm.wav" -c:a libmp3lame -q:a 5 "2h.mp3"`.
- Media3 dało te same wyniki na nowym ekstraktorze i na takim, który wcześniej odczytał cały plik.

Oba systemy odczytały z M4B trzy rozdziały z polskimi nazwami i początkami 0, 100 000 i 200 000 ms.

### Odtwarzanie na MacBooku Pro

Wyciszony `PlayerEngine` z kompletem `pomiar`. Każdy pomiar prędkości trwał 10 s, a pozycja zmienia się co 250 ms. Restart oznacza tu nowy silnik z tym samym plikiem stanu. Zabicie procesu sprawdzono w kroku 1.1.

| Plik | Prędkość przy 0,5 / 1 / 1,5 / 3× | Granica pliku przy 1,5× | Po restarcie |
| --- | --- | --- | --- |
| M4B | 0,52 / 1,00 / 1,48 / 3,00 | Gra plik 2 | Ta sama pozycja i prędkość, bez autostartu |
| MP3 VBR z Xing | 0,52 / 0,98 / 1,50 / 3,02 | Gra plik 3 | Tak samo |
| MP3 VBR bez Xing | 0,48 / 1,00 / 1,50 / 3,00 | Gra plik 4 | Tak samo |
| M4A | 0,52 / 1,02 / 1,50 / 3,00 | Gra plik 5 | Tak samo |
| WAV | 0,52 / 0,99 / 1,52 / 3,00 | Koniec książki, 300 000 ms | Tak samo |

### Odtwarzanie na Pixelu 9

Komplet `cisza` w osobnej instalacji testowej, obsługiwanej przez ekran aplikacji. Aplikacja nie ma uprawnienia do Internetu. Prędkość policzono z dwóch zapisów stanu, około 11 s odtwarzania na pomiar.

| Plik | Prędkość przy 1 / 3× | Granica pliku przy 1,5× | Po zatrzymaniu procesu |
| --- | --- | --- | --- |
| M4B | 1,01 / 3,00 | Gra plik 2 | Ta sama pozycja i prędkość, bez autostartu |
| MP3 z nagłówkiem Info, stałe 32 kb/s | 0,99 / 2,99 | Gra plik 3 | Tak samo |
| MP3 bez Xing, 64 i 128 kb/s | 1,02 / 3,01 | Gra plik 4 | Tak samo |
| M4A | 0,99 / 3,00 | Gra plik 5 | Tak samo |
| WAV | 1,00 / 2,99 | Koniec książki, zatrzymanie | Tak samo |

- Drugi plik miał być VBR z Xing, ale cisza zakodowała się ze stałą przepływnością. Generator już to poprawia, próby na telefonie nie powtórzono.
- Proces zatrzymano w pauzie i podczas słuchania. W obu przypadkach aplikacja wróciła do ostatniego zapisu.
- **Odtwarzaj** po końcu książki zaczęło pierwszy plik. Skoki +15 s i −15 s przez granicę plików dały dokładnie ±15 000 ms.
- **Wynik negatywny.** Dla MP3 bez Xing telefon podał 500 140 ms zamiast około 300 100 ms. Pozycja globalna w dwóch następnych plikach była przez to przesunięta o 200 s.

Po próbie usunięto instalację testową. Stan aplikacji użytkownika jest identyczny z kopią sprzed próby.

### Rzeczywista książka MP3

23 pliki z telefonu użytkownika, razem 1,1 GB, MP3 o stałej przepływności 256 kb/s z nagłówkiem Info. Kopię porównano z telefonem dla dwóch uszkodzonych plików, skróty są zgodne. Mierzono tylko czas i przewijanie, bez odtwarzania na głos.

| Pomiar | Media3 | macOS |
| --- | ---: | ---: |
| 21 kompletnych plików, długość wobec liczby ramek | O 26–27 ms krótsza | O 26–27 ms krótsza |
| Największa różnica treści względem znacznika | 29 ms | Nie mierzono, brak wzorca |
| Uszkodzony plik nr 17, zadeklarowano / jest | 2 214 975 / 1 546 867 ms | 2 214 975 / 1 546 854 ms |
| Uszkodzony plik nr 21, zadeklarowano / jest | 2 060 147 / 1 001 169 ms | 2 060 173 / 1 001 156 ms |

Oba systemy wierzą nagłówkowi i nie zgłaszają, że pliki urywają się wcześniej. Oś książki po nich byłaby przesunięta łącznie o 28,8 min.

### Wnioski

1. Mac odtwarza offline wszystkie próbki, przewija i wznawia. Pixel także, z wyjątkiem niesprawdzonego MP3 VBR z Xing. W próbkach MP3 VBR ekstraktory Media3 zwróciły treść z innego miejsca niż podany znacznik czasu. Dokładności przewijania słyszalnego dźwięku na Pixelu nie zmierzono.
2. Bez nagłówka Xing Media3 zakłada stałą przepływność. Z nagłówkiem błąd wyniósł do 1,2 s w próbce 5-minutowej i do 16,1 s w 2-godzinnej. To dwie próbki o tej samej treści, więc nie wyznaczają ogólnej zależności. Flaga `FLAG_ENABLE_INDEX_SEEKING`, ustawiona w PoC, nie usunęła błędów w tych próbach. Spełniony jest warunek zmiany planu: własna mapa przewijania z indeksu ramek.
3. **D-13, zatwierdzone przez użytkownika.** Wspólny indeks ramek jest potrzebny także przy poprawnym nagłówku. Dla tego samego MP3 macOS podaje 300 042 ms, a Media3 300 000 ms. Różnica 42 ms na plik sumuje się i po trzech plikach przekracza cel ±100 ms.
4. Dla M4A macOS podaje długość o 25 ms za krótką, bo `asset.duration` różni się od długości ścieżki audio (300 000 ms). Przed zamknięciem POC-02 używać długości ścieżki.
5. macOS zwraca rozdziały tylko dla języka zapisanego w pliku. Zapytanie o `pl` przy oznaczeniu `und` daje pustą listę. Najpierw odczytać `availableChapterLocales`.
6. W tej książce porównanie nagłówka z liczbą ramek odróżniło pliki ucięte (różnica ponad 11 min) od kompletnych (26–27 ms). Przed użyciem tego przy imporcie trzeba ustalić tolerancję i sposób liczenia ramek, bo mała różnica jest normalna.

**Ograniczenia.** Na Pixelu nie odtworzono MP3 VBR z nagłówkiem Xing. Rzeczywista książka ma stałą przepływność, więc nie sprawdza przewijania VBR. Nie sprawdzono rzeczywistych M4B i M4A, słyszalnego dźwięku ani Maca Pro z Intelem i macOS 14. Na Pixelu nie porównano treści dźwięku po przewinięciu, błąd pochodzi z ekstraktorów. Aplikacje nie pokazują jeszcze rozdziałów.

**Następny krok.** Odtworzyć na Pixelu poprawioną próbkę MP3 VBR z Xing. Powtórzyć pomiar na rzeczywistych M4B lub M4A z rozdziałami i MP3 VBR oraz na Macu Pro, następnie krok 1.3 (POC-06, część A). POC-01 czeka na te próby, a etap 1 na akceptację. Komendy zawiera [AGENTS.md](../AGENTS.md#verification).
