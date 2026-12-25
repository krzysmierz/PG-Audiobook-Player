---
name: dev-takeover
description: Przejmij i doprowadź istniejącą pracę do zleconego rezultatu, zachowując autorstwo.
---
# dev-takeover

## 1. Przejmij kontekst

Przeczytaj oryginalny wątek, PR lub gałąź, uwagi review i późniejsze korekty użytkownika. Zweryfikuj handoff na aktualnym kodzie i SHA, również zmianach nieśledzonych. Handoff nie jest dowodem poprawności. Ustal uprawnienia i chroń cudzą pracę.

## 2. Zachowaj autorstwo

Dla zastępczego PR zachowaj oryginalne commity, a własne poprawki dodaj oddzielnie. Respektuj zlecone kontynuowanie tej samej lub zależnej gałęzi. Zachowaj autorów Git i istniejące co-author trailers. W opisie PR podaj oryginalnych twórców i link do źródła. Przy squash dopilnuj zweryfikowanego autorstwa i współautorstwa ludzi. Nie zgaduj adresów. Atrybucja modelu ich nie zastępuje.

## 3. Dokończ cel

Jeśli istnieje gałąź z historią, zastosuj `dev-modernize`, aby ocenić intencję i aktualną bazę. Przed pierwszym commitem sprawdź pliki bezpośrednio i zgłoś brak bazy. Przebuduj to, co konieczne dla tego samego celu, bez utraty zachowań i bez niezamówionych funkcji. Ponownie sprawdź źródłowy PR, który mógł się zmienić. Nie broń istniejącego kodu tylko dlatego, że już powstał.

Niezależnie sprawdź pierwotny problem i realistyczne scenariusze. Same mocki nie dowodzą działania produktu. Jeśli zlecono PR, zastosuj `dev-file-pr`. Monitoring wykonaj przez `dev-babysit-pr`, jeśli objęto go zleceniem, w tym przez zlecenie osiągnięcia gotowości PR. Komentarze obsługuje `dev-leaving-pr-comments`. Merge i zamknięcie oryginału wymagają autoryzacji.

## 4. Raport

Podaj przejęte prace, zmiany, wyniki weryfikacji, zachowane autorstwo, luki i pozostałe decyzje.

[Licencja MIT i autorstwo](LICENSE).
