# PG Audiobook Player — zapis decyzji z wywiadu

**Wywiad zamknięty na Q215.** Odpowiedzi z 18 rund uwzględniono w [specyfikacji produktu](README.md). Q216–Q231 pozostały bez odpowiedzi i nie tworzą wymagań. Nie wznawiać automatycznie kolejnej rundy.

To zapis historyczny. Późniejsze odpowiedzi zastępują wcześniejsze ustalenia w kwestiach opisanych w [rejestrze decyzji](README.md#rejestr-decyzji-i-pytań). W szczególności Q135–Q137 i Q145–Q146 rozstrzygają rolę Synology po Q114 i Q125. [Backlog](README.md#backlog-priorytetowy) i kryteria odbioru obowiązują w README.

## Odpowiedzi z rund 1–18

W pierwszej odpowiedzi numer 8 uzupełniał Q7 o perspektywę po MVP. Właściwe Q8 rozpoczęło rundę 2. Q18 potwierdzono w rundzie 4.

### Runda 1 · Q1–Q7 · Cel i granice

- **Q1–Q3.** Najważniejsze są płynna kontynuacja i intuicyjne przełączenie urządzenia jednym przyciskiem. Automatyczna synchronizacja po odzyskaniu połączenia i ręczne **Synchronizuj** bez autostartu. Początkową zgodę na zależność od NAS zmieniono w Q102 i Q114–Q120.
- **Q4–Q5.** W MVP gwarancja precyzyjnej synchronizacji dla identycznych kopii. Inne podziały plików, transkodowanie i różne wydania poza tą gwarancją. Nigdy nie dopasowywać po samym tytule. Dopuszczalne dotknięcie powiadomienia, gdy system blokuje start.
- **Q6–Q7.** Pilot Androida do Maca na ekranie blokady przechodzi do P1. Do MVP projekt osobisty dla jednego użytkownika. Dalszy rozwój zależy od jakości implementacji.

### Runda 2 · Q8–Q17 · Codzienne słuchanie

- **Q8–Q11.** Po imporcie domyślnie odtwarzacz ostatniej książki. Z obu stron jeden przycisk zależny od sytuacji, np. **Przenieś na telefon**, **Przejmij z Maca**, **Kontynuuj tutaj**. Ręczne **Synchronizuj** jako akcja dodatkowa. Bez potwierdzenia, poza konfliktem, ryzykiem utraty postępu lub wymogiem systemu.
- **Q12.** Wstępne interwały do pomiarów to zapis lokalny co 5 s i LAN co 15 s. Pauza, przewinięcie i zmiana rozdziału wywołują natychmiastowy zapis i próbę synchronizacji. Transfer zapisuje dokładną pozycję końcową. Po odzyskaniu sieci synchronizacja automatyczna.
- **Q13–Q14.** Cofanie przy wznowieniu do 30 s przerwy wynosi 0 s, powyżej 30 s do mniej niż 5 min wynosi 3 s, od 5 min do godziny włącznie wynosi 10 s, powyżej godziny wynosi **180 s**. Aktywny transfer bez cofania. Globalna prędkość domyślna i synchronizowana prędkość każdej książki.
- **Q15–Q17.** Najdalsze rzeczywiście przesłuchane miejsce wyznacza postęp. Celowe cofnięcie służy powtórzeniu fragmentu. Zasady konfliktu doprecyzowano w Q18–Q23. Jedna aktywna sesja w połączonym systemie, nawet dla różnych książek. Offline urządzenia działają niezależnie. Akcja **Cofnij** i historia istotnych zmian.

### Runda 3 · Q18–Q27 · Pamięć odtwarzacza

- **Q18–Q19.** Osobno aktualne miejsce, najdalszy postęp i tymczasowy punkt sprzed automatycznego cofnięcia. Po niezależnych zmianach offline wygrywa najdalszy rzeczywisty postęp, gdy oba urządzenia są zatrzymane. Obie pozycje zostają w historii. Chronić aktywne słuchanie.
- **Q20–Q22.** Sam skok do przodu nie zwiększa postępu. Po dużym skoku wymagane 30 s słuchania lub jawna akceptacja. Po ręcznym cofnięciu wznowienie z miejsca przypominania z opcją powrotu do najdalszego postępu. Transfer zachowuje bieżące miejsce i prędkość, także przy powtarzaniu fragmentu.
- **Q23–Q24.** Cofnięcia automatyczne nie kumulują się. Zachować pierwotny punkt przerwania do jego ponownego osiągnięcia. Granice doprecyzowano w Q28–Q29.
- **Q25–Q27.** **Rozpocznij ponownie** tworzy nowy cykl z własnym postępem i zachowuje poprzednią historię. Ukończenie po końcu ostatniej ścieżki lub ręcznie, z możliwością cofnięcia. Wspólne ustawienia progów i czasów cofania, wyłączenie i przywracanie domyślnych wartości.

### Runda 4 · Q28–Q37 · Biblioteka

- **Q28–Q29.** Automatyczne cofanie zatrzymuje się na początku rozdziału. Może przejść przez granicę pliku w tym samym rozdziale. Przy braku rozdziałów granicą jest początek pliku.
- **Q30–Q32.** Rekurencyjne skanowanie folderów, płyt i pojedynczych plików. Pliki źródłowe tylko do odczytu. Dane w bazie aplikacji. Odświeżanie przy uruchomieniu, powrocie i ręcznie, bez ciągłego skanowania.
- **Q33–Q34.** Wspólny katalog z dostępnością na urządzeniach, domyślnie pozycje lokalne. Serie, numery tomów i grupowanie już w MVP.
- **Q35–Q37.** Edycja tylko tytułu, autora, okładki z pliku, serii i numeru tomu. Bez ręcznej zmiany lektora, języka i roku. W MVP bez internetowego pobierania danych. Odrzucono bezwarunkowe zachowanie historii po usunięciu książki. Obowiązują Q38–Q40 i Q123.

### Runda 5 · Q38–Q47 · Zarządzanie danymi

- **Q38–Q40.** Dane pozostają przy choć jednej kopii. Po usunięciu ostatniej kopii trwałe usunięcie danych wymaga potwierdzenia. Brak uprawnień, niedostępność, zmiana nazwy lub nieudane skanowanie nie wystarczają. Pliki usuwa użytkownik poza aplikacją.
- **Q41–Q43.** Ręczna zmiana kolejności ścieżek bez modyfikowania plików. Synchronizacja zoptymalizowanej okładki. Ręczne metadane mają pierwszeństwo do wybrania **Przywróć dane z plików**.
- **Q44–Q45.** Bez ręcznego łączenia i rozdzielania książek. Ręczne rozdziały w MVP, potwierdzone w Q48.
- **Q46–Q47.** Po ukończeniu tomu proponować dostępny lokalnie następny tom bez autostartu. Jedna seria na książkę, dopuszczalne numery 0 i ułamkowe.

### Runda 6 · Q48–Q60 · Obsługa odtwarzacza

- **Q48–Q49.** Podczas słuchania **Dodaj rozdział** w bieżącym miejscu, nazwa, edycja, usuwanie i synchronizacja. **Dodaj bibliotekę** automatycznie wykrywa książki. **Dodaj książkę** traktuje wskazany folder z podfolderami jako jedną książkę.
- **Q50–Q54.** Dwa suwaki dla rozdziału lub pliku oraz całej książki, ochrona przed przypadkowym dużym skokiem. Poprzedni, cofnięcie, odtwarzanie/pauza, przewinięcie, następny. Domyślnie ±15 s. Niezależne synchronizowane wartości 5, 10, 15, 30, 60, 120 lub 180 s. Przytrzymanie przyspiesza przewijanie z podglądem, zwolnienie przywraca stan. Po ponad 5 s poprzedni wraca do początku rozdziału, kolejne kliknięcie do poprzedniego.
- **Q55–Q57.** Prędkość 0,5–3,0× co 0,05×, domyślnie 1,0×, szybki wybór 1,0 / 1,1 / 1,2 / 1,25 / 1,5 / 1,75 / 2,0×. Zachować wysokość głosu. Eksponować czas pozostały z uwzględnieniem prędkości. Bez przewidywanej godziny zakończenia.
- **Q58–Q60.** Bez własnych skrótów klawiaturowych i gestów na okładce. Miniodtwarzacz macOS z opcją zawsze na wierzchu, widżet i sterowanie przy notchu doprecyzowano w Q61–Q63.

### Runda 7 · Q61–Q74 · Integracje systemowe

- **Q61–Q63.** Preferowany miniodtwarzacz przy notchu po PoC. Klasyczny wariant również na monitorach zewnętrznych. Osobny widżet macOS w MVP. Pasek menu z odtwarzaniem, przewijaniem, transferem, otwarciem okna i zakończeniem aplikacji.
- **Q64–Q68.** Zamknięcie okna pozostawia odtwarzacz aktywny. Bez uruchamiania przy logowaniu. Obsługa systemowych klawiszy multimedialnych. Podczas odtwarzania zapobiegać automatycznemu uśpieniu, pozwolić wygasić ekran. Przy uśpieniu pauza, zapis i próba synchronizacji, po wybudzeniu bez autostartu. Zamknięcie pokrywy bez uśpienia dopuszcza dalsze słuchanie.
- **Q69–Q71.** Na Androidzie pauza przy rozmowie i wznowienie po niej tylko jeśli wcześniej grało, użytkownik nie zatrzymał, słuchawki pozostały podłączone i sesji nie przejął Mac. Odłączenie słuchawek lub utrata wyjścia audio na obu platformach oznacza pauzę i zapis. Ponowne połączenie bez autostartu.
- **Q72–Q74.** Transfer respektuje lokalne wyjście audio. Utrata priorytetu audio na rzecz innego odtwarzacza oznacza pauzę i ręczne wznowienie. Lokalne sterowanie na ekranie blokady Androida w MVP, zdalny pilot do Maca w P1.

### Runda 8 · Q75–Q86 · Interfejs

- **Q75–Q80.** Kierunek A, minimalistyczny premium. Najpierw funkcjonalność, jakość obsługi i ergonomia danej platformy. Dedykowany spójny wygląd po MVP. Motyw systemowy, jasny lub ciemny per urządzenie. Bez kolorów pobieranych z okładki. Okładka może być ukryta. Na Macu układ wielokolumnowy z ukrywanymi panelami nawigacji i rozdziałów.
- **Q81–Q84.** Biblioteka wyłącznie w formie listy. Kontynuowane i ostatnio dodane książki, filtry stanu, serii, autorów i dostępności. Kompaktowy odtwarzacz przy przeglądaniu biblioteki i ustawień. Dyskretny stan synchronizacji, wyraźne problemy wymagające reakcji.
- **Q85–Q86.** Bez dekoracyjnych animacji. Priorytetem są szybkość, płynność, pamięć i energia. Interfejs MVP po polsku, teksty w zasobach przygotowanych na tłumaczenia.

### Runda 9 · Q87–Q99 · Przełączanie

- **Q87–Q89.** Przycisk zawsze w tym samym miejscu, również przy niedostępności, braku książki lub trwającym transferze. Źródło gra do potwierdzenia gotowości odbiorcy i sprawdzenia plików. Potem pauza, zapis finalnej pozycji, start odbiorcy i potwierdzenie faktycznego odtwarzania. Cele do pomiarów przy gotowych urządzeniach w sprawnym LAN to ≤ 2 s od kliknięcia i ≤ 500 ms przerwy w dźwięku. Pierwszeństwo mają poprawna pozycja i brak podwójnego audio.
- **Q90–Q92.** Automatyczne wznowienie źródła tylko po potwierdzonym braku startu odbiorcy i braku późniejszej akcji użytkownika. Przy nieznanym wyniku lub utracie ACK źródło pozostaje w pauzie do weryfikacji. Polecenie wygasa po 10 s, bez późnego startu. Postęp jest trwały.
- **Q93–Q94.** Próba wybudzenia Maca w MVP zgodnie z Q100–Q101. Jeśli Android wymaga dotknięcia powiadomienia, Mac gra do potwierdzenia gotowości. Dopiero wtedy transfer z bieżącej pozycji. Powiadomienie ma osobny ograniczony termin, konkretnej wartości nie ustalono.
- **Q95–Q97.** Otwarta, zatrzymana inna książka nie blokuje transferu. Zapisać jej pozycję. Głośność lokalna. Podczas pauzy **Kontynuuj na telefonie** lub odpowiednik na Macu uwzględnia inteligentne cofanie.
- **Q98–Q99.** W MVP informacja o aktywnym urządzeniu i przejęcie. Pilot w otwartej aplikacji w obu kierunkach w P1. Dokładnie dwa aktywnie sparowane urządzenia, jeden Android i jeden Mac.

### Runda 10 · Q100–Q113 · Synology i dostęp

- **Q100–Q101.** **Wybudź i przenieś** to jedno kliknięcie. Telefon gra podczas próby wybudzenia i czeka maksymalnie 30 s. Po gotowości osobny transfer z własnym terminem ważności. Po niepowodzeniu telefon gra dalej. Obsłużyć potwierdzone konfiguracje, pokazać ograniczenia. Brak wsparcia wybudzania w określonych warunkach nie blokuje MVP.
- **Q102–Q103.** Użytkownik zastrzegł, że połączenie Androida i Maca w jednej sieci ma wystarczyć bez Synology. Q115 wybiera drogę bezpośrednią. DS218+ przechowuje wspólny katalog, metadane, zoptymalizowane okładki, strukturę i identyfikatory plików, rozdziały, postęp, historię, prędkość, wspólne ustawienia i dostępność. Bez audio, surowych ścieżek lokalnych i głośności.
- **Q104–Q107.** Wykrywanie koordynatora w LAN z ręcznym adresem awaryjnym. Proponowany przebieg zaakceptowany w Q105 obejmuje jednorazowy kod instalacyjny dla pierwszego urządzenia, **Dodaj telefon** na Macu, jednorazowy QR ważny 2 minuty, potwierdzenie i ręczny kod awaryjny. Po sparowaniu bez logowania, z własnymi danymi uwierzytelniającymi urządzeń. Q107 i Q121 odrzucają szyfrowanie na tym etapie. Uwierzytelnianie nadal wymagane.
- **Q108–Q109.** Odłączenie zgubionego lub wymienianego urządzenia bez kasowania danych wspólnych. Nowy telefon po sparowaniu odzyskuje bibliotekę, okładki, postęp, historię, rozdziały i ustawienia. Pliki audio kopiowane ręcznie, później rozpoznawane.
- **Q110–Q111.** Postęp i historia ukończenia do usunięcia książki. Historia istotnych zmian pozycji przez 90 dni, logi diagnostyczne przez 7 dni. Regularny zapis nie tworzy osobnego wpisu historii. Backup co dwa dni, jedna kopia tygodniowa i sprawdzone przywracanie. Szczegóły w Q124.
- **Q112–Q113.** MVP bez Internetu, publicznych portów, VPN i pośredników zewnętrznych. Q117 dopuszcza wspólną sieć lokalną również poza domem. Kontener uruchamia się po restarcie NAS, odtwarza stan i odrzuca wygasłe polecenia. Automatyczne ponowne łączenie. Diagnostyka i zarządzanie w aplikacjach, bez panelu WWW.

### Runda 11 · Q114–Q124 · Model hybrydowy

- **Q114 — nie.** Odrzucono pełne działanie od pierwszego uruchomienia bez Synology. Odtwarzanie lokalne pozostaje niezależne od sieci. To stanowisko zastąpiły Q135–Q137 i Q145–Q146.
- **Q115 — A.** Android ↔ macOS bezpośrednio w pierwszej kolejności. Synology jako droga alternatywna, trwały stan, historia, backup i synchronizacja urządzeń dostępnych w różnym czasie.
- **Q116–Q117.** Sparowane urządzenia we wspólnej sieci lokalnej mogą synchronizować pozycje, bibliotekę, okładki, ustawienia, rozdziały i historię, przenosić odtwarzanie oraz docelowo korzystać z pilota bez NAS. Również poza domem, jeśli sieć pozwala urządzeniom się połączyć. Bez łączności każde urządzenie słucha lokalnie.
- **Q118–Q120.** Po powrocie NAS automatyczne uzgodnienie wersji bez nadpisania nowszych danych starszym stanem serwera. Zmiana drogi niewidoczna w zwykłej obsłudze, szczegóły w diagnostyce. Ponowienie zachowuje identyfikator i pierwotny termin ważności. Jedno wykonanie niezależnie od drogi. Przy nieznanym wyniku nadal obowiązuje Q91.
- **Q121 — „Na tym etapie nie”.** Dotyczy również bezobsługowego szyfrowania. W połączeniu z Q117 pozostaje ryzyko poufności w obcych sieciach. Szczegóły ochrony i tożsamości pozostają do oceny przed implementacją protokołu.
- **Q122–Q123.** Odłączenie unieważnia parowanie bezpośrednie i dostęp do NAS. Niedostępny koordynator otrzymuje zmianę po połączeniu. Synchronizować również potwierdzone usunięcia, aby starszy stan nie przywracał skasowanych książek.
- **Q124.** Kopia co 48 h, trzy bieżące w rotacji i jedna dodatkowa tygodniowa. Wydzielony katalog Synology, ręczny eksport, weryfikacja poprawności i sprawdzona procedura przywracania. Bez plików audio.

### Runda 12 · Q125–Q134 · Strategia technologiczna

- **Q125 — nie.** Odrzucono pakiet wymagający NAS przy pierwszym parowaniu i wymianie urządzenia. Rozstrzygnięcie poszczególnych przypadków w rundzie 13.
- **Q126–Q128 — tak.** Jakość przed łatwością implementacji. Niezależny rozwój klientów ze zgodnymi regułami. Sprawdzić natywne interfejsy i koszt wspólnego modułu.
- **Q129–Q134 — tak.** Minimalne stałe obciążenie NAS, jedno repozytorium, bez obowiązkowych usług płatnych i sklepów, bezpośrednia instalacja na własnych urządzeniach. Zmiana technologii po eksperymentach dopuszczalna. [Kandydaci do PoC](README.md#architektura-do-walidacji) pozostają propozycjami.

### Runda 13 · Q135–Q144 · Pierwsze wydanie

- **Q135–Q137 — tak.** Pierwszy start, parowanie i wymiana urządzenia działają bez NAS.
- **Q138 — nie, Q139 — tak, Q140 — A, Q141–Q142 — tak.** Eksperymenty na obu systemach, podstawowy Android, następnie Mac, priorytet synchronizacji i transferu. Wersje częściowe służą testom (Q147).
- **Q143–Q144 — tak.** Zachowanie danych przy aktualizacjach wersji użytkowych i rzeczywiste testy przed uznaniem wersji za stabilną.

### Runda 14 · Q145–Q154 · Zakres i nadzór

- **Q145 — tak, Q146 — B.** Synology całkowicie opcjonalne, po MVP.
- **Q147–Q150 — tak.** Jedno pełne pierwsze wydanie. Etapy z korektą Q146, dokumentacja przed implementacją i interaktywne prototypy przed docelowym interfejsem.
- **Q151 — B, Q152–Q154 — tak.** Autonomia w ramach etapu. Użytkownik akceptuje przejścia. Wymagane przekazywalne wyniki, weryfikacja i pierwszeństwo jakości przed terminem.

### Runda 15 · Q155–Q167 · Jakość

- **Q155 — nie.** Funkcjonalność najpierw. Nie przyjęto limitów czasu startu. **Q156–Q160 — tak.** Przyjęto cele reakcji, ciągłości dźwięku, precyzji, braku dryfu i zużycia energii.
- **Q161 — warunkowo, Q162 — tak.** Budżety RAM zależą od osiągalności. Ograniczyć obciążenie CPU i GPU.
- **Q163 — tak z korektą.** Główny przypadek to średnia biblioteka. **Q164–Q165 — tak.** Import w tle i cel utraty do 5 s postępu po awarii.
- **Q166 — tak, manualnie. Q167 — tak.** [Próby długotrwałe](README.md#plan-poc-i-testów-ryzyka) i błędy blokujące wydanie.

### Runda 16 · Q168–Q182 · Awarie i odzyskiwanie

- **Q168 — tak, Q169 — A, Q170–Q176 — tak.** Import sprawnych części, pauza z wyborem przy błędzie odczytu. Nieznane długości, zmiany plików i uprawnień, przenoszenie źródeł oraz wznawianie importu zgodnie z [obsługą awarii](README.md#awarie-i-odzyskiwanie-danych).
- **Q177 — A.** Słuchanie z ostrzeżeniem, wstrzymanie operacji wymagających trwałego zapisu.
- **Q178–Q182 — tak.** Lokalne kopie, odzyskiwanie, przenośny eksport i import, ręczny raport diagnostyczny.

### Runda 17 · Q183–Q198 · Rozpoznawanie biblioteki

- **Q183–Q190 — tak.** Wiele źródeł, katalogi, płyty, osobne nagrania, decyzja przy niepewności i kolejność źródeł metadanych.
- **Q191 — tak w ograniczonym zakresie, Q192 — nie.** Okładki, CUE i lokalne playlisty w MVP. Bez opisów książek.
- **Q193 — tak, Q194 — nie.** Wykrywanie okładek bez generowania grafik. Zob. Q201.
- **Q195–Q198 — tak.** Priorytety kolejności, wykrywanie kopii, oddzielne wydania i wykluczenia katalogów.

### Runda 18 · Q199–Q215 · Obsługa biblioteki

- **Q199–Q200 — tak, Q201 — B, Q202–Q207 — tak.** Widoki listy, neutralna ikona, odrębne otwieranie i odtwarzanie, wyszukiwanie, sortowanie, pamięć widoku i filtry.
- **Q208–Q209 — tak dla odroczenia.** Ulubione i własne kolekcje poza MVP.
- **Q210 — C, Q211–Q215 — tak.** Przełączalne grupowanie serii, ich postęp i możliwe braki, status „Odłożona”, operacje zbiorcze oraz widok „Wymaga uwagi”.
