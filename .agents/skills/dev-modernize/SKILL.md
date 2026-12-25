---
name: dev-modernize
description: Oceń aktualność i dalszy los istniejącej gałęzi względem właściwej bazy przed jej kontynuacją.
---
# dev-modernize

## 1. Chroń pracę i zapisz stan

Przeczytaj profil, cel, pełny diff i uwagi PR. Sprawdź `git status --short`, również pliki nieśledzone, właściwą bazę oraz aktualność lokalnych i zdalnych referencji. Jeśli drzewo jest brudne lub używane, nie czyść go i nie przenoś cudzych zmian. Do autoryzowanej zmiany użyj oddzielnego worktree utworzonego z właściwego commita.

Przed jakąkolwiek modyfikacją zapisz SHA starej końcówki, dawnej podstawy i docelowej bazy. Jeśli możliwy jest push, odczytaj i zapisz także oczekiwany zdalny SHA dokładnego refa PR. Nie zgaduj refa ani SHA. Pobranie danych zdalnych wymaga uprawnień. Gdy stan zdalny jest nieznany albo uległ zmianie, zatrzymaj się i ponownie oceń.

## 2. Oceń intencję i zmiany bazy

Sprawdź commity i dostępne PR od rozgałęzienia. Czy problem już rozwiązano lub usunięto? Czy zmieniły się API, typy, schematy, własność lub niezmienniki? Czy kod przeniesiono, usunięto lub uproszczono? Czy stara zmiana przywróciłaby niechciane zachowanie albo dublowała nowe rozwiązanie? Czysty rebase nie dowodzi zgodności.

Wybierz **MODERNIZE**, gdy cel i kształt nadal pasują. Wybierz **REWORK**, gdy cel pozostaje ważny, ale potrzebna jest przebudowa. Opisz najmniejszą przebudowę i nie pushuj jej bez zlecenia. Wybierz **CLOSE**, gdy praca jest zastąpiona lub niepotrzebna. Podaj dowód i nie zamykaj bez autoryzacji.

## 3. Wykonaj tylko autoryzowaną zmianę

Dla MODERNIZE zastosuj rebase na zapisaną bazę, zachowując intencję i nowe niezmienniki. Konflikt architektoniczny może zmienić decyzję na REWORK. Porównaj serie i końcowy diff, podstawiając zapisane SHA.

```sh
git range-diff <stara-podstawa>..<stary-head> <nowa-baza>..HEAD
git diff <nowa-baza>...HEAD
```

Uruchom odpowiednie testy. Jeśli autoryzowano wymuszony push, sprawdź ponownie zdalny ref. Jeśli jego SHA różni się od zapisanego, przerwij. Ustal zdalne repozytorium gałęzi PR, które może być forkiem i nie musi nazywać się origin. Przykład jawnego zabezpieczenia dla właściwego zdalnego refa.

```sh
git push --force-with-lease=refs/heads/<galaz>:<oczekiwany-zdalny-sha> <remote-pr> HEAD:refs/heads/<galaz>
```

Odrzucenie lease wymaga zatrzymania i ponownej oceny, nigdy obejścia. Nie scalaj, nie zamykaj ani nie zmieniaj bazy PR bez autoryzacji.

## 4. Raport

Zacznij od MODERNIZE, REWORK lub CLOSE i powodu. Podaj link, istotne zmiany bazy, wynik rebase i porównania, testy, stan push oraz niezweryfikowane kwestie.

[Licencja MIT i autorstwo](LICENSE).
