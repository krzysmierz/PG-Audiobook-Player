# PG Audiobook Player — słownik

Pojęcia używane w [specyfikacji](README.md) opisują tę samą bibliotekę na telefonie i Macu.

## Biblioteka

**Książka** to utwór, który może mieć kilka **wydań**.

**Wydanie** to konkretne nagranie **książki**, z własnym porządkiem **ścieżek** i osią czasu. Różne interpretacje lektorskie to różne wydania.

**Kopia lokalna** to komplet plików **wydania** w konkretnej lokalizacji na urządzeniu. Kilka identycznych kopii może odpowiadać jednej pozycji biblioteki.

**Ścieżka** to jeden plik audio w uporządkowanym nagraniu.

**Rozdział** to nazwany odcinek nagrania. Może obejmować fragment **ścieżki** albo przechodzić przez kilka ścieżek.

## Słuchanie

**Pozycja globalna** to miejsce na osi całego **wydania**. To samo miejsce można opisać przez **ścieżkę** i czas od jej początku.

**Cykl słuchania** to jedno przejście przez **wydanie**, od rozpoczęcia do ukończenia lub rozpoczęcia od nowa. Może obejmować wiele sesji na obu urządzeniach.

**Bieżąca pozycja** to miejsce, w którym użytkownik słucha lub przerwał słuchanie. Po cofnięciu może być wcześniejsza niż **najdalszy postęp**.

**Najdalszy postęp** to najdalsze uznane za przesłuchane miejsce w danym **cyklu słuchania**. Samo przesunięcie suwaka nie świadczy o odsłuchaniu fragmentu.

**Punkt przerwania** to miejsce zapamiętane przed automatycznym cofnięciem przy wznowieniu. Pozwala odróżnić przypomnienie fragmentu od kolejnego przerwania słuchania.

## Współpraca urządzeń

**Parowanie urządzeń** ustanawia zaufanie między telefonem i Maciem. **Dopasowanie kopii** określa, które nagrania na tych urządzeniach odpowiadają sobie.

**Synchronizacja** to uzgodnienie trwałych danych między urządzeniami. Ręczna akcja **Synchronizuj** dotyczy ustawienia i zapisania pozycji u odbiorcy.

**Przeniesienie odtwarzania** to przekazanie aktywnego słuchania ze źródła odbiorcy w **bieżącej pozycji** i z zachowaniem prędkości.
