---
name: dev-file-pr
description: Utwórz lub zaktualizuj PR na zlecenie, z dowodami i kontrolą zakresu.
---
# dev-file-pr

## 1. Sprawdź zakres i powiązanie

Agent główny ustala autoryzację push i publikacji, właściwą bazę, gałąź i istniejący PR. Porównaj diff z celem, sprawdź stan Git i nieśledzone pliki. W T3 sprawdź dostępne powiązanie wątku, repozytorium, gałęzi i PR przed publikacją oraz po niej. Po utworzeniu lub przejęciu PR albo po push od razu użyj `link_pull_request` lub `link_pull_requests` z URL, jeśli narzędzie jest dostępne i powiązanie nie zostało utworzone automatycznie. Sam odczyt PR nie wymaga tworzenia powiązania. Jeśli nie można go potwierdzić, nie zakładaj poprawności i zgłoś lukę. Zapobiegaj duplikatom.

## 2. Przygotuj tytuł i opis

Przejrzyj konwencje historii. Tytuł opisuje efekt. Źle brzmi „zmień kompresję websocket”. Lepiej „zmniejsz rozmiar ramek websocket o 70%”, jeśli potwierdza to pomiar. Zacznij problemem użytkownika, potem krótko rozwiązaniem. Unikaj inwentarza plików.

```md
## Problem
<Konkretny objaw i jego wpływ>

## Zmiana
<Jak rozwiązano problem i istotny kompromis>

## Weryfikacja
<Uruchomione kontrole, wynik i dowody przed/po>
<Testy pozostawione albo informacja o ich braku i inne dowody>

## Ryzyko i wycofanie
<Ryzyko, ograniczenia i sposób wycofania>

<Zweryfikowane autorstwo współtwórców i atrybucja wymagana przez projekt>
```

Dołącz zrzuty, jeśli pomagają i można je bezpiecznie opublikować. Nie zgaduj modelu ani autorstwa. Sprawdź tytuł, opis, cytaty i załączniki pod kątem sekretów i prywatnych danych.

## 3. Publikuj i potwierdź

Wybierz draft lub gotowy PR zgodnie ze zleceniem i projektem. Przed push sprawdź auto-merge i kolejkę, aby uniknąć niezamierzonego merge. Utwórz albo zaktualizuj właściwy PR. Jeśli API zwróci błąd lub limit, najpierw sprawdź, czy operacja mimo błędu nie utworzyła PR. Dopiero po wykluczeniu duplikatu użyj dostępnej autoryzowanej alternatywy. W przeciwnym razie zgłoś błąd i nie powtarzaj w ciemno.

Potwierdź link, SHA, bazę, status draft i powiązanie T3, jeśli dostępne. Nie dodawaj komentarza bez zlecenia. Jeśli monitoring jest objęty zadaniem, kontynuuj przez `dev-babysit-pr`.

[Licencja MIT i autorstwo](LICENSE).
