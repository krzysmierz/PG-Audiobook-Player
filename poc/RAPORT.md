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
