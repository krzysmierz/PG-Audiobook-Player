-- Fills an empty database `out` with the current schema. Only the tables listed here leave the device,
-- so a new table stays local until someone adds it on purpose.
INSERT INTO out.cover SELECT * FROM main.cover;
INSERT INTO out.edition SELECT * FROM main.edition WHERE uid IS NOT NULL;
UPDATE out.edition SET partner_copy = 'unknown';
INSERT INTO out.track SELECT * FROM main.track WHERE edition_id IN (SELECT id FROM out.edition);
INSERT INTO out.override SELECT * FROM main.override WHERE edition_id IN (SELECT id FROM out.edition);
INSERT INTO out.chapter SELECT * FROM main.chapter WHERE edition_id IN (SELECT id FROM out.edition);
INSERT INTO out.chapter_edit SELECT * FROM main.chapter_edit WHERE edition_id IN (SELECT id FROM out.edition);
INSERT INTO out.cycle SELECT * FROM main.cycle WHERE edition_id IN (SELECT id FROM out.edition);
INSERT INTO out.listening SELECT * FROM main.listening WHERE edition_id IN (SELECT id FROM out.edition);
INSERT INTO out.history SELECT * FROM main.history WHERE edition_id IN (SELECT id FROM out.edition);
INSERT INTO out.removal SELECT * FROM main.removal;
INSERT INTO out.setting SELECT * FROM main.setting;
