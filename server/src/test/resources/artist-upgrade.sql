-- Make two consistent SQLite backups of the same catalog. Scan only after.db once,
-- without changing files or pictures. Run before journal pruning, from their directory.
-- sqlite3 -readonly -header after.db < artist-upgrade.sql
ATTACH 'file:before.db?mode=ro' AS old;

-- Check both copies cover the same songs and the grouping pass finished.
SELECT (SELECT count(*) FROM old.track) AS songs_before, (SELECT count(*) FROM track) AS songs_after,
       (SELECT count(*) FROM old.artist) AS artists_before, (SELECT count(*) FROM artist) AS artists_after,
       (SELECT value FROM meta WHERE key='credit_groups_v3') =
       (SELECT value FROM meta WHERE key='discover_scan_stamp') AS finished;
SELECT id,path FROM old.track EXCEPT SELECT id,path FROM track;
SELECT id,path FROM track EXCEPT SELECT id,path FROM old.track;

-- Review every moved credit, including secondary credits. A merge needs the same
-- unambiguous paired id on both spellings. A split needs a whole album for each id.
WITH lost AS (SELECT * FROM old.track_artist EXCEPT SELECT * FROM track_artist),
     gained AS (SELECT * FROM track_artist EXCEPT SELECT * FROM old.track_artist),
     changes AS (SELECT 'before' AS side,* FROM lost UNION ALL SELECT 'after',* FROM gained)
SELECT c.side,c.name,c.artist_id,c.role,c.position,t.album,t.path,t.artist,t.mbz_artist_ids,
       t.album_artist,t.mbz_album_artist_ids
FROM changes c JOIN track t ON t.id=c.track_id ORDER BY c.name,t.path,c.role,c.position,c.side;

-- Include revised artists even if their final counts did not change.
WITH revised AS (SELECT DISTINCT id FROM api_journal WHERE type='artist'
    AND seq>(SELECT coalesce(max(seq),0) FROM old.api_journal))
SELECT r.id,b.name AS old_name,a.name AS new_name,b.song_count AS was,a.song_count AS now,
       b.mbz_artist_id AS old_tag,a.mbz_artist_id AS new_tag
FROM revised r LEFT JOIN old.artist b ON b.id=r.id LEFT JOIN artist a ON a.id=r.id;

-- Expect no rows. Check journal writes as well as final rows and song membership.
-- Folder regrouping of completely untagged recordings also shows up here.
WITH lost AS (SELECT album_id,artist_id FROM old.album_artist EXCEPT SELECT album_id,artist_id FROM album_artist),
     gained AS (SELECT album_id,artist_id FROM album_artist EXCEPT SELECT album_id,artist_id FROM old.album_artist),
     removed AS (SELECT * FROM old.album EXCEPT SELECT * FROM album),
     added AS (SELECT * FROM album EXCEPT SELECT * FROM old.album),
     touched AS (
        SELECT id FROM api_journal WHERE type='album' AND seq>(SELECT coalesce(max(seq),0) FROM old.api_journal)
        UNION SELECT id FROM removed UNION SELECT id FROM added
        UNION SELECT b.album_id FROM old.track b JOIN track a USING(id) WHERE b.album_id<>a.album_id
        UNION SELECT a.album_id FROM old.track b JOIN track a USING(id) WHERE b.album_id<>a.album_id
     )
SELECT id FROM touched EXCEPT SELECT album_id FROM lost EXCEPT SELECT album_id FROM gained;
