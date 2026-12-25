---
name: dev-catch-up
description: Odtwórz kontekst starszego zadania i przedstaw decyzję DROP lub CONTINUE.
---
# dev-catch-up

## 1. Ustal fakty

Przeczytaj właściwe instrukcje, profil, wskazany wątek, PR i zgłoszenia. Jeśli jest Git, sprawdź stan drzewa, gałąź, diff i dostępne referencje. Odróżnij zmiany nieśledzone i pracę innych osób. Bez Git korzystaj z dostępnych plików i materiałów, zgłoś ograniczenie. Dane zdalne mogą być nieaktualne. Pobieraj je zgodnie z uprawnieniami.

Sprawdź, czy problem nadal występuje, czy PR jest scalony lub zamknięty, czy baza zawiera rozwiązanie oraz czy inny współtwórca nie jest dalej. DROP wybierz tylko przy jasnym dowodzie zbędności. W przypadku niepewności wybierz CONTINUE. Domyślnie wykonuj wyłącznie odczyt.

## 2. DROP

1. Wskaż dowody i rzeczy do ewentualnego zamknięcia. Dopiero po autoryzacji zamknij wskazane własne PR i zbędne zgłoszenia z krótkim powodem. Nigdy nie zamykaj cudzego PR. Wspólne zgłoszenie pozostaw otwarte, jeśli ma je rozwiązać inny otwarty PR.
2. Autoryzowane powiadomienie w cudzym PR przygotuj przez `dev-leaving-pr-comments`. Podaj odnośnik do zamykanej pracy i powód.
3. Wyłącznie po autoryzacji zatrzymaj zasoby tej pracy po zapisanych identyfikatorach. Dla PID najpierw sprawdź komendę. Nie używaj portu ani wzorca nazwy. Zakończ istniejący watcher przez `unwatch_pull_request`. Wspólne zasoby, nieznane identyfikatory i cudze zmiany pozostaw nietknięte.
4. W T3 wykonaj settle tylko na osobne zlecenie i po powodzeniu wszystkich wymaganych operacji. Po częściowym błędzie zachowaj wątek i podaj, co się udało, co nie oraz jak bezpiecznie wznowić. Nie przedstawiaj częściowego wyniku jako zakończonego.

## 3. CONTINUE

Oceń zmiany bazy i architektury. W razie potrzeby zastosuj `dev-modernize`, którego procedura chroni brudne drzewo i nie udziela zgody na rebase lub push. Jeśli cel jest aktualny, ale rozwiązanie nie pasuje, opisz najmniejszą przebudowę. Przy brudnym drzewie nie przenoś ani nie cofaj cudzych zmian, a ewentualne wznowienie wykonaj w oddzielnej kopii roboczej po sprawdzeniu jej granic. Sama prośba o kontekst nie autoryzuje zmian.

## 4. Raport ELI5

W czterech krótkich punktach podaj decyzję DROP lub CONTINUE z powodem, czym jest zadanie i dlaczego ma znaczenie, stan i linki wraz z niepewnością, 1–3 przeszkody oraz jeden zalecany następny krok. Nie przepisuj logu commitów.

[Licencja MIT i autorstwo](LICENSE).
