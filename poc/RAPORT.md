# Raport PoC

## Krok 1.1 · 25 grudnia 2026 · wykonany

**Zadania i bramka.** Przygotowanie do POC-01 i POC-02. Bramka G1 pozostaje otwarta.

**Środowisko.** Pixel 9 z Androidem 17 (poprawki z 5 grudnia 2026), MacBook Pro M2 Pro z macOS 27.2.1. Xcode 27.3, Java 21, Gradle 9.9.4, Kotlin 2.5.0, Media3 1.11.2. Kontrolowane próby na wygenerowanych, cichych plikach WAV i M4A.

| Próba | Android | macOS (M2 Pro) |
| --- | --- | --- |
| Reguła cofania i pozycja globalna, 18 wspólnych przypadków | Zgodne | Zgodne |
| Zabicie procesu w trzecim pliku przy 1,25× | Powrót do ostatniego zapisu, 2,8 s nagrania przed ostatnim odczytem | Tak samo, 3,5 s |
| Start po ponownym uruchomieniu | Bez autostartu | Bez autostartu |
| Przejście M4A → WAV przy 1,25× | Odtwarzanie trwa, prędkość zachowana | Nie sprawdzono |
| Przerwa 2 h, pozycja 40 s w trzecim pliku | Cofnięcie do początku pliku, punkt przerwania zachowany | Nie sprawdzono w aplikacji |
| Usługa odtwarzania i sesja systemowa | Aktywne podczas słuchania | Nie dotyczy |
| Folder użytkownika, 551 MP3 | Wczytany, podane długości wszystkich plików, razem 248,6 h | Nie sprawdzono |

Odtwarzacz na Macu zbudowano też dla Intela, ale nie uruchomiono go na Macu Pro.

**Wnioski dla wymagań**

1. Zapis co 5 s zegara przy prędkości 3,0× mógł oznaczać utratę 15 s książki. Odstęp skraca się teraz razem z prędkością.
2. **[propozycja]** Przerwa liczy się od ostatniej ręcznej zmiany miejsca. Bez tego start po przewinięciu w pauzie cofał się o 3 s z miejsca, które użytkownik dopiero wybrał.
3. Zapis pozycji musi być oddzielony od listy ścieżek. Przy 551 plikach PoC za każdym razem zapisuje 140 KB.
4. Folder z wieloma książkami wczytany jako jedna całość daje oś 248 h. Rozróżnienie **Dodaj bibliotekę** i **Dodaj książkę** musi być widoczne już przy wyborze.

**Ograniczenia.** Długości MP3 pochodzą z dekodera i nie zostały zweryfikowane. Nie sprawdzono M4B, rozdziałów, rzeczywistego dźwięku ani macOS 14. Podczas pierwszej próby na Pixelu użytkownik wybrał własną książkę i skrypt odtworzył jej fragment. Plików źródłowych nie zmieniano, a stan aplikacji przywrócono.

**Odtworzenie.** Komendy zawiera [AGENTS.md](../AGENTS.md#verification).

**Następny krok.** POC-01 na rzeczywistych próbkach.
