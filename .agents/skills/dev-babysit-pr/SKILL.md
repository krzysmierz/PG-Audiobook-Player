---
name: dev-babysit-pr
description: Monitoruj wskazany PR na wyraźne zlecenie użytkownika i zgłaszaj status kontroli oraz wymagane działania.
---
# dev-babysit-pr

## 1. Rozpocznij lub wznów obserwację

Agent główny ustala PR, bazę, zakres, uprawnienia i aktualny head SHA. Monitoring obejmuje wyraźne zlecenie osiągnięcia gotowości PR. Najpierw odczytaj istniejące kontrole i uwagi. W T3 utwórz najwyżej jeden watcher przez `watch_pull_request`, po czym zakończ turę. Po wznowieniu obsłuż zdarzenie. Jeśli praca nadal czeka na kontrole lub review, wywołaj ponownie `watch_pull_request` zgodnie z regułami T3. Przed zakończeniem obserwacji, blokadą lub pytaniem użyj `unwatch_pull_request`. Nie stosuj pollingu, pętli sleep ani pr-wait. Gdy watcher jest niedostępny, podaj ostatni potwierdzony stan i brak możliwości dalszego oczekiwania.

## 2. Oceń każde zdarzenie

Odczytaj bieżący SHA, stan PR, bazę, konflikty i kontrole. Po zmianie SHA poprzednie wyniki nie potwierdzają nowego kodu. Sprawdź wymagane kontrole dla nowego SHA i ponownie oceń istotne starsze uwagi. Zamknięty lub scalony z zewnątrz PR zatrzymuje pracę i obserwację. Zgłoś faktyczny stan, nie deklaruj, że pozostaje niescalony. Draft lub WIP nie jest gotowy. Nie zmieniaj statusu bez autoryzacji.

Rozróżnij wymagane kontrole i boty od doradczych według polityki projektu. Nie oczekuj doradczego bota jako warunku gotowości. Sprawdź każdą uwagę w kodzie. Fałszywą uwagę wyjaśnij dowodami, a odpowiedź i rozwiązanie wątku wykonuj tylko po autoryzacji przez `dev-leaving-pr-comments`. Jeśli wymaganej kontroli brak, jej stan jest nieznany, a nie zielony. Jeśli projekt nie ma CI, podaj ten fakt i zastosowane lokalne dowody.

## 3. Rozwiąż tylko zlecone problemy

Rozróżnij błąd produktu, awarię infrastruktury i podejrzenie niestabilności CI. Dla niestabilności przedstaw dowód, na przykład identyczny SHA z różnymi wynikami oraz log wskazujący awarię usługi. Bez dowodu zgłoś niepewność. Ponowienie CI, poprawka, push i komentarz wymagają właściwych uprawnień. Wykonaj zlecone poprawki i ponownie je sprawdź. Przy istotnym rozszerzeniu zakresu uzgodnij dalsze kroki z użytkownikiem.

Sprawdź aktualność bazy i zmiany plików od rozgałęzienia. Przy BEHIND, DIRTY albo zmianach bazy w dotkniętych plikach oceń konsekwencje i zastosuj `dev-modernize`. Rebase i push wyłącznie w autoryzowanym zakresie. Jeśli inna praca czyni PR zbędnym, zakończ watcher i zgłoś dowody, bez zamykania PR.

Przykład decyzji. Wymagany test padł na aktualnym SHA, a log pokazuje błąd produktu. Jeśli poprawki są objęte zleceniem i uprawnieniami, wprowadź je i sprawdź, wykonaj autoryzowany push i po zmianie SHA czekaj na nowe wyniki. Przy samej obserwacji zgłoś problem bez zlecania poprawek. Zielony wynik sprzed push nie wystarcza.

## 4. Zakończ

Przy zdarzeniu niewymagającym działania zakończ turę bez komunikatu o samym oczekiwaniu. Przed końcowym statusem ponownie odczytaj stan PR i aktualny SHA. W razie limitu API lub awarii watchera zgłoś błąd i ostatni potwierdzony stan. Przy gotowości lub blokadzie zatrzymaj watcher i podaj SHA, kontrole, wymagane zgody, uwagi i pozostałą decyzję. Nie wykonuj merge.

[Licencja MIT i autorstwo](LICENSE).
