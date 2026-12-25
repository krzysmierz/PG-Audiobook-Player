---
name: dev-review-loop
description: Prowadź ograniczoną pętlę niezależnego review istotnej zmiany, gdy ryzyko ją uzasadnia.
---
# dev-review-loop

## 1. Przygotuj zakres

Agent główny ustala ryzyko, cel, wyłączenia i punkt bazowy. Sprawdza `git status --short`, również nieśledzone pliki i nakładające się cudze zmiany. Dla gałęzi ustal właściwą bazę i jej aktualny dostępny ref, a następnie punkt porównania przez `git merge-base HEAD <ref-bazy>`. Dla samych niezatwierdzonych zmian użyj HEAD, jeśli istnieje. Przed pierwszym commitem przekaż pliki bezpośrednio i pomiń polecenia wymagające HEAD. Jeśli baza nie istnieje lub nie daje się ustalić, zgłoś ograniczenie i nie wymyślaj SHA. Jeśli diff jest pusty, sprawdź również staged i nieśledzone pliki. Gdy nie ma zmian do oceny, zakończ bez review. Przed review uruchom właściwe kontrole i zapisz wyniki. Jeden niezależny reviewer działa tylko do odczytu i nie deleguje. Domyślny budżet to przegląd i jedna ponowna ocena. Więcej rund wymaga lokalnej zasady lub zlecenia. Limit nie oznacza zatwierdzenia.

## 2. Przekaż gotowy brief

Uzupełnij i przekaż poniższy tekst. Jeśli repozytorium nie ma jeszcze commita, wpisz „brak bazy” i zastąp polecenie porównania odczytem wskazanych plików. Komenda `git diff <baza>` obejmuje zmiany staged i unstaged względem bazy. Nieśledzone pliki trzeba osobno przeczytać, ponieważ diff ich nie pokazuje.

```text
Tylko review. Nie edytuj, nie commituj, nie pushuj, nie komentuj PR i nie deleguj.
Repozytorium: <ścieżka bezwzględna>
Baza: <SHA lub HEAD dla samych niezatwierdzonych zmian>
Zakres: <ścieżki i wyłączenia>
Intencja i wymagania: <opis oraz źródło specyfikacji>
Kontrole: <wyniki, brakujące i wcześniej niesprawne>

Porównaj: git diff <baza> -- <ścieżki>
Stan także nieśledzone: git status --short
Przeczytaj zawartość właściwych nieśledzonych plików i otaczający kod.
Oś Standards: zgodność z udokumentowanymi standardami, realne błędy i zbędny kod.
Oś Spec: spełnienie wymagań, pominięcia i niezamówiony zakres.
Nie traktuj samego stylu ani nieuzasadnionych hipotetycznych przypadków jako istotnej usterki. Realistyczne rzadkie zdarzenie o dużych konsekwencjach oceń według skutku i dowodów, a nie częstotliwości samej w sobie.
Test proponuj tylko z realistyczną regresją i uzasadnieniem luki w obecnych kontrolach.
Nadaj stabilne ID, priorytet według skutku i podaj dowód oraz najmniejszą poprawkę.
Wynik: APPROVE, CHANGES lub NIE DA SIĘ OCENIĆ z powodem.
Format: R1 [blokujące|istotne|drobne] [Standards|Spec] plik:linia — problem i skutek. Dowód: ... Poprawka: ...
```

Przykład. `R1 [istotne] [Spec] src/save.ts:42 — ponowne zapisanie usuwa nazwę. Dowód: scenariusz edycji istniejącego rekordu. Poprawka: zachować poprzednią nazwę.` Priorytet zależy od faktycznego skutku, nie samej etykiety reviewera. Jeśli nie odnaleziono specyfikacji w zgłoszeniach, wskazanej ścieżce ani dokumentach gałęzi, ustal ją lub jawnie zgłoś brak oceny osi Spec.

## 3. Rozstrzygnij ustalenia

Agent główny sprawdza dowody dla każdego ID, wprowadza najmniejsze uzgodnione poprawki i wykonuje właściwe kontrole. Drobne uwagi i te poza zakresem można odrzucić z uzasadnieniem. Sporne odrzucaj z konkretnym plikiem, wynikiem lub reprodukcją. Jeśli zmiany znacząco zwiększają zakres, zatrzymaj się i zgłoś decyzję.

## 4. Ponów ocenę delty

Kolejna runda ma sens przy otwartych istotnych kwestiach lub zmianie zachowania. Przekaż oryginalny brief oraz wypełniony stan.

```text
Poprzednia runda: <numer, werdykt, SHA lub zapisany diff>
R1: <poprawione/sporne/otwarte>, dowód: <wynik lub plik>
R2: <stan i dowód>
Delta od poprzedniego przeglądu: <SHA lub diff i lista zmian>
Nowe kontrole: <wyniki>
Oceń tylko otwarte ID i zmieniony kod. Dla każdego starego ID podaj resolved albo still open z powodem.
```

APPROVE wymaga braku otwartych blokujących i istotnych ustaleń dla aktualnego diffu oraz wystarczających dowodów. CHANGES oznacza takie otwarte ustalenie. NIE DA SIĘ OCENIĆ oznacza brak niezbędnych danych lub dostępu. Przy sporze albo końcu budżetu podaj obie strony i decyzję użytkownikowi. Samo formatowanie, dokumentacja lub drobne uwagi nie wymagają kolejnej rundy. Nie pushuj podczas pętli. Raportuj rundy, model jeśli znany, rozmiar diffu przed i po, zmiany, spory i luki.

[Licencja MIT i autorstwo](LICENSE).
