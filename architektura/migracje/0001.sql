-- Schema 1. Both apps run this same file. Meaning of the rules: ../DANE.md
-- A merged migration never changes. Every later change is a new file.
-- The Android driver runs one statement per call, so every statement ends with a semicolon at the end of a line
-- and nothing else does. This leaves no room for triggers.

-- Shared with the other device --------------------------------------------------------------------------------------

CREATE TABLE edition (
    id INTEGER PRIMARY KEY,
    -- SHA-256 of the sorted file hashes from the first complete recognition. New files or a new order do not change it.
    uid TEXT UNIQUE CHECK (length(uid) = 64),
    -- Hash of the current files in order (D-03). NULL while any hash is missing.
    fingerprint TEXT CHECK (length(fingerprint) = 64),
    tracks_revision TEXT NOT NULL DEFAULT '{}' CHECK (json_valid(tracks_revision)),
    added_at INTEGER NOT NULL,
    -- Read from the files. Manual values live in `override`.
    title TEXT NOT NULL,
    author TEXT,
    narrator TEXT,
    language TEXT,
    year INTEGER,
    series TEXT,
    series_hundredths INTEGER CHECK (series_hundredths >= 0),
    cover TEXT REFERENCES cover (hash),
    partner_copy TEXT NOT NULL DEFAULT 'unknown' CHECK (partner_copy IN ('unknown', 'none', 'partial', 'complete')),
    seq INTEGER NOT NULL
) STRICT;

CREATE TABLE track (
    id INTEGER PRIMARY KEY,
    edition_id INTEGER NOT NULL REFERENCES edition ON DELETE CASCADE,
    position INTEGER NOT NULL,
    hash TEXT CHECK (length(hash) = 64),
    size INTEGER NOT NULL CHECK (size >= 0),
    duration_ms INTEGER CHECK (duration_ms >= 0),
    duration_source TEXT CHECK (duration_source IN ('mp3_frames', 'container', 'decoder')),
    CHECK ((duration_ms IS NULL) = (duration_source IS NULL)),
    UNIQUE (edition_id, position),
    UNIQUE (edition_id, id)
) STRICT;

CREATE TABLE cover (
    hash TEXT PRIMARY KEY CHECK (length(hash) = 64),
    jpeg BLOB NOT NULL
) STRICT;

-- A NULL value means a return to the value from the files.
CREATE TABLE override (
    edition_id INTEGER NOT NULL REFERENCES edition ON DELETE CASCADE,
    field TEXT NOT NULL CHECK (field IN ('title', 'author', 'series', 'series_hundredths', 'cover', 'shelved', 'linked')),
    value TEXT,
    revision TEXT NOT NULL CHECK (json_valid(revision)),
    seq INTEGER NOT NULL,
    PRIMARY KEY (edition_id, field)
) STRICT, WITHOUT ROWID;

CREATE TABLE chapter (
    edition_id INTEGER NOT NULL REFERENCES edition ON DELETE CASCADE,
    key TEXT NOT NULL,
    title TEXT NOT NULL,
    track_id INTEGER NOT NULL,
    offset_ms INTEGER NOT NULL CHECK (offset_ms >= 0),
    PRIMARY KEY (edition_id, key),
    FOREIGN KEY (edition_id, track_id) REFERENCES track (edition_id, id)
) STRICT, WITHOUT ROWID;

-- Replaces the chapter with the same key, or adds one with a random key.
CREATE TABLE chapter_edit (
    edition_id INTEGER NOT NULL REFERENCES edition ON DELETE CASCADE,
    key TEXT NOT NULL,
    title TEXT NOT NULL,
    track_id INTEGER NOT NULL,
    offset_ms INTEGER NOT NULL CHECK (offset_ms >= 0),
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1)),
    revision TEXT NOT NULL CHECK (json_valid(revision)),
    seq INTEGER NOT NULL,
    PRIMARY KEY (edition_id, key),
    FOREIGN KEY (edition_id, track_id) REFERENCES track (edition_id, id)
) STRICT, WITHOUT ROWID;

CREATE TABLE cycle (
    edition_id INTEGER NOT NULL REFERENCES edition ON DELETE CASCADE,
    -- '1' for the first cycle on every device, random for the next ones.
    id TEXT NOT NULL,
    started_at INTEGER,
    finished_at INTEGER,
    furthest_track INTEGER NOT NULL,
    furthest_ms INTEGER NOT NULL CHECK (furthest_ms >= 0),
    seq INTEGER NOT NULL,
    PRIMARY KEY (edition_id, id),
    FOREIGN KEY (edition_id, furthest_track) REFERENCES track (edition_id, id)
) STRICT, WITHOUT ROWID;

-- The current state of one edition. Places point to a track, so a new order of files does not move them.
CREATE TABLE listening (
    edition_id INTEGER PRIMARY KEY REFERENCES edition ON DELETE CASCADE,
    cycle TEXT NOT NULL DEFAULT '1',
    place_track INTEGER NOT NULL,
    place_ms INTEGER NOT NULL CHECK (place_ms >= 0),
    interruption_track INTEGER,
    interruption_ms INTEGER CHECK (interruption_ms >= 0),
    paused_at INTEGER NOT NULL,
    listened_at INTEGER,
    revision TEXT NOT NULL DEFAULT '{}' CHECK (json_valid(revision)),
    -- The highest own counter ever used, also in a rejected proposal.
    spent INTEGER NOT NULL DEFAULT 0,
    rate_percent INTEGER NOT NULL DEFAULT 100 CHECK (rate_percent BETWEEN 50 AND 300 AND rate_percent % 5 = 0),
    rate_revision TEXT NOT NULL DEFAULT '{}' CHECK (json_valid(rate_revision)),
    CHECK ((interruption_track IS NULL) = (interruption_ms IS NULL)),
    FOREIGN KEY (edition_id, cycle) REFERENCES cycle (edition_id, id),
    FOREIGN KEY (edition_id, place_track) REFERENCES track (edition_id, id),
    FOREIGN KEY (edition_id, interruption_track) REFERENCES track (edition_id, id)
) STRICT;

-- Places available to **Cofnij** for 90 days.
CREATE TABLE history (
    id TEXT PRIMARY KEY,
    edition_id INTEGER NOT NULL REFERENCES edition ON DELETE CASCADE,
    cycle TEXT NOT NULL,
    place_track INTEGER NOT NULL,
    place_ms INTEGER NOT NULL CHECK (place_ms >= 0),
    furthest_track INTEGER NOT NULL,
    furthest_ms INTEGER NOT NULL CHECK (furthest_ms >= 0),
    at INTEGER NOT NULL,
    undone INTEGER NOT NULL DEFAULT 0 CHECK (undone IN (0, 1)),
    seq INTEGER NOT NULL,
    FOREIGN KEY (edition_id, place_track) REFERENCES track (edition_id, id),
    FOREIGN KEY (edition_id, furthest_track) REFERENCES track (edition_id, id)
) STRICT;

-- Confirmed removals. The title is only for the list of books to restore.
CREATE TABLE removal (
    uid TEXT PRIMARY KEY CHECK (length(uid) = 64),
    title TEXT NOT NULL,
    revision TEXT NOT NULL CHECK (json_valid(revision)),
    removed_at INTEGER NOT NULL,
    seq INTEGER NOT NULL
) STRICT;

CREATE TABLE setting (
    name TEXT PRIMARY KEY,
    value TEXT NOT NULL CHECK (json_valid(value)),
    revision TEXT NOT NULL CHECK (json_valid(revision)),
    seq INTEGER NOT NULL
) STRICT, WITHOUT ROWID;

-- Only on this device, never sent or exported -----------------------------------------------------------------------

CREATE TABLE source (
    id INTEGER PRIMARY KEY,
    kind TEXT NOT NULL CHECK (kind IN ('library', 'book', 'file')),
    -- Path or bookmark on macOS, document tree URI on Android.
    location BLOB NOT NULL,
    name TEXT NOT NULL,
    state TEXT NOT NULL DEFAULT 'ready' CHECK (state IN ('ready', 'scanning', 'cancelled', 'unavailable', 'no_permission')),
    scanned_at INTEGER
) STRICT;

-- Answers of the user about a folder: how to split it, or to leave it out.
CREATE TABLE source_rule (
    source_id INTEGER NOT NULL REFERENCES source ON DELETE CASCADE,
    path TEXT NOT NULL,
    rule TEXT NOT NULL CHECK (rule IN ('one_book', 'book_per_folder', 'book_per_file', 'skip')),
    PRIMARY KEY (source_id, path)
) STRICT, WITHOUT ROWID;

CREATE TABLE copy (
    id INTEGER PRIMARY KEY,
    edition_id INTEGER NOT NULL REFERENCES edition ON DELETE CASCADE,
    source_id INTEGER NOT NULL REFERENCES source ON DELETE CASCADE,
    path TEXT NOT NULL,
    preferred INTEGER NOT NULL DEFAULT 0 CHECK (preferred IN (0, 1)),
    UNIQUE (source_id, path, edition_id),
    UNIQUE (edition_id, id)
) STRICT;

CREATE TABLE file (
    id INTEGER PRIMARY KEY,
    source_id INTEGER NOT NULL REFERENCES source ON DELETE CASCADE,
    path TEXT NOT NULL,
    size INTEGER NOT NULL CHECK (size >= 0),
    modified_at INTEGER,
    hash TEXT CHECK (length(hash) = 64),
    state TEXT NOT NULL DEFAULT 'new' CHECK (state IN ('new', 'ready', 'missing', 'damaged', 'changed', 'undecided')),
    UNIQUE (source_id, path)
) STRICT;

-- Which file plays which track of a copy. A file outside this table waits for a decision or is not part of a book.
CREATE TABLE copy_file (
    file_id INTEGER PRIMARY KEY REFERENCES file ON DELETE CASCADE,
    edition_id INTEGER NOT NULL,
    copy_id INTEGER NOT NULL,
    track_id INTEGER NOT NULL,
    UNIQUE (copy_id, track_id),
    FOREIGN KEY (edition_id, copy_id) REFERENCES copy (edition_id, id) ON DELETE CASCADE,
    FOREIGN KEY (edition_id, track_id) REFERENCES track (edition_id, id) ON DELETE CASCADE
) STRICT;

-- One open question per edition (D-08) and, on the Mac, a result waiting for the phone.
CREATE TABLE conflict (
    edition_id INTEGER PRIMARY KEY REFERENCES edition ON DELETE CASCADE,
    question TEXT,
    -- Older SQLite returns 0, not NULL, for json_valid(NULL).
    proposal TEXT CHECK (proposal IS NULL OR json_valid(proposal)),
    CHECK (question IS NOT NULL OR proposal IS NOT NULL)
) STRICT;

-- Results of SYNC_SET and transfers, kept for 7 days, so a repeated command cannot run again.
CREATE TABLE outcome (
    id TEXT PRIMARY KEY,
    kind TEXT NOT NULL CHECK (kind IN ('sync', 'transfer')),
    at INTEGER NOT NULL,
    body TEXT NOT NULL CHECK (json_valid(body))
) STRICT;

-- The last `seq` received from each installation of the other device, saved together with the received rows.
CREATE TABLE received (
    installation TEXT PRIMARY KEY,
    seq INTEGER NOT NULL
) STRICT;

CREATE TABLE meta (
    installation TEXT NOT NULL,
    -- Also in a file beside the database. A difference means a restored copy.
    stamp TEXT NOT NULL,
    seq INTEGER NOT NULL DEFAULT 0,
    handed_over TEXT,
    only_row INTEGER PRIMARY KEY DEFAULT 1 CHECK (only_row = 1)
) STRICT;

CREATE INDEX edition_seq ON edition (seq);
CREATE INDEX override_seq ON override (seq);
CREATE INDEX chapter_edit_seq ON chapter_edit (seq);
CREATE INDEX cycle_seq ON cycle (seq);
CREATE INDEX history_seq ON history (seq);
CREATE INDEX history_edition ON history (edition_id, at);
CREATE INDEX track_hash ON track (hash);
CREATE INDEX file_hash ON file (hash);
CREATE INDEX copy_file_track ON copy_file (edition_id, track_id);

PRAGMA user_version = 1;
