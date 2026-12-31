#!/bin/bash
# Sprawdza schemat, usuwanie, eksport i przerwaną migrację. Użycie: sprawdz-schemat.sh [ścieżka do sqlite3]
set -euo pipefail
cd "$(dirname "$0")"
sqlite=${1:-sqlite3}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
db=$work/pg.db
failed=0

# Powłoka 3.54 pomija SQL podany razem z -bail i -cmd, a zwraca 0.
sql() { "$sqlite" -bail "$1" 'PRAGMA foreign_keys = ON' "$2"; }
expect() { if [[ $2 == "$3" ]]; then echo "ok    $1"; else echo "BŁĄD  $1: jest „$2”, ma być „$3”"; failed=1; fi; }
rejects() { if sql "$db" "$2" >/dev/null 2>&1; then echo "BŁĄD  $1: przyjęte"; failed=1; else echo "ok    $1"; fi; }
migrate() { { echo '.bail on'; echo 'BEGIN;'; cat "$2"; echo 'COMMIT;'; } | "$sqlite" "$1"; }

migrate "$db" migracje/0001.sql
h() { printf '%064d' "$1"; }
sql "$db" "
INSERT INTO meta (installation, stamp) VALUES ('phone', 's');
INSERT INTO cover VALUES ('$(h 9)', x'FFD8');
INSERT INTO edition (id, uid, fingerprint, added_at, title, cover, seq) VALUES
    (1, '$(h 1)', '$(h 2)', 0, 'Pierwsza', '$(h 9)', 1), (2, '$(h 3)', '$(h 4)', 0, 'Druga', NULL, 2), (3, NULL, NULL, 0, 'Nierozpoznana', NULL, 3);
INSERT INTO track (id, edition_id, position, hash, size, duration_ms, duration_source) VALUES
    (10, 1, 0, '$(h 10)', 1, 600000, 'mp3_frames'), (11, 1, 1, '$(h 11)', 1, 1200000, 'mp3_frames'),
    (12, 1, 2, '$(h 12)', 1, 900000, 'container'), (20, 2, 0, '$(h 20)', 1, NULL, NULL), (30, 3, 0, NULL, 1, NULL, NULL);
INSERT INTO cycle (edition_id, id, furthest_track, furthest_ms, seq) VALUES (1, '1', 12, 400000, 4), (2, '1', 20, 0, 5), (3, '1', 30, 0, 6);
INSERT INTO listening (edition_id, place_track, place_ms, paused_at) VALUES (1, 12, 345000, 0), (2, 20, 0, 0), (3, 30, 0, 0);
INSERT INTO history VALUES ('h1', 1, '1', 10, 5, 12, 400000, 0, 0, 7);
INSERT INTO chapter VALUES (1, 'f:0', 'Wstęp', 10, 0);
INSERT INTO chapter_edit VALUES (1, 'f:0', 'Prolog', 10, 0, 0, '{\"phone\":1}', 8);
INSERT INTO override VALUES (1, 'title', 'Poprawiona', '{\"phone\":1}', 9);
INSERT INTO source (id, kind, location, name) VALUES (1, 'library', CAST('/Tajne/sciezka' AS BLOB), 'Tajne');
INSERT INTO copy (id, edition_id, source_id, path) VALUES (1, 1, 1, 'Tajne/a'), (2, 1, 1, 'Tajne/b'), (3, 2, 1, 'Tajne/c');
INSERT INTO file (id, source_id, path, size) VALUES (1, 1, 'Tajne/a/1.mp3', 1), (2, 1, 'Tajne/b/1.mp3', 1);
INSERT INTO copy_file VALUES (1, 1, 1, 10), (2, 1, 2, 10);
INSERT INTO conflict VALUES (1, 'q', NULL);"

global="SELECT place_ms + (SELECT coalesce(sum(duration_ms), 0) FROM track WHERE edition_id = 1 AND position < p.position)
    FROM listening JOIN track p ON p.id = place_track WHERE listening.edition_id = 1"
expect 'pozycja globalna w trzecim pliku' "$(sql "$db" "$global")" 2145000

rejects 'miejsce w pliku innego wydania' 'UPDATE listening SET place_track = 20 WHERE edition_id = 1'
rejects 'plik innego wydania w kopii' 'UPDATE copy_file SET track_id = 20 WHERE file_id = 1'
rejects 'nieistniejący cykl' "UPDATE listening SET cycle = 'x' WHERE edition_id = 1"
rejects 'prędkość spoza zakresu' 'UPDATE listening SET rate_percent = 305 WHERE edition_id = 1'
rejects 'długość bez źródła czasu' 'UPDATE track SET duration_source = NULL WHERE id = 10'
rejects 'usunięcie pliku, na który wskazuje miejsce' 'DELETE FROM track WHERE id = 12'

sql "$db" "BEGIN; UPDATE track SET position = -1 - position WHERE edition_id = 1;
UPDATE track SET position = CASE id WHEN 12 THEN 0 WHEN 10 THEN 1 ELSE 2 END WHERE edition_id = 1; COMMIT;"
expect 'miejsce po zmianie kolejności' "$(sql "$db" 'SELECT place_track, place_ms FROM listening WHERE edition_id = 1')" '12|345000'
expect 'nowa pozycja globalna' "$(sql "$db" "$global")" 345000

(cat migracje/*.sql) | "$sqlite" -bail "$work/out.db"
sql "$db" "ATTACH '$work/out.db' AS out; BEGIN; $(cat eksport.sql) COMMIT;"
expect 'eksport bez nierozpoznanej książki' "$(sql "$work/out.db" 'SELECT count(*) FROM edition')" 2
expect 'eksport zachowuje miejsce' "$(sql "$work/out.db" 'SELECT place_track, place_ms FROM listening WHERE edition_id = 1')" '12|345000'
expect 'eksport spójny' "$(sql "$work/out.db" 'PRAGMA integrity_check; PRAGMA foreign_key_check;')" ok
expect 'eksport bez lokalnych ścieżek' "$(LC_ALL=C grep -c Tajne "$work/out.db" || true)" 0

sql "$db" 'DELETE FROM copy WHERE id = 1'
expect 'druga kopia i postęp zostają' "$(sql "$db" 'SELECT (SELECT count(*) FROM copy_file), (SELECT count(*) FROM file), place_ms FROM listening WHERE edition_id = 1')" '1|2|345000'
sql "$db" 'DELETE FROM source WHERE id = 1'
expect 'usunięte źródło zostawia postęp' "$(sql "$db" 'SELECT (SELECT count(*) FROM copy), (SELECT count(*) FROM listening)')" '0|3'
sql "$db" "BEGIN; INSERT INTO removal VALUES ('$(h 1)', 'Poprawiona', '{\"phone\":2}', 0, 10); DELETE FROM edition WHERE id = 1; COMMIT;"
expect 'potwierdzone usunięcie książki' "$(sql "$db" 'SELECT (SELECT count(*) FROM track WHERE edition_id = 1) + (SELECT count(*) FROM history) + (SELECT count(*) FROM chapter_edit) + (SELECT count(*) FROM conflict), (SELECT count(*) FROM removal)')" '0|1'

printf 'CREATE TABLE nowa (a);\nINSERT INTO edition (id) VALUES (99);\nPRAGMA user_version = 2;\n' > "$work/0002.sql"
migrate "$db" "$work/0002.sql" 2>/dev/null && { echo 'BŁĄD  zepsuta migracja: przyjęta'; failed=1; }
expect 'przerwana migracja nic nie zmienia' "$(sql "$db" "PRAGMA user_version; SELECT count(*) FROM sqlite_schema WHERE name = 'nowa'" | tr '\n' ' ')" '1 0 '
expect 'baza spójna' "$(sql "$db" 'PRAGMA integrity_check; PRAGMA foreign_key_check;')" ok

echo "SQLite $("$sqlite" -version | cut -d' ' -f1)"
exit $failed
