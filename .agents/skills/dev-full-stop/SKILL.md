---
name: dev-full-stop
description: Przygotuj gotowy do ręcznego merge PR, gdy użytkownik wyraźnie zleca przygotowanie takiego PR.
---
# dev-full-stop

## 1. Zakres i gałąź

Użyj tylko przy wyraźnym zleceniu przygotowania PR do ręcznego merge. Obejmuje ono oczekiwanie na CI i review potrzebne do ustalenia gotowości, o ile dostępny jest watcher. Nie obejmuje merge. Agent główny odpowiada za zmiany, testy, PR i obserwację. Ustal uprawnienia, profil, bazę i istniejący PR. Nie pushuj do gałęzi domyślnej. Gdy jesteś na niej, utwórz gałąź zadania w autoryzowanym zakresie.

## 2. Dokończ i udowodnij

Rozwiąż cel minimalnym zakresem. Sprawdź rzeczywisty scenariusz, reprodukcję przed i po, właściwe testy i stan drzewa. Przejrzyj diff względem właściwej bazy oraz pliki nieśledzone. Wyklucz cudze i przypadkowe zmiany. Zapisz wyniki i luki. Nie przedstawiaj niewykonanych kontroli jako sukcesu.

## 3. Opublikuj

Przed push sprawdź auto-merge i kolejkę. Jeśli push lub ukończenie kontroli może wywołać merge, zatrzymaj się do ustalenia bezpiecznej autoryzowanej ścieżki. Nie włączaj auto-merge, nie wchodź do kolejki i nie scalaj. Nie zmieniaj istniejącej kolejki ani auto-merge bez uprawnień. W razie potrzeby zastosuj `dev-modernize` do oceny bazy. Przez `dev-file-pr` utwórz lub zaktualizuj PR w autoryzowanym zakresie. Sprawdź właściwy SHA, bazę i link.

## 4. Doprowadź do bramki

Zastosuj `dev-babysit-pr`. Nie kończ po pierwszym odczycie oczekującego CI. W T3 Agent główny obsługuje obecne wyniki, uruchamia jeden watcher i kończy turę, a kolejne zdarzenia prowadzą do dalszych działań lub oczekiwania. Po zmianie SHA wymagaj nowych wyników dla aktualnego kodu. Jeśli brak watchera, podaj ostatni stan i ograniczenie.

Gotowy oznacza otwarty PR na właściwej aktualnej bazie, bez konfliktu, poza kolejką i z wyłączonym auto-merge, bez draft/WIP, z udanymi wymaganymi kontrolami aktualnego SHA i wymaganym zatwierdzeniem człowieka. Jeśli projekt nie ma CI, jawnie podaj ten fakt i dowody lokalne. Jeśli projekt nie wymaga review, nie wymyślaj tego warunku. Jeśli wymaga zgody człowieka, zakończ obserwację i przekaż oczekiwanie na zgodę. Nie traktuj jej braku jako zatwierdzenia.

Najpierw obsłuż możliwe do naprawy problemy w granicach zlecenia i uprawnień, a następnie ponownie sprawdź bramkę. Nieudana wymagana kontrola, konflikt, odrzucony review, rzeczywiste wymagane nierozwiązane uwagi, nieznany stan lub brak uprawnień pozostające po tej ocenie oznaczają blokadę. Jeśli PR został scalony lub zamknięty z zewnątrz, zatrzymaj pracę i obserwację oraz zgłoś faktyczny stan. Draft/WIP wymaga decyzji według zlecenia i uprawnień. Zwykłe pytanie użytkownika nie zmienia statusu WIP. Gdy użytkownik zleci zmiany, wykonaj je i ponownie sprawdź bramkę. Nie zmieniaj draftu ani tytułu automatycznie.

## 5. Przekaż wynik

Przed podaniem statusu ponownie odczytaj aktualny SHA i stan PR. Zatrzymaj watcher przy zakończeniu lub blokadzie. Podaj link, SHA, gotowy / oczekuje / zablokowany albo faktyczny stan scalonego lub zamkniętego PR, wyniki, review, ryzyka, status draft/WIP, auto-merge i kolejki. Informację o niescaleniu podaj tylko po jej potwierdzeniu. Przy niejasności przedstaw rekomendowaną decyzję.

[Licencja MIT i autorstwo](LICENSE).
