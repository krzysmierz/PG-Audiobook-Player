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
| MP3 VBR z Xing, 64 i 128 kb/s | 1,00 / 3,00 | Gra plik 3 | Tak samo |
| MP3 z nagłówkiem Info, stałe 32 kb/s | 0,99 / 2,99 | Gra plik 3 | Tak samo |
| MP3 bez Xing, 64 i 128 kb/s | 1,02 / 3,01 | Gra plik 4 | Tak samo |
| M4A | 0,99 / 3,00 | Gra plik 5 | Tak samo |
| WAV | 1,00 / 2,99 | Koniec książki, zatrzymanie | Tak samo |

- W pierwszej próbie drugi plik miał stałą przepływność, bo cisza nie wymusza zmian. Po poprawieniu generatora powtórzono próbę na telefonie dla pliku VBR z Xing.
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

1. Oba urządzenia odtwarzają offline wszystkie próbki i wznawiają po restarcie. W próbkach MP3 VBR ekstraktory Media3 zwróciły treść z innego miejsca niż podany znacznik czasu. Dokładności przewijania słyszalnego dźwięku na Pixelu nie zmierzono.
2. Bez nagłówka Xing Media3 zakłada stałą przepływność. Z nagłówkiem błąd wyniósł do 1,2 s w próbce 5-minutowej i do 16,1 s w 2-godzinnej. To dwie próbki o tej samej treści, więc nie wyznaczają ogólnej zależności. Flaga `FLAG_ENABLE_INDEX_SEEKING`, ustawiona w PoC, nie usunęła błędów w tych próbach. Spełniony jest warunek zmiany planu: własna mapa przewijania z indeksu ramek.
3. **D-13, zatwierdzone przez użytkownika.** Wspólny indeks ramek jest potrzebny także przy poprawnym nagłówku. Dla tego samego MP3 macOS podaje 300 042 ms, a Media3 300 000 ms. Różnica 42 ms na plik sumuje się i po trzech plikach przekracza cel ±100 ms.
4. Dla M4A macOS podaje długość o 25 ms za krótką, bo `asset.duration` różni się od długości ścieżki audio (300 000 ms). Przed zamknięciem POC-02 używać długości ścieżki.
5. macOS zwraca rozdziały tylko dla języka zapisanego w pliku. Zapytanie o `pl` przy oznaczeniu `und` daje pustą listę. Najpierw odczytać `availableChapterLocales`.
6. W tej książce porównanie nagłówka z liczbą ramek odróżniło pliki ucięte (różnica ponad 11 min) od kompletnych (26–27 ms). Przed użyciem tego przy imporcie trzeba ustalić tolerancję i sposób liczenia ramek, bo mała różnica jest normalna.

**Ograniczenia.** Rzeczywista książka ma stałą przepływność, więc nie sprawdza przewijania VBR. Nie sprawdzono rzeczywistych M4B i M4A, słyszalnego dźwięku ani Maca Pro z Intelem i macOS 14. Na Pixelu nie porównano treści dźwięku po przewinięciu, błąd pochodzi z ekstraktorów. Aplikacje nie pokazują jeszcze rozdziałów.

**Następny krok.** Powtórzyć pomiar na rzeczywistych M4B lub M4A z rozdziałami i MP3 VBR oraz na Macu Pro, następnie krok 1.3 (POC-06, część A). POC-01 czeka na te próby, a etap 1 na akceptację. Komendy zawiera [AGENTS.md](../AGENTS.md#verification).

## Krok 1.3 · osiągalność telefonu i wybudzanie Maca · wykonany na Pixelu 9 i MacBooku

**POC-06, część A, po G0. G1 i G4 pozostają otwarte.** 25 grudnia 2026, Pixel 9 z Androidem 17 (poprawki z 5 grudnia 2026), MacBook Pro M2 Pro z macOS 27.2.1 na zasilaniu, ta sama sieć Wi-Fi. Próbę 72-minutową wykonano 26 grudnia. Wybudzanie MacBooka sprawdzono tego samego dnia, Maca Pro nie sprawdzono.

**Narzędzie.** Dwie osobne aplikacje próbne na telefonie i `LanProbe` na Macu, uruchamiane przez `poc/lan-probe.sh`. Wariant z usługą utrzymuje połączenie w usłudze pierwszoplanowej typu `mediaPlayback`, uruchomionej z widocznego ekranu. Wariant bez usługi tylko łączy się z otwartej aplikacji. Osobne identyfikatory są konieczne, bo Android ogranicza sieć dla całej aplikacji. Oba warianty działają jednocześnie, więc mają te same warunki. Odtwarzana jest wyłącznie cisza.

### Próba 72-minutowa na odłączonym telefonie

26 grudnia 2026, 16:10–17:22, telefon zablokowany. Głęboki Doze zaczął się sam po 106 s od wygaszenia ekranu i trwał 60 min. Po 54-sekundowej przerwie telefon wrócił do Doze. Procesor działał 248 s z 3706 s (7%), więc telefon rzeczywiście spał. O 17:14 użytkownik wziął telefon do ręki i podłączył go, dlatego polecenia z 70. i 71. minuty dotarły już do aktywnego telefonu.

| Pomiar | Z usługą | Bez usługi |
| --- | --- | --- |
| Połączenie | Bez przerwy przez całą próbę, także po 35 min ciszy | Zerwane po kilku sekundach. Od 16:12 do 17:15 aplikacja w ogóle nie działała |
| Sześć odpowiedzi w głębokim Doze | 262–1408 ms, mediana 509 ms | Brak |
| Start dźwięku po poleceniu z Maca, 6. i 56. minuta | 882 i 850 ms od wysłania, pozycja przesuwała się przez 10 s | Polecenia nie dotarły |
| Dotknięcie powiadomienia sprzed 65 min | Nie dotyczy | Start po 226 ms, pełne 10 s odtwarzania |

System nie zapisał wyciszenia ani odmowy dźwięku dla aplikacji próbnych. Odczyt wykonano przed ostatnimi dwoma poleceniami.

### Krótkie próby narzędzia

| Próba, telefon podłączony przez USB | Z usługą | Bez usługi |
| --- | --- | --- |
| Połączenie po wyjściu z aplikacji | Utrzymane | Zerwane po kilku sekundach, w każdej z trzech prób |
| Ponowne połączenie w tle | Nie było potrzebne | Nieudane, choć Mac nasłuchiwał. Wróciło na chwilę po włączeniu ekranu |
| Odpowiedź przy wymuszonym głębokim Doze i zablokowanym ekranie | 862 ms | Brak |
| Start dźwięku po poleceniu z Maca w tych warunkach | 514 ms od wysłania, pozycja przesuwała się przez 10 s | Polecenie nie dotarło |
| Dotknięcie powiadomienia po około 9 s, telefon zablokowany | Start po 157 ms od uruchomienia usługi | Nie sprawdzono |

System nie zapisał wyciszenia ani odmowy dźwięku (`AudioHardening`) dla żadnej z aplikacji próbnych.

### Wybudzanie MacBooka przez Wi-Fi

26 grudnia 2026. Telefon najpierw przez 10 s próbuje zwykłego połączenia, potem wysyła pakiety wybudzające. Sen i przyczynę wybudzenia odczytano z `pmset -g log`.

| Konfiguracja | Pakiet wybudzający | Dźwięk |
| --- | --- | --- |
| Zasilacz, pokrywa otwarta, 29 s snu | Połączenie po 1,2 s | Bez prośby o pełne wybudzenie ruszył po około 4 s, w chwili użycia klawiatury lub myszy |
| Zasilacz, pokrywa otwarta, 313 s snu | Połączenie po 1,1 s | Ruszył od razu, ekran zapalił się sam |
| Zasilacz, pokrywa zamknięta, 130 s snu | Połączenie po 1,1 s | Ruszył od razu, próba trwała 2 s. Po 10 s Mac znów zaczął zasypiać |
| Bateria, pokrywa zamknięta, 134 i 135 s snu | Mac obudził się w obu próbach mimo `womp` 0 | Próby nieważne dla dźwięku, połączenie wstrzymał Little Snitch |
| Bateria, pokrywa otwarta, 125 s snu | Połączenie po 1,9 s mimo `womp` 0 | Ruszył od razu i grał przez całe 40 s próby |

- Zwykłe połączenie nie obudziło Maca w żadnej próbie.
- W trzech próbach po wybudzeniu pakietem telefon połączył się zarówno ze zwykłym gniazdem, jak i z `NWListener`.
- Pakiet budzi Maca tylko częściowo (DarkWake), ze zgaszonym ekranem. Pełne wybudzenie następuje po wywołaniu `IOPMAssertionDeclareUserActivity`.
- **Pokrywa zamknięta, wynik negatywny.** Dwa razy dźwięk zatrzymał się w chwili, gdy Mac z zamkniętą pokrywą wyszedł z pełnego wybudzenia: raz przy samym zamknięciu, raz 10 s po wybudzeniu. Blokada `PreventSystemSleep` utrzymała działanie systemu, ale nie dźwięk. `AVAudioEngine` nadal zgłaszał, że działa, a pozycja stała w miejscu. Próby na zasilaczu, bez monitora zewnętrznego.
- **Little Snitch.** Po każdej przebudowie narzędzia filtr pytał o zgodę na połączenie przychodzące. System przyjmował połączenie, a program dostawał je dopiero po kliknięciu, w dwóch próbach 8 i 13 ms później. Jedna próba na zasilaczu nie powiodła się z tego samego powodu. Inne filtry i zapora macOS mogą działać podobnie.

**Wnioski**

1. Bez usługi pierwszoplanowej telefon jest nieosiągalny niemal od razu po opuszczeniu aplikacji, a nie dopiero w Doze. Usługa utrzymuje połączenie przez godzinę głębokiego Doze i pozwala uruchomić dźwięk poleceniem z Maca. D-11 jest wykonalna na Pixelu 9.
2. Dźwięk powiadomienia odbiera odtwarzaczowi fokus na około 2 s. W pierwszej wersji narzędzia przerwał właśnie rozpoczęte odtwarzanie. Powiadomienie przejęcia i usługi musi być ciche. `STARTED` wysłane przed taką przerwą byłoby przedwczesne.
3. Ten Pixel przechodzi w głęboki Doze po około 1–2 minutach bezruchu, a pierwsze okno trwa 1 h (`dumpsys deviceidle`). Próba trwa dlatego 72 min i obejmuje przerwę między oknami.
4. macOS używa w Wi-Fi prywatnego adresu MAC, innego niż sprzętowy. Dla **Wybudź i przenieś** Mac musi przekazywać telefonowi bieżący adres.
5. Wybudzanie przez sieć na MacBooku jest włączone na zasilaniu i wyłączone na baterii (`womp` 1 i 0). We wszystkich trzech próbach na baterii pakiet mimo to obudził Maca po około 2 min snu, więc po krótkim śnie nie trzeba zmieniać tego ustawienia.
6. Pierwsza wymiana ze śpiącym telefonem zajęła do 1,4 s przy celu 2 s na cały transfer. `PREPARE` powinno obudzić telefon i przygotować odtwarzacz, zanim Mac zapauzuje. Uruchomienie odtwarzacza trwało od 178 do 494 ms, więc cel 500 ms przerwy w dźwięku jest zagrożony i wymaga pomiaru w POC-05.
7. System pozwala uruchomić dźwięk także z powiadomienia sprzed ponad godziny. Termin z D-09 musi więc sprawdzać sama aplikacja.
8. Po krótkim śnie pakiet i prośba o pełne wybudzenie uruchamiają dźwięk na MacBooku z otwartą pokrywą, na zasilaczu i na baterii, znacznie poniżej limitu 30 s. Dłuższy sen trzeba sprawdzić przed odbiorem **Wybudź i przenieś**. Telefon powinien od razu wysłać pakiet, a aplikacja na Macu poprosić o pełne wybudzenie, zanim uruchomi dźwięk.
9. **Zatwierdzone (D-14).** Mac z zamkniętą pokrywą i bez monitora zewnętrznego zgłasza niedostępność zamiast `READY`. Inaczej telefon zapauzowałby książkę, a Mac ucichłby po około 10 s. Dźwięk ucichł też po zamknięciu pokrywy w trakcie słuchania. Dlatego zamknięcie pokrywy podczas słuchania bez monitora ma dać pauzę i zapis pozycji. Aplikacja PoC jeszcze tego nie robi, należy to do MVP-09.
10. Połączenie TCP nie dowodzi, że aplikacja działa. Telefon może zapauzować dopiero po `READY`. `STARTED` i dalsze słuchanie trzeba potwierdzać rosnącą pozycją, a nie stanem odtwarzacza.
11. Aplikacja na Macu potrzebuje stałego podpisu, żeby zgoda w filtrze sieciowym przetrwała aktualizację. Przy pierwszym parowaniu trzeba uprzedzić o takim pytaniu. Wpływ na MVP-11.

**Ograniczenia.** Jedna próba godzinna, jeden telefon i jedna sieć Wi-Fi. Nie sprawdzono zmiany sieci, oszczędzania baterii ani zużycia energii przez usługę. Wybudzanie sprawdzono po śnie do około 5 min, a na baterii do około 2 min przy 100% naładowania. Pełny przebieg z prośbą o wybudzenie i dźwiękiem przy otwartej pokrywie udał się po jednym razie na zasilaczu i na baterii. Nie sprawdzono snu wielogodzinnego. Próbę 72-minutową i próby wybudzania do 17:44 wykonały wcześniejsze wersje `LanProbe`, które nasłuchiwały tylko przez `NWListener`. W krótkich próbach Doze wymuszono poleceniem, a kabel USB nie pozwalał procesorowi zasnąć. Podczas dotknięcia powiadomienia o 17:15 telefon został w tej samej chwili odblokowany, więc nie wiadomo, czy system tego wymagał. Dziennik systemu zawiera też wpisy o wyciszeniu osobnej instalacji testowej z kroku 1.2 w chwilach bez usługi pierwszoplanowej. Ich przyczynę trzeba sprawdzić w odtwarzaczu PoC. Po próbie stan aplikacji PoC na telefonie był identyczny z kopią.

**Decyzje.** Użytkownik zatwierdził D-09, D-11 i D-14 26 grudnia 2026.

**Następny krok.** Krok 1.4. Próby na Macu Pro odłożono, bo komputer jest na razie niedostępny.

## Krok 1.4 · wspólny czas MP3 i rozdziały · wykonany na Pixelu 9 i MacBooku

**POC-02, D-13, po G0. G1 pozostaje otwarta.** 26 grudnia 2026, MacBook Pro M2 Pro z macOS 27.2.1, Pixel 9 z Androidem 17 (poprawki z 5 grudnia 2026), Media3 1.11.2.

**Zmiana.** Kotlin i Swift liczą ramki MP3 według tych samych 20 przypadków z `poc/shared-cases/mp3-index.json`. Czas to liczba poprzedzających ramek. Ramka z tabelą Xing, Info lub VBRI nie jest dźwiękiem, a podana w niej długość służy tylko do wykrycia ucięcia. Android odtwarza MP3 własnym ekstraktorem opartym na indeksie. macOS używa długości z indeksu i zachowuje przewijanie AVFoundation.

| Pomiar | Przed | Po |
| --- | --- | --- |
| Długość MP3 VBR 300 s na obu platformach | 300 042 i 300 000 ms, bez Xing 87 294 ms na Androidzie | 300 042 ms, z Xing i bez niego |
| Numer ramki wobec znacznika w ekstraktorze Media3, pięć miejsc, bez dekodowania | Do 1,2 s z Xing, do 212,7 s bez niego | 0 ms |
| Największa różnica treści wobec znacznika na macOS (`AVAssetReader`) | 13 ms | 13 ms, bez zmian |
| Długość M4A na macOS | 299 975 ms | 300 000 ms |
| Ucięte pliki 17 i 21 rzeczywistej książki | Długość z nagłówka, razem o 28,8 min za dużo | 1 546 867 i 1 001 169 ms |

- Liczbę ramek wszystkich 23 plików książki i dwóch próbek VBR potwierdził osobny skrypt w Pythonie, bez wspólnego kodu z aplikacjami.
- W 21 kompletnych plikach liczba ramek jest dokładnie równa zadeklarowanej. W uciętych brakuje 25 577 i 40 540 ramek. Różnica jednej ramki z kroku 1.2 wynikała z liczenia ramki nagłówka jako dźwięku.
- **Wynik negatywny.** Po końcu uciętego pliku AVFoundation odliczało czas dalej, do długości z nagłówka. Po ustawieniu końca z indeksu plik 17 przeszedł od razu do 18, na wyciszonym odtwarzaczu.
- Rozdział jest czasem na osi książki, więc może zaczynać się w poprzednim pliku. Cofanie po przerwie zatrzymuje się na jego początku, zgodnie z README. Sprawdza to pięć nowych przypadków. Aplikacje PoC nie pokazują jeszcze rozdziałów.
- **[propozycja]** Przy imporcie oznaczyć MP3 jako niekompletny, gdy ma mniej ramek, niż deklaruje nagłówek.

**Pixel 9, dekodery telefonu.** Osobna aplikacja próbna, zbudowana jako wydanie z tym samym kodem indeksu i ekstraktora, odtwarzała komplet `pomiar` przez ExoPlayer. Zdekodowany dźwięk trafiał do pliku zamiast na wyjście audio i został porównany z oryginalnym WAV. Zmierzono 11 przewinięć na plik, w nowym i w działającym odtwarzaczu, oraz pięć miejsc w ciągłym odtwarzaniu.

| Pomiar | Przed | Po |
| --- | --- | --- |
| MP3 VBR z Xing, treść wobec znacznika po przewinięciu | Od 13 ms do 1,2 s | 13,1 ms w każdym miejscu |
| MP3 VBR bez Xing | Do 73,8 s, a cztery z sześciu miejsc poza rozpoznaną długością 87 s | 13,1 ms w każdym miejscu |
| M4B i M4A, bez zmian w kodzie | Nie mierzono | 23,2 ms w każdym miejscu |
| WAV, bez zmian w kodzie | Nie mierzono | 0 ms |

- Różnica 13,1 i 23,2 ms jest taka sama na początku pliku, po przewinięciu i w ciągłym odtwarzaniu. To stałe opóźnienie kodowania, nie błąd przewijania.
- Ucięty MP3 miał długość 171 807 ms i odtwarzacz od razu przeszedł do następnego pliku.
- Pierwsze indeksowanie pliku nieobecnego w pamięci podręcznej trwało 152–217 ms dla 60 MB i 288–321 ms dla 144 MB (413 547 ramek), kolejne 17–63 ms. Pierwszy dźwięk z pliku 144 MB pojawił się po 499–547 ms, wcześniej po 120–132 ms.
- Przez prawdziwe wyjście audio, wyciszone i tylko z kompletem `cisza`, wszystkie pięć plików grało w normalnym tempie i doszło do końca bez błędu.
- Po próbie usunięto aplikację próbną i jej pliki. Stan aplikacji PoC był identyczny z kopią.

**Poprawki po review.** Zapisane wyżej pomiary na Pixelu wykonano przed tymi zmianami i ich nie powtórzono. Na 33 lokalnych próbkach, w tym 23 plikach książki, poprzedni i nowy indeks w Swifcie dają ten sam wynik.

- WAV, także RF64, i M4B nie są już indeksowane jako MP3. Dwusekundowy WAV z tonem 1000 Hz miał wcześniej na Androidzie długość 4776 ms.
- Ramka Info z sumą kontrolną, zapisywana przez LAME, nie jest liczona jako dźwięk.
- macOS ogranicza przywróconą pozycję do prawdziwego końca pliku. Ucięty MP3, który wrócił na miejsce przed naciśnięciem odtwarzania, też kończy się na ostatniej ramce. Końca nie można ustawić w trakcie odtwarzania, bo AVFoundation czasem zatrzymywało wtedy kolejkę (2 z 12 przebiegów testów). Plik, który wróci w trakcie ciągłego odtwarzania, zachowuje więc koniec z nagłówka.

**Ograniczenia.** Indeks powstaje przy każdym otwarciu pliku, stąd około 0,4 s opóźnienia startu dużego MP3. Zapis powiązany ze skrótem należy do MVP-01. Pliki MP3 z wolną przepływnością i większe niż 2 GB (Android) odtwarza dotychczasowa ścieżka. Zimne indeksowanie zmierzono w pamięci aplikacji. W pamięci wspólnej, z której korzysta folder użytkownika, zmierzono tylko plik obecny w pamięci podręcznej (31–37 ms). MP3 ze zmianą częstotliwości próbkowania w środku nie dostaje indeksu. Android odtwarza go dotychczasową ścieżką, a macOS kończy na pierwszej zmianie, tak jak przed krokiem 1.4. Android zachowuje długości plików zapisane przez wcześniejszą wersję aplikacji, dopóki folder nie zostanie wybrany ponownie. Migrację tych danych użytkownik odłożył do MVP-02 (26 grudnia 2026). Duże pliki powstały przez powielenie próbki. Zmierzona książka ma stałą przepływność, a rzeczywistych nagrań VBR i M4B jeszcze nie sprawdzono.

**Następny krok.** Przed krokiem 1.5 użytkownik rozstrzyga D-03, D-05 i D-08.

## Krok 1.5 · decyzje, kontrakt i model zagrożeń · przyjęty

**Przygotowanie POC-03–POC-05, po G0. G2 i G3 pozostają otwarte.** 26 grudnia 2026. Krok obejmuje dokumenty, bez kodu protokołu i bez prób na urządzeniach.

**Decyzje użytkownika.** D-03, D-05 i D-08 zapisano w [README](../README.md#rozstrzygnięte-rozbieżności). Pozycja nie przenosi się między różnymi plikami. Połączenie używa TLS z zapamiętanymi kluczami. Przy dwóch grających urządzeniach pauzuje Mac, a remis i rozbieżne cykle rozstrzyga użytkownik. 27 grudnia 2026 użytkownik przyjął reguły K-1–K-6 oraz uznał, że różny łączny czas identycznych plików nie blokuje przenoszenia pozycji.

**Wynik.** [Kontrakt komunikacji i model zagrożeń](KONTRAKT.md) opisuje parowanie, rewizje, konflikty, **Synchronizuj**, przeniesienie odtwarzania, pozostałe ryzyko i próby dla kroków 1.6–1.8.

**Przegląd.** Jeden niezależny przegląd samego tekstu znalazł 11 luk, między innymi trwałą rozbieżność przy równych rewizjach i nadpisanie postępu po wymianie telefonu. Wszystkie poprawiono w kontrakcie. Kolejne cztery rundy wykonały niezależnie dwa inne modele. Potwierdzone luki, między innymi podwójny dźwięk po rezygnacji z `TAKE`, ciszę po opóźnionym `CLAIM`, nadpisanie nowszych zmian spóźnionym wynikiem i pytanie bez końca po wyborze grającego telefonu, poprawiono. Poprawek po czwartej rundzie i zapisu późniejszych decyzji nie oceniano ponownie.

**Ograniczenia.** Prób negatywnych nie wykonano, bo nie ma jeszcze kodu. Niesprawdzone pozostają klucze i certyfikat na Macu bez płatnego konta oraz TLS z kluczem z Android Keystore przy zablokowanym ekranie. Od tego zaczyna się krok 1.6.

**Następny krok.** Krok 1.6 (POC-03), od prób TLS i kluczy na obu urządzeniach.

## Krok 1.6 · parowanie i TLS · wykonany na Pixelu 9 i MacBooku

**POC-03, D-05, po G0. G2 i G3 pozostają otwarte.** 27 grudnia 2026, MacBook Pro M2 Pro z macOS 27.2.1, bez płatnego konta Apple, oraz Pixel 9 z Androidem 17 (CP4A.261205.008.B2).

**Zmiana.** Wspólne przypadki `pairing.json` obejmują kod, dowód `HMAC` i treść QR. Ich wartości policzył osobny skrypt w Pythonie. Mac ma nasłuch TLS 1.3 z WebSocket, **Dodaj telefon** z kodem QR i **Odłącz urządzenie**. Telefon ma skaner, kod ręczny, wyszukiwanie Bonjour i te same akcje odłączenia. Odtwarzanie nie zależy od połączenia.

### Klucz Maca

| Sposób przechowywania | Po przebudowie aplikacji |
| --- | --- |
| Pęk logowania, podpis ad hoc | **Odmowa.** macOS pyta o hasło |
| Pęk logowania, stały certyfikat wystawiony samodzielnie | **Odmowa**, tak samo |
| Pęk data protection | Nie można zapisać klucza (−34018), wymaga uprawnienia z konta Apple |
| Klucz TLS bezpośrednio w Secure Enclave | Publiczne API po cichu tworzy inny klucz. Działa tylko nieudokumentowany atrybut |
| Klucz TLS w pliku zaszyfrowanym kluczem z Secure Enclave | **Działa** bez pytań, także z podpisem ad hoc |

- **Decyzja użytkownika z 27 grudnia 2026:** na tym MacBooku Pro klucz zostaje w pliku zaszyfrowanym kluczem z Secure Enclave, zamiast w Pęku kluczy. Mac Pro z Intelem wymaga osobnego sprawdzenia. Według dokumentacji Apple klucz z Secure Enclave nie opuszcza urządzenia, więc kopia pliku na innym Macu nie zadziała. Tego nie sprawdzono na drugim Macu. Koszt: klucz TLS jest w pamięci działającej aplikacji, a inny program tego samego użytkownika może użyć pliku bez pytania systemu. Model zagrożeń nie obejmuje przejętego konta.
- Pierwszy pomiar na osobnym pęku testowym błędnie wskazał, że stały certyfikat wystarcza. Zaprzeczyła temu próba prawdziwej aplikacji, a potem powtórzony pomiar w pęku logowania. Przyczyny różnicy nie ustalono.

### Parowanie między kodem telefonu i Maca

22 testy łączą klienta w Kotlinie z serwerem w Swifcie przez rzeczywisty TLS na jednym komputerze. Klient używa tu biblioteki TLS z Javy i klucza z pliku, a nie z Androida. Pięć kolejnych przebiegów przed pierwszym przeglądem dało ten sam wynik.

| Próba negatywna | Wynik |
| --- | --- |
| Kod wygasły, także na połączeniu otwartym w terminie | Odrzucony |
| Kod użyty, drugi telefon | Odrzucony |
| Kod błędny | Odrzucony, właściwy nadal działa |
| Zerwanie przed `PAIR_DONE` w 119. sekundzie i restart serwera Maca | Telefon kończy parowanie po ponownym połączeniu |
| Zgubione `PAIR_ACCEPT`, także z restartem serwera Maca | Ten sam telefon dostaje tę samą odpowiedź |
| Brak potwierdzenia przez 2 min | Mac usuwa parę |
| Pośrednik z własnym certyfikatem, przekazujący i zmyślający odpowiedź | Odrzucony, para nie powstaje |
| QR z innym kluczem Maca | Odrzucony przed wysłaniem komunikatu |
| Obca aplikacja, z ważnym kodem na ekranie i bez niego | Może wysłać tylko prośbę o parowanie |
| Obce urządzenie z własnym kluczem i skopiowanym certyfikatem sparowanego telefonu | Odrzucone podczas zestawiania TLS |
| Połączenie spoza podsieci | Zamknięte przed TLS. Sprawdzono adresem 127.0.0.1, bez drugiej sieci |
| Odłączenie przy otwartym połączeniu i przy niedostępnym telefonie | Dostęp znika, ponowne połączenie odrzucone |
| Komunikat powyżej 1 MB, nieznany typ, inna wersja protokołu | Zamknięcie, `ERROR`, zachowana para |

- Po celowym usunięciu kontroli klucza w TLS i filtra podsieci testy zgłosiły błąd.
- TLS 1.2 jest odrzucany, co sprawdzono ręcznie w OpenSSL. Mac nie wydaje biletów wznowienia sesji, bo wznowiona sesja pominęłaby kontrolę klucza.
- Testy wykryły niezgodność: Kotlin pomijał puste `body`, a Swift zamykał wtedy połączenie.
- Little Snitch wstrzymał pierwsze połączenie przychodzące do nowo zbudowanego programu, tak jak w kroku 1.3. Późniejsze przeszły.

### Pixel 9

Próby z serwerem testowym `PairProbe` na MacBooku, w tej samej sieci Wi-Fi. Skan kodu QR wykonał użytkownik z prawdziwą aplikacją Maca. Telefon miał osobną kopię aplikacji i był zasilany przez USB.

| Próba | Wynik |
| --- | --- |
| TLS 1.3 z kluczem z Android Keystore (`TRUSTED_ENVIRONMENT`), ekran odblokowany | Połączenie po 211 ms |
| To samo przy zablokowanym ekranie, 0,7, 2, 5 i 11 min po blokadzie | 4 z 4 połączeń, po 130–986 ms |
| Kod ręczny z wpisanym adresem | Sparowano |
| Kod ręczny z wyszukaniem Bonjour | 11 z 12 prób po poprawce awarii, zob. pierwsze połączenie niżej |
| Skan kodu QR z aplikacji Maca | Za pierwszym razem po poprawce limitu, nazwy urządzeń widoczne po obu stronach |
| Zamknięcie aplikacji Maca i uruchomienie z nowym podpisem | Ten sam klucz Maca, telefon łączy się ponownie |
| Kod błędny, wygasły i użyty | Odrzucony, telefon podaje przyczynę |
| Odmowa dostępu do sieci lokalnej | Komunikat, a następna próba pyta ponownie |
| Restart aplikacji telefonu i serwera Maca | Para zostaje, połączenie wraca |
| Odłączenie z telefonu i z Maca, z połączeniem i bez | Drugie urządzenie traci dostęp |

- Pierwsze wyszukiwanie zamknęło aplikację: Android zgłasza koniec wyszukiwania już po zamknięciu wątku, który miał to odebrać. Testy na komputerze nie używają `NsdManager`, więc tego nie wykryły. Poprawiono.
- **Pierwsze połączenie po przebudowie aplikacji Maca jest wstrzymywane**, w trzech pomiarach na 2,4–7,4 s. Następne trwały około 0,2 s. Telefon czekał na połączenie 3 s, dlatego nie udał się pierwszy skan kodu QR i zapewne pierwsze wyszukiwanie. Limit samego połączenia TCP podniesiono do 10 s. Z nowo podpisanym programem Maca udało się 11 z 12 pierwszych parowań, a raz blokada trwała dłużej. Drugi przegląd wykazał, że wstrzymanie przypada na TLS, dla którego nadal obowiązywało 5 s. Teraz oba limity wynoszą 10 s. Na komputerze połączenie wstrzymane na 7,4 s już się udaje, na telefonie tego nie powtórzono. Prawdopodobna przyczyna to Little Snitch, ale nie sprawdzono tego bez niego.
- Gdy telefon odłączy się bez połączenia, Mac nadal pokazuje go jako sparowany. Nową parę można dodać dopiero po odłączeniu także na Macu.

### Pierwszy przegląd

Przegląd wskazał błędy, które poprawiono. Obejścia kontroli klucza nie znalazł, wykrył je dopiero [drugi](#drugi-przegląd).

- Adres z portem, na przykład `192.168.1.14:47820`, zamykał aplikację telefonu razem z odtwarzaniem. Teraz pole przyjmuje tylko IPv4, a wspólne przypadki to sprawdzają.
- Mac oceniał cały łańcuch certyfikatu obcego urządzenia w głównym wątku. Teraz odczytuje tylko jego klucz.
- Niepotwierdzona para mogła zostać na dysku Maca po upływie 2 min.
- Brakowało potwierdzenia po skanie QR i adresu wpisywanego przy ponownym łączeniu. Oba wymaga kontrakt.
- Inna aplikacja ogłaszająca się w sieci mogła zablokować parowanie kodem ręcznym.
- Doszły: limit 16 połączeń i pominięcie interfejsów VPN na Macu, limit 1 MB na telefonie, ponowienie po zajętym porcie, komunikat o błędzie zapisu na Macu, obsługa błędu Android Keystore i wyłączenie pliku klucza z kopii Time Machine.

Po tych poprawkach przeszły testy obu aplikacji, a na Pixelu 9 powtórzono próby:

| Próba po poprawkach | Wynik |
| --- | --- |
| Restart aplikacji telefonu i aplikacji Maca | Para zostaje, telefon łączy się po Wi-Fi |
| Mac wyłączony | „Niedostępny”, z przyciskami **Połącz** i **Wpisz adres** |
| Adres z portem, potem poprawny | Podpowiedź i nieaktywny przycisk, potem połączenie |
| Kod ręczny z adresem i przez Bonjour (`PairProbe`) | Sparowano, po jednej próbie |
| Kod błędny (`PairProbe`) | Odrzucony z komunikatem |
| Odłączenie z telefonu przy otwartym połączeniu | Mac usuwa parę |
| Skan kodu QR z potwierdzeniem i **Odłącz urządzenie…** w aplikacji Maca, wykonane przez użytkownika | Sparowano za pierwszym razem. Po odłączeniu para znikła z Maca, a telefon podał przyczynę |

Prób z zablokowanym ekranem, z kodem wygasłym i użytym oraz odłączania bez połączenia nie powtórzono na telefonie. Pominięcia VPN i limitu połączeń nie sprawdzono osobną próbą. Po próbach usunięto kopię testową, a stan aplikacji użytkownika był identyczny z kopią sprzed prób.

### Drugi przegląd

Dwa niezależne przeglądy tego samego kodu znalazły poważną lukę: **obce urządzenie w sieci mogło podszyć się pod sparowany telefon.** Mac szukał klucza P-256 w całym łańcuchu certyfikatów, a TLS dowodzi posiadania tylko pierwszego klucza. Wystarczał więc własny klucz innego typu i skopiowany certyfikat telefonu, który dostaje każde urządzenie podające się za Maca przy kodzie ręcznym. Teraz liczy się tylko pierwszy certyfikat. Stały test odtwarza atak: przechodził na starym serwerze, a na poprawionym jest odrzucany.

Poprawiono też:

- **Powrót odłączonego Maca:** szybkie wyjście z aplikacji telefonu i powrót w trakcie odłączania mogły zapisać parę ponownie. Pierwsza poprawka była niepełna, co wykazała ponowna ocena. Teraz telefon wykonuje takie operacje po kolei. Tej ostatniej poprawki nie oceniano niezależnie, sprawdzono ją testem tymczasowym w pięciu kolejnościach zdarzeń.
- **Restart Maca po zgubionym `PAIR_ACCEPT`** odrzucał ponowienie z tego samego telefonu.
- **Telefon** przyjmował odpowiedź po upływie 10 s i komunikaty bez `v`, `id` lub `body`, a limit 1 MB liczył w znakach zamiast w bajtach. Oba urządzenia pomijają teraz zmianę pary w komunikacie innej wersji protokołu.
- **Ponowne parowanie:** po błędnym kodzie znikały przyciski parowania, gdy Mac nie rozpoznawał telefonu.
- **Komunikaty:** nieudany zapis lub usunięcie pary na telefonie, Mac bez adresu IPv4, najważniejsza przyczyna przy kilku Macach w sieci i zbędna prośba o aktualizację po odłączeniu.

Nieudanego zapisu na dysku telefonu, Maca bez IPv4 i zmian na ekranach nie odtworzono, wynikają z analizy kodu. **Po tych poprawkach nie powtórzono prób na Pixelu 9.** Przeszły testy i budowanie obu aplikacji.

**Ograniczenia.** Nie sprawdzono telefonu odłączonego od zasilania, macOS 14 ani Maca z Intelem. Port 47820 jest stały. Restart aplikacji Maca liczy 2 min na dokończenie parowania od nowa.

**Odtworzenie.** Komendy zawiera [AGENTS.md](../AGENTS.md#verification).

**Następny krok.** Krok 1.7 (POC-04). Próby na Macu Pro odłożono, bo komputer jest na razie niedostępny.

## Krok 1.7 · stan, konflikty i Synchronizuj · wykonany na Pixelu 9 i MacBooku

**POC-04, po POC-03. G2 i G4 pozostają otwarte.** 28 grudnia 2026, MacBook Pro M2 Pro z macOS 27.2.1 i Pixel 9 z Androidem 17 (CP4A.261205.008.B2), w tej samej sieci Wi-Fi, telefon zasilany przez USB.

**Zmiana.** Oba urządzenia zapisują miejsce, cykl, najdalszy postęp, prędkość i historię z rewizją, a po połączeniu uzgadniają je według [kontraktu](KONTRAKT.md#stan-i-rewizje). Doszły **Synchronizuj** w obu kierunkach, pytanie o miejsce i **Cofnij**. Skróty plików powstają w tle, a słuchanie na nie nie czeka. Reguły sprawdza sześć nowych zestawów wspólnych przypadków. Ich oczekiwane wartości policzył osobny skrypt w Pythonie.

### Między kodem telefonu i Maca

49 testów łączy kod synchronizacji z telefonu z kodem Maca przez rzeczywisty TLS na jednym komputerze, z udawanymi odtwarzaczami. Obejmują wszystkie próby negatywne z wiersza 1.7 [kontraktu](KONTRAKT.md#próby-w-krokach-1618) i dwa grające urządzenia.

- **Losowe ciągi działań.** 1201 ciągów ze zerwaniami, zgubionymi wiadomościami, pełnym dyskiem i odpowiedziami w dowolnej chwili zakończyło się zgodnym stanem. Po pierwszym przeglądzie powtórzono 251, z kontrolą pytania na obu ekranach. Po drugim ich nie powtórzono.
- **Celowo zepsute reguły.** Stałe testy wykryły wszystkie dziewięć sprawdzonych. Dwie początkowo uchodziły uwadze, więc testy uzupełniono.
- **Błąd z kroku 1.6.** Serwer Maca mógł zamknąć nowe połączenie w trakcie zestawiania, bo po 10 s sprawdzał je po adresie w pamięci, przejętym po wcześniejszym. Poprawiono.

### Pixel 9 i aplikacja Maca

Osobna kopia aplikacji na telefonie, osobny katalog danych na Macu, trzy ciche pliki (MP3, M4A, WAV).

| Próba | Wynik |
| --- | --- |
| Odcisk książki wyliczony osobno na obu urządzeniach | Ten sam |
| Pierwsze połączenie, telefon bez postępu | Telefon przyjął trzeci plik, 0:45 i prędkość 1,25×, bez dźwięku |
| Przewinięcie na jednym urządzeniu, w obu kierunkach | Drugie w tym samym miejscu |
| Słuchanie na telefonie | Mac podąża bez dźwięku |
| Odtwarzanie na Macu, gdy gra telefon | Mac pauzuje, telefon gra dalej |
| **Synchronizuj**, gdy odbiorca gra, w obu kierunkach | Pytanie o zgodę, potem pauza i ustawienie miejsca. Poprzednie w historii |
| Różne miejsca po zmianach bez połączenia, równy postęp | Pytanie na obu ekranach, także po obrocie ekranu i restarcie telefonu |
| Wybór na telefonie i na Macu, także gdy gra niewybrany Mac | To samo miejsce, drugie w historii |
| Nowy cykl na Macu bez połączenia | Pytanie z wyjaśnieniem, po wyborze ten sam cykl |
| **Cofnij** na telefonie | Oba urządzenia wracają |
| Inna kopia, z dodatkowym plikiem | Miejsce tylko pokazane, **Synchronizuj** odrzucone z przyczyną |
| Zamknięcie aplikacji Maca, gdy gra telefon | Telefon gra dalej, po połączeniu Mac ma jego miejsce |
| Wyłączone Wi-Fi podczas **Synchronizuj** na Macu | Brak potwierdzenia po 10 s, miejsca zgodne po połączeniu |
| Odłączenie z telefonu | Para znika z obu, miejsca zostają |
| Prawdziwy stan użytkownika w starym formacie, 551 plików, w kopii testowej | Miejsce zachowane. Pliki były dla kopii niedostępne, więc bez rozpoznania i odtwarzania |
| Zapis książki z 551 plików podczas słuchania | Mediana 18 ms, najwięcej 30 ms, 213 kB |

Po tej serii zmieniono jeszcze czyszczenie komunikatu przy połączeniu i powtórzono dwa grające urządzenia, wybór telefonu, **Synchronizuj** z telefonu, zanik Wi-Fi i odłączenie. Pozostałych wtedy nie powtórzono.

**Po drugim przeglądzie** wykonano drugą serię, z parowaniem kodem ręcznym. Mała książka to trzy ciche pliki, a duża 14 plików WAV po 1,9 GB, których rozpoznanie trwa 27 s na Pixelu 9 i 14 s na MacBooku Pro.

| Próba | Wynik |
| --- | --- |
| Duża książka otwarta ponownie i grająca, **Synchronizuj** z drugiego urządzenia, w obu kierunkach | Odmowa z wyjaśnieniem, odbiorca gra dalej |
| Ta sama książka po rozpoznaniu | Wraca do zapisanego miejsca i gra dalej, telefon po 26 s |
| Przewinięcie i 1,5× przed rozpoznaniem, potem otwarcie innej książki na telefonie | Oba zapisane w tle, Mac je przyjął |
| Gra Mac, telefon rusza 1–2 s po uruchomieniu aplikacji, trzy razy | Mac pauzuje po 1,1 s |
| **Synchronizuj**, gdy odbiorca gra, w obu kierunkach | Pytanie o zgodę, pauza i to samo miejsce |
| Remis po zmianach bez połączenia, wybór Maca na telefonie | To samo miejsce, drugie w historii |
| Restart aplikacji na telefonie | **Synchronizuj** aktywne |
| Zanik Wi-Fi podczas **Synchronizuj** na Macu | Brak potwierdzenia, miejsca zgodne po połączeniu |
| **Cofnij** na Macu, odłączenie z telefonu | Bez zmian względem pierwszej serii |

**Błąd znaleziony w tej serii.** Po pauzie ExoPlayer poprawia podaną pozycję, w próbie najwyżej o 233 ms. Przy następnym połączeniu telefon zapisywał tę korektę jako zmianę użytkownika, w 4 z 8 pauz. Zmiana na Macu przestawała wtedy być jednostronna i pojawiało się zbędne pytanie. Telefon zachowuje teraz miejsce z chwili pauzy. Po poprawce 14 pauz nie dało żadnej takiej zmiany, a cofnięcie na Macu bez połączenia przeszło bez pytania. Poprawki pilnuje tylko próba na urządzeniu, bo odtwarzacz w testach nie robi takiej korekty.

Otwierania kolejnej książki na Macu przed rozpoznaniem poprzedniej, podmiany plików i pełnego dysku nie sprawdzono na urządzeniach, tylko testami. Stan aplikacji użytkownika był po obu seriach identyczny z kopią sprzed prób, a kopię testową usunięto.

### Przegląd

**Pierwszy przegląd**, w dwóch rundach, znalazł dziewięć błędów, głównie w prawdziwych odtwarzaczach. Wszystkie poprawiono, w tym:

- Drugie pytanie w tym samym połączeniu nie docierało do telefonu.
- Naciśnięcie odtwarzania zaraz po ponownym otwarciu książki zastępowało zapisane miejsce początkiem.
- Miejsce wybrane przed rozpoznaniem plików znikało po restarcie.
- **Cofnij** podczas odtwarzania na Macu czasem nic nie robiło i gubiło miejsce.
- Prędkość ze starego stanu nie synchronizowała się.
- Miejsce spoza listy plików zamykało aplikację Maca.

**Drugi przegląd** przeprowadziły niezależnie Astra 6.3 i Gemini Neon, co najmniej w dwóch rundach. Większość usterek dotyczyła czasu, zanim odtwarzacz rozpozna pliki. Synchronizacja uważała wtedy otwartą książkę za zamkniętą. Poprawiono między innymi:

- **Synchronizuj** zmieniało miejsce grającej książki bez pytania o zgodę.
- Niezależne zmiany rozstrzygały się bez pytania, a potwierdzona prędkość wracała do starej.
- Wejście w drugi plik po krótkim wstępie liczyło się jak minuta słuchania i zastępowało zapisane miejsce.
- Otwarcie kolejnej książki gubiło przewinięcie, a rozpoznanie także zmianę prędkości.
- Oba urządzenia mogły grać do 15 s, gdy telefon ruszał z opóźnieniem, bo wczytywał plik.
- Po błędzie zapisu nie dało się ponownie odpowiedzieć na pytanie.
- Na telefonie **Synchronizuj** mogło pozostać nieaktywne po restarcie.

Po ponownej ocenie Gemini Neon zatwierdziło zmianę. Astra potwierdziła te poprawki, ale znalazła pięć kolejnych przypadków brzegowych, między innymi miejsce i prędkość przechodzące na inną kopię po podmianie plików oraz odpowiedź na pytanie powtarzaną mimo błędu zapisu. Po poprawkach Astra w dodatkowej rundzie znalazła jeszcze cztery: najdalszy postęp przechodzący na inną kopię, źle rozpoznany plik podmieniony bez daty zmiany albo brakujący na Androidzie oraz zamknięte pytanie wracające na telefon po błędzie zapisu na Macu. Poprawiono je i sprawdzono testami, ale tych ostatnich zmian nikt już niezależnie nie oceniał.

Wcześniej testy wykryły, że Android potwierdzał stan także po nieudanym zapisie, bo `AtomicFile` nie zgłasza błędu. Zastąpiono go.

### Skutki reguły K-6 na urządzeniach

- Gdy jedno urządzenie gra, przewinięcie tej samej książki na drugim od razu wraca do miejsca grającego. Nie da się więc wybrać miejsca na zatrzymanym telefonie i użyć **Synchronizuj**. **28 grudnia 2026 użytkownik potwierdził, że tak ma zostać.**
- W już przesłuchanym fragmencie takie przewinięcie, a także naciśnięcie odtwarzania na Macu, gdy gra telefon, wywołuje pytanie o miejsce. To drugie powinno zniknąć w kroku 1.8, gdy naciśnięcie zacznie przejmować słuchanie.

**Ograniczenia.** Telefon łączy się tylko przy otwartej aplikacji, więc przy zgaszonym ekranie nie wysyła postępu. Połączenie w tle należy do kroku 1.8. Nie sprawdzono telefonu bez zasilania, macOS 14, Maca z Intelem ani prawdziwej książki. Do czasu D-07 każdy skok poza najdalszy postęp wymaga 30 s słuchania. Historia nie synchronizuje się, każde urządzenie zapamiętuje własne miejsca.

**Odtworzenie.** Komendy zawiera [AGENTS.md](../AGENTS.md#verification).

**Następny krok.** Krok 1.8 (POC-05).

## Krok 1.8 · przeniesienie odtwarzania · kod gotowy, próby na Pixelu 9 czekają

**POC-05, po POC-04. G2 i G4 pozostają otwarte.** 29 grudnia 2026, MacBook Pro M2 Pro z macOS 27.2.1. **Na telefonie niczego jeszcze nie uruchomiono**, więc kryterium POC-05 nie jest spełnione.

**Zmiana.** **Przenieś na telefon**, **Przenieś na Maca** i **Przejmij** w jednym miejscu okna. Zwykłe naciśnięcie odtwarzania przejmuje słuchanie, gdy gra drugie urządzenie (K-3). Na telefonie doszły powiadomienia „Gra na Macu · Przejmij” i prośba o dotknięcie, połączenie przy zgaszonym ekranie oraz **Wybudź i przenieś**. Mac sprawdza wyjście audio i pokrywę, prosi o pełne wybudzenie, a przed uśpieniem pauzuje. Reguły to dwa automaty stanów w Swifcie i Kotlinie, sprawdzane tymi samymi scenariuszami z `transfer.json`.

### Między kodem telefonu i Maca

43 testy łączą oba kody przez rzeczywisty TLS, z udawanymi odtwarzaczami, większość w obu kierunkach. Obejmują wiersz 1.8 [kontraktu](KONTRAKT.md#próby-w-krokach-1618) z wyjątkiem prób wymagających urządzenia: zamkniętą pokrywę, uśpienie i odłączenie słuchawek zastępuje tu sygnał z udawanego odtwarzacza.

- **Losowe ciągi działań.** 872 ciągi ze zerwaniami, zgubionymi wiadomościami, restartami aplikacji, pełnym dyskiem i działaniami między komunikatami, z tego 201 po poprawkach z pierwszego przeglądu. Po następnych przeglądach ich nie powtórzono. Żaden nie zostawił dwóch dźwięków, nierozstrzygniętego przeniesienia ani różnych miejsc.
- **Celowo zepsute reguły.** Stałe testy wykryły sześć z dziesięciu. Po uzupełnieniu testów wykrywają wszystkie.
- **Błędy znalezione przez testy i własny przegląd.** Mac po błędzie zapisu zostawał w pauzie i nie wysyłał `CANCEL`. Odbiorca, który ruszał lokalnie po zatrzymaniu źródła, zaczynał od starszego miejsca. Oba poprawiono.

### Prawdziwa aplikacja Maca

Osobny katalog danych, pięć cichych plików, książka w trzecim pliku (MP3 VBR bez Xing), 1,25×. Telefon zastępował kod z aplikacji na tym samym komputerze, bez dźwięku. Oknem sterowano przez dostępność macOS. Próby wykonano przed poprawkami z drugiego i trzeciego przeglądu.

| Próba | Wynik |
| --- | --- |
| Przeniesienie na Maca i przejęcie przyciskiem **Odtwarzaj** | Dźwięk potwierdzony po 198 i 138 ms od `START`, w tym 50 ms na dowód ruchu. To samo miejsce i prędkość |
| Przeniesienie z Maca i przejęcie z drugiej strony | Mac pauzuje, `START` ma dokładne miejsce pauzy |
| Zerwanie w chwili startu na Macu | Mac gra dalej, po połączeniu `CANCEL` i `STARTED`, jeden dźwięk |
| Zabicie aplikacji Maca podczas grania | Po ponownym otwarciu cisza i zgodne miejsca |

**Przerwy w dźwięku nie zmierzono**, bo zależy od telefonu i Wi-Fi.

### Pierwszy przegląd

Jeden niezależny przegląd nie znalazł błędów blokujących. Cztery wskazane usterki potwierdzono w kodzie i poprawiono:

- Po odtworzeniu usługi odtwarzania telefon zrywał połączenie i już go nie wznawiał.
- Telefon po nieudanym przeniesieniu mógł wznowić książkę mimo dźwięku z innej aplikacji.
- Otwarcie innej książki w trakcie uruchamiania zostawiało jej prędkość źródła.
- **Wybudź i przenieś** nie dawało się anulować tuż po połączeniu.

Pierwszej i ostatniej poprawki nie sprawdza żaden test, bo dotyczą cyklu życia aplikacji na telefonie.

### Drugi i trzeci przegląd

Astra 6.3 i Gemini Neon oceniły zmianę niezależnie, w dwóch rundach. W pierwszej oba wymagały zmian. Najważniejsze potwierdzone i poprawione usterki:

- Spóźniony wynik kontroli pliku mógł uruchomić następne przeniesienie, zanim źródło wysłało `START`. Oba urządzenia mogły wtedy grać naraz.
- Odłączenie urządzenia nie przerywało startu, który jeszcze nie dał dźwięku.
- Po wcześniejszym słuchaniu na telefonie Media3 zastępowało powiadomienie „Gra na Macu · Przejmij” własnym, a po 10 min od pauzy zdejmowało usługę z pierwszego planu. Android mógł wtedy odciąć sieć.
- Mac uśpiony tuż po naciśnięciu odtwarzania mógł sam zagrać po wybudzeniu.
- Powtórzone `PREPARE` podczas startu dawało fałszywy wynik `INTERRUPTED`.
- Gdy Mac nie umiał otworzyć pliku, przeskakiwał do następnego i uznawał to za udany start.
- **Wybudź i przenieś** mogło przenieść inną książkę niż ta, o którą poprosił użytkownik, albo nie przenieść żadnej po szybkim ponowieniu.

W drugiej rundzie Gemini zatwierdziło zmianę, z dwiema drobnymi uwagami. Astra ponownie wymagała zmian: wskazała cztery istotne przypadki brzegowe, w tym start na głośniku po odłączeniu słuchawek w trakcie przejęcia i dwa sprzeczne wyniki po wygaśnięciu zgody w trakcie kontroli. Wszystkie uwagi potwierdzono i poprawiono, ale **tych ostatnich poprawek nikt już niezależnie nie oceniał**.

Astra zakwestionowała też brak ponownego sprawdzenia terminu zgody tuż przed dźwiękiem. Kod zostawiono, bo uruchamianie ma osobny limit 3 s, a zasadę dopisano do [kontraktu](KONTRAKT.md#przenieś-odtwarzanie). Astra ją przyjęła.

Nowe testy wykrywają próbne cofnięcie poprawek w regułach, komunikacji, odtwarzaczu Maca i powiadomieniu. Poprawek **Wybudź i przenieś**, ponawiania połączenia i końca sesji na Macu, wszystkich w `MacModel.kt`, nie sprawdza żaden test.

**Ograniczenia.** Odbiorca przejmuje tylko otwartą książkę. Nie sprawdzono: telefonu w żadnej próbie, zamkniętej pokrywy, uśpienia, zmiany wyjścia audio, **Wybudź i przenieś**, rozmowy, zużycia energii przez stałe połączenie, Maca z Intelem ani macOS 14. W sesji na Macu telefon dostaje stan co 15 s, co może go zbyt często budzić.

**Do decyzji.** Propozycja K-7 o czasie połączenia po pauzie w [kontrakcie](KONTRAKT.md#przenieś-odtwarzanie).

**Odtworzenie.** Komendy zawiera [AGENTS.md](../AGENTS.md#verification).

**Następny krok.** Próby na Pixelu 9: oba kierunki z pomiarem przerwy, zablokowany ekran i Doze, późne dotknięcie powiadomienia, zanik Wi-Fi, słuchawki, pokrywa i uśpiony Mac.

## Krok 1.9 · notch, widżet, energia i pamięć · wykonany na MacBooku i Pixelu 9

**POC-06, część B, po POC-01. G1 i G4 pozostają otwarte.** 29 i 31 grudnia 2026, MacBook Pro M2 Pro z macOS 27.2.1 na zasilaniu, monitor EIZO EV2450, bezpłatne konto Apple, oraz Pixel 9 z Androidem 17 (CP4A.261205.008.B2). Odtwarzano wyłącznie ciszę, w osobnych kopiach aplikacji z własnymi danymi.

**Zmiana.** Aplikacja Maca ma miniodtwarzacz przy notchu albo pływający, z opcją **Zawsze na wierzchu**, oraz widżet „Teraz słuchane” w dwóch rozmiarach. Zamknięcie okna nie przerywa słuchania. Kod aplikacji na Androida się nie zmienił.

### Widżet i podpis

| Podpis | Wynik |
| --- | --- |
| Ad hoc, bez konta Apple | **Działa.** Widżet jest w galerii i pokazuje książkę, stan i postęp z aplikacji |
| Własny stały certyfikat, bez konta Apple | **Działa**, także po aktualizacji. Certyfikat i jego pęk kluczy usunięto po próbie |
| Certyfikat z bezpłatnego konta Apple | Nie sprawdzono, bo wymaga utworzenia certyfikatu na koncie użytkownika |

- **Dane bez App Group.** Widżet czyta jeden plik aplikacji dzięki wyjątkowi piaskownicy tylko do odczytu. Apple nazywa ten wyjątek tymczasowym, więc trzeba go sprawdzać po większych aktualizacjach macOS.
- **Odświeżanie.** Aplikacja zgłasza widżetowi każdą zmianę, także przy zamkniętym oknie. macOS nie wliczał tych odświeżeń do dziennego limitu.
- **Zamknięcie i awaria.** Po `Cmd-Q` widżet od razu pokazuje „Zatrzymane”. Po nagłym zabiciu grającej aplikacji zrobił to po 16 minutach, bo wtedy sam sprawdza, czy ona działa.
- **Aktualizacja aplikacji, wynik negatywny.** Po podmianie pliku `.app` macOS zostawia włączony stary proces widżetu i odrzuca wszystko, co ten narysuje. Zakończenie tego procesu rozwiązuje problem, dlatego `install-app.sh` robi to przy każdej instalacji.
- **Postęp.** System sam przesuwa pasek i odlicza „Zostało” w tempie zegara. Widżet nie może więc pokazywać na bieżąco miejsca w książce przy prędkości innej niż 1×.

### Miniodtwarzacz

| Próba | Wynik |
| --- | --- |
| Najechanie na notch i przyciski | Panel się rozwija, sterowanie działa, aktywna aplikacja nie traci fokusu |
| Aplikacja pełnoekranowa | Panel działa, a linia postępu pod notchem pozostaje widoczna |
| Wariant pływający na monitorze zewnętrznym | Działa. Przycisk zamknięcia ustawia „Wyłączony” |
| Zamknięte okno główne | Książka gra dalej. Okno wraca po kliknięciu ikony w Docku albo przycisku w miniodtwarzaczu |
| Zamknięcie aplikacji i ponowne otwarcie | Miejsce i wybrany wariant miniodtwarzacza zachowane |

Rozwinięty panel zasłania część paska menu, ale tylko dopóki jest pod wskaźnikiem.

### Energia i pamięć na Macu

Pomiar trwał 150 s na stan, plik MP3 VBR, dźwięk z komputera, zasilacz. Dotyczy jednego procesu. Systemowy `coreaudiod` zużywał dodatkowo około 10,5% rdzenia przy naszej aplikacji i 8% przy QuickTime.

| Stan | Procesor | Moc procesu | Pamięć |
| --- | --- | --- | --- |
| Pauza, okno zamknięte | 0,4 ms/s | 0,04 mW | 29 MB |
| 1×, okno zamknięte, notch | 12,9 ms/s | 1,2 mW | 35 MB |
| 1×, okno zamknięte, wariant pływający | 12,6 ms/s | 1,3 mW | 38 MB |
| 1,5×, okno zamknięte | 18,5 ms/s | 2,0 mW | 34 MB |
| 1×, okno na wierzchu (60 s) | 34,9 ms/s | 3,9 mW | 37 MB |
| QuickTime, 1×, okno otwarte | 21,8 ms/s | 3,0 mW | 40 MB |

- Pamięć szczytowo wyniosła 43 MB przy celu 120 MB w bezczynności i 180 MB podczas słuchania.
- Bez widocznego okna aplikacja zużywa mniej niż QuickTime. Z widocznym oknem jej proces zużył o około 30% więcej, czyli powyżej celu 10%. Powodem jest licznik milisekund odświeżany cztery razy na sekundę, potrzebny tylko w PoC.

### Energia i pamięć na Pixelu 9

Telefon odłączony od zasilania, wersja debug, bez połączenia z Makiem, cisza z głośnika. Ekran był zgaszony, ale z włączonym zegarem always-on. Pauza trwała 14 min, a liczy się z niej ostatnie 7 min, bo wcześniej ekran się świecił. Potem nastąpiło 11 min odtwarzania 1×.

| Pomiar | Pauza | Odtwarzanie |
| --- | --- | --- |
| Pobór prądu całego telefonu | 117–160 mA | 126–138 mA |
| Procesor, sama aplikacja | 2–3 ms/s | 107–113 ms/s |
| Procesor, systemowy dekoder i dźwięk | około 0 | około 75 ms/s |
| Pamięć aplikacji (PSS), ekran zgaszony | 97 MB | 100 MB |

- **Koszt odtwarzania jest mniejszy niż dokładność tej próby.** Ładunek odczytywano w krokach po 2,5 mAh, a zegar i system zużywały większość energii. Przy takim poborze bateria wystarczyłaby na ponad 30 h. Celu „do 10% więcej niż odtwarzacz referencyjny” nie sprawdzono.
- **Pamięć przy widocznym oknie** wynosi 148–154 MB przy celu 150 MB, z tego 64 MB to grafika. Przy zgaszonym ekranie mieści się w celach 100 i 150 MB, w pauzie z zapasem tylko 3 MB.
- **Procesor.** Przy zgaszonym ekranie większość czasu zajmują wątki odtwarzacza Media3 i kodeka, nie kod projektu. W MVP-08 warto zmierzyć wersję release oraz opcje Media3, które rzadziej budzą procesor.
- Wcześniejsza próba tego dnia nie liczy się do tabeli, bo telefon był w tym czasie używany. Jej 9 minut ze zgaszonym ekranem dało podobny pobór, około 140 mA.
- Po próbach przywrócono stan kopii testowej. Stan aplikacji użytkownika był identyczny z kopią.

### Błędy znalezione i poprawione

- Ukryte okno odświeżało się cztery razy na sekundę. Zamknięte okno kosztowało 75 ms/s zamiast 13. Pierwsza poprawka nie obejmowała okna, które otworzyło się pod innymi.
- Systemowy pasek postępu w wariancie pływającym odrysowywał się w tempie ekranu i zużywał 230 ms/s. Teraz pasek odświeża się co 30 s.
- Zamknięcie aplikacji wyłączało na stałe pływający miniodtwarzacz.
- Zamkniętego okna głównego nie dało się otworzyć, gdy działał miniodtwarzacz.
- Zapis miejsca przy zamykaniu aplikacji zależał od otwartego okna.

**Testy.** W Swifcie przechodzą 63 testy z 65, w tym trzy nowe dla stanu przekazywanego widżetowi. Dwie pominięte próby formatów wymagają próbek. Błędy z listy powyżej sprawdzono tylko ręcznie. Kompilacja uniwersalna działa.

**Ograniczenia.** Nie sprawdzono macOS 14, Maca z Intelem, pracy Maca na baterii, zamkniętej pokrywy, Bluetooth, aktywnej synchronizacji, godzinnych prób ani 8 h bezczynności. Nie ma też paska menu, klawiszy multimedialnych ani przycisków w widżecie. Należą do MVP-08 i MVP-09.

**Przegląd.** Astra 6.3 i Gemini Neon oceniły zmianę niezależnie, w dwóch rundach. W pierwszej oba wymagały zmian i wskazały te same dwie główne usterki:

- **Start aplikacji zależał od okna.** Według reviewerów okno otwarte ponownie podczas wczytywania książki mogło uruchomić synchronizację za wcześnie i cofnąć postęp. W aplikacji nie udało się tego odtworzyć, bo takiego okna w ogóle nie dało się otworzyć z Docka. Teraz okno wraca od razu, a synchronizacja czeka na wczytanie. Sprawdzono to ręcznie na 900 plikach.
- **Skrypty przyjmowały dowolną nazwę wariantu**, więc `rm -rf` mógł trafić w inną aplikację. Teraz przyjmują tylko litery, cyfry i łącznik, a `install-app.sh` kończy swoją kopię po numerze procesu.

Poprawiono też ponawianie zapisu dla widżetu po błędzie i kilka drobnych usterek miniodtwarzacza, nazwy widżetu i instalacji. W drugiej rundzie Gemini zatwierdziło zmianę. Astra znalazła błąd w samej poprawce: instalacja mogła zastąpić działającą aplikację niedokończoną paczką. Skrypt sprawdza teraz podpis paczki, ale tej ostatniej poprawki nikt już niezależnie nie oceniał, więc ostatnim werdyktem Astry pozostaje CHANGES.

Tabela energii pochodzi sprzed poprawek z przeglądu. Po nich wykonano tylko próbę 20 s bez okna: 13,7 ms/s i 34 MB. Zmiany po odłączeniu ekranu oceniono tylko przez czytanie kodu.

**Decyzja D-12.** Podpis Maca nie ogranicza widżetu, więc konto Apple nie jest potrzebne. Użytkownik zatwierdził 31 grudnia 2026:

1. **PoC:** zostaje podpis ad hoc.
2. **Wersja użytkowa na Maca:** jeden własny, stały certyfikat z kopią poza komputerem. Przy podpisie ad hoc każda wersja jest dla macOS inną aplikacją, a w kroku 1.3 filtr sieciowy pytał o zgodę po każdej przebudowie. Przed MVP-11 trzeba sprawdzić, czy własny certyfikat to rozwiązuje.
3. **Android:** instalacja przez `adb`, jeden stały klucz z kopią poza komputerem. Utrata klucza wymusza odinstalowanie aplikacji razem z danymi.

**Odtworzenie.** Komendy zawiera [AGENTS.md](../AGENTS.md#verification).

**Następny krok.** Zaległe próby kroku 1.8 na Pixelu 9.

## Mac Pro z macOS 14 · 31 grudnia 2026

**POC-01 do POC-05 i D-05, po G0. Bramki G1–G4 pozostają otwarte.** macOS 14.6.1 (23G93), x86_64, wyciszone lub ciche próbki. Kod z `c31adf1`, a w podsekcjach o kluczu i Pixelu 9 już ze zmianą zapisu klucza.

**Urządzenie.** System podaje model MacPro7,1, ale komputer ma procesor AMD i nie ma układu T2. Wyniki dotyczą tego komputera i macOS 14 na x86_64. Nie zastępują próby na fabrycznym Macu z Intelem, na przykład dla klucza i wybudzania.

**Budowanie.** Najnowszy Xcode na tym komputerze to 16.2, a jego Swift 6.0.3 nie kompiluje projektu. Użyto pakietu Swift 6.4.4 ze swift.org, rozpakowanego bez instalacji, z SDK 15.2. To SDK nie deklaruje `SecIdentityCreate`, więc w kopii roboczej dodano samą deklarację. Funkcja istnieje w macOS 14.6.1. Reszta kodu i `build-app.sh` były bez zmian. Paczki zbudowanej w Xcode 27.3 na MacBooku nie uruchomiono.

| Próba | Wynik |
| --- | --- |
| `swift test` przed zmianą klucza | 62 z 65 testów przeszły, 3 pominięto: dwa pomiary formatów, wykonane osobno, i test klucza |
| Klucz w Secure Enclave | **Nie działa.** Tworzenie klucza kończy się błędem `noSEP`, a test klucza jest wtedy pomijany, nie oblany |
| Aplikacja uniwersalna | Uruchamia się, wraca do 123 456 ms w trzecim pliku i 1,25× bez autostartu. Po zamknięciu zapis jest ten sam |
| Połączenie z telefonem w aplikacji przed zmianą klucza | **Wyłączone.** Komunikat „Ten Mac nie ma Secure Enclave.”, brak nasłuchu. Przyciski **Spróbuj ponownie** i **Usuń parowanie i zacznij od nowa…** nie usuwają przyczyny |
| TLS i parowanie z kluczem w pamięci, klient w Pythonie z OpenSSL, 127.0.0.1 | TLS 1.3, parowanie i powrót po restarcie serwera działają. Odrzucono: obcy klucz bez kodu i po sparowaniu, brak certyfikatu, TLS 1.2, zły kod, kod po 121 s, telefon po odłączeniu |
| Systemowy SQLite | 3.43.2 |

**Formaty.** Długości, przewijanie i rozdziały są takie same jak na MacBooku Pro w kroku 1.2: M4B, M4A i WAV z błędem 0 ms, oba MP3 VBR 13 ms. Długość M4A z `asset.duration` też jest o 25 ms za krótka.

| Plik | Prędkość przy 0,5 / 1 / 1,5 / 3× | Granica pliku przy 1,5× | Po restarcie |
| --- | --- | --- | --- |
| M4B | 0,50 / 1,00 / 1,50 / 3,00 | Gra plik 2 | Ta sama pozycja i prędkość, bez autostartu |
| MP3 VBR z Xing | 0,50 / 1,00 / 1,50 / 3,00 | Gra plik 3 | Tak samo |
| MP3 VBR bez Xing | 0,50 / 1,00 / 1,50 / 3,00 | Gra plik 4 | Tak samo |
| M4A | 0,52 / 1,00 / 1,50 / 3,00 | Gra plik 5 | Tak samo |
| WAV | 0,50 / 1,00 / 1,52 / 3,00 | Koniec książki, 300 000 ms | Tak samo |

### Klucz bez Secure Enclave

**Decyzja użytkownika z 31 grudnia 2026:** Mac bez Secure Enclave trzyma klucz w zwykłym pliku z prawami `0600`, poza kopią Time Machine. Skopiowany plik pozwala podszyć się pod tego Maca. MacBook Pro zostaje przy Secure Enclave.

Plik dostaje prawa, zanim trafi do niego klucz. Test klucza nie jest już pomijany na takim Macu. Aplikacja nasłuchuje i po ponownym uruchomieniu ma ten sam klucz.

Przegląd znalazł trzy błędy, które odtworzono i poprawiono:

- Równoczesny pierwszy start dwóch kopii aplikacji mógł zostawić klucz z prawami `0644` i w kopii Time Machine albo dwa różne klucze. Teraz odczyt i zapis klucza blokują folder. W próbie z 8 procesami naraz stary kod zawiódł w 40 z 40 rund, nowy w żadnej. Po 890 przerwaniach procesu przed jego końcem kolejny start zawsze dawał jeden trwały klucz z prawami `0600`, poza kopią. W 6 przypadkach został po systemie pusty plik `.dat.nosync…`, bez klucza.
- Uszkodzona prywatna część klucza przechodziła bez błędu, choć podpisy były wtedy nieprawidłowe. Teraz taki plik daje błąd i nie jest nadpisywany.
- Pierwsza wersja blokady czekała bez limitu na głównym wątku, więc zawieszona druga kopia aplikacji zatrzymałaby sterowanie. Teraz po 1 s pojawia się błąd ze **Spróbuj ponownie**.

Po poprawkach przeszły 64 testy z 66, dwa pomiary formatów pominięto. Nowy kod otwiera klucz zapisany przed poprawkami. Aplikacji i prób z Pixelem 9 po poprawkach nie powtórzono.

**Zapis na Macu z Secure Enclave.** Sprawdzono 31 grudnia 2026 na MacBooku Pro z macOS 27.2.1, kod z `3d48413`. Prób z procesami dokonał tymczasowy program z modułem `Link`, na kopiach plików klucza.

| Próba | Wynik |
| --- | --- |
| `swift test` w Xcode 27.3 | 64 testy z 66 przeszły, w tym oba testy klucza. Pominięto dwa pomiary formatów |
| Dwa klucze zapisane wcześniej przez aplikację | Nowy kod otwiera oba z tym samym kluczem publicznym i nie zmienia plików |
| Klucz zapisany nowym kodem | Prawa `0600`, poza kopią Time Machine. Kod sprzed zmiany też go otwiera, więc cofnięcie nie rozłącza pary |
| 8 procesów naraz, 40 rund | Stary kod zawiódł w 40 rundach, nowy w żadnej |
| Folder klucza zablokowany przez inny proces | Błąd po 1,01 s, klucz bez zmian |

Okna aplikacji ani połączenia z Pixelem 9 z nowym kodem na MacBooku nie uruchomiono.

**Przegląd.** Astra 6.3 i Gemini Neon oceniły zmianę niezależnie, w dwóch rundach. W pierwszej oba wymagały zmian. W drugiej Gemini zatwierdziło zmianę, a Astra wskazała czekanie bez limitu, więc jej ostatnim werdyktem pozostaje CHANGES. Limitu dodanego po tej rundzie nikt już niezależnie nie oceniał.

### Pixel 9 i Mac Pro

Pixel 9 z Androidem 17 (CP4A.261205.008.B2), na ładowarce, w tej samej sieci: telefon przez Wi-Fi, Mac przez `en0`. Użyto kopii testowej z 29 grudnia, zainstalowanej 2 min po ostatniej zmianie kodu Androida. Parowanie sprawdzono z `PairProbe`. Resztę wykonał tymczasowy program z odtwarzaczem, synchronizacją i kluczem aplikacji, sterowany poleceniami zamiast oknem. Grały ciche pliki.

| Próba | Wynik |
| --- | --- |
| Kod ręczny z adresem i przez Bonjour | Sparowano, po jednej próbie |
| Kod błędny i kod po 121 s | Odrzucone, telefon podaje przyczynę |
| Restart aplikacji telefonu i programu Maca | Para zostaje, połączenie wraca po 1–9 s |
| Skan kodu QR z okna prawdziwej aplikacji Maca, wykonany przez użytkownika | Sparowano, para zapisana, połączenie otwarte |
| Odłączenie z Maca | Para znika z obu, telefon podaje przyczynę |
| Przewinięcie w pauzie, w obu kierunkach | To samo miejsce |
| **Synchronizuj**, gdy odbiorca gra, w obu kierunkach | Pytanie, pauza i to samo miejsce |
| Nagły koniec programu Maca, gdy gra telefon | Telefon gra dalej |
| Nagły koniec programu Maca, gdy gra Mac | Telefon milczy. Mac stracił 2,3 s nagrania |
| Przeniesienie przy otwartym pytaniu o miejsce | Odmowa z przyczyną, Mac gra dalej |
| Zgaszony i zablokowany ekran bez sesji na Macu | Rozłączony, zgodnie z D-11 |
| Zgaszony i zablokowany ekran, gdy gra Mac, 90 s | Połączenie trwa |

**Przeniesienie, pierwsze próby na telefonie.** Miejsce i prędkość 1,25× zgodne za każdym razem, nigdy nie grały oba urządzenia. Czas liczono na Macu od pauzy źródła do potwierdzenia startu, z dokładnością do odczytu co 10 ms i opóźnienia sieci. To stan odtwarzaczy, nie pomiar dźwięku.

| Kierunek | Przerwa | Od polecenia do startu |
| --- | ---: | ---: |
| **Przenieś na Maca** | 0,12 s | 0,18 s bez drogi dotknięcia |
| **Przejmij** na Macu | 0,10 s | 0,29 s |
| **Przenieś na telefon** | 0,35 s | 0,55 s |
| **Przejmij z Maca** na telefonie | 0,37 s | 0,41 s bez drogi dotknięcia |
| Na telefon z aplikacją w tle | 0,43 s | 0,50 s |
| Na telefon z zablokowanym ekranem | 0,42 s | 0,72 s |

Wszystkie wartości mieszczą się w celach 500 ms i 2 s, po jednej próbie na wiersz. Telefon w tle i z zablokowanym ekranem ruszył bez dotknięcia powiadomienia, bo wcześniej grał.

Po próbach przywrócono dane kopii testowej razem z parą z MacBookiem. Skan QR użytkownik wykonał później. Stan aplikacji użytkownika był identyczny z kopią sprzed prób.

**Ograniczenia.** Nie sprawdzono: powiadomienia z prośbą o dotknięcie, Doze i telefonu bez ładowarki, zaniku Wi-Fi, słuchawek, rozmowy, wybudzania tego Maca, synchronizacji i przenoszenia z okna aplikacji, widżetu, miniodtwarzacza, słyszalnego dźwięku, energii, prawdziwych książek ani schematu bazy z etapu 2.

**Następny krok.** Z udziałem użytkownika: widżet, pływający miniodtwarzacz i uśpienie Maca.
