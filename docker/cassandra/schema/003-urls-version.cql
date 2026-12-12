-- Version of a mapping, raised on every change (update, delete). Two uses:
--  * optimistic locking: UPDATE ... IF version = <read version> (LWT), so concurrent edits cannot overwrite each other;
--  * cache fencing: Redis only accepts a cached copy newer than the one it holds, so a reader that loaded the old
--    mapping just before a change cannot put it back into the cache afterwards.
-- Values are epoch-millisecond based (max(old + 1, now)), so a code deleted and created again never reuses a version.
-- Rows written before this column existed have version null, treated as 0.
ALTER TABLE urls ADD IF NOT EXISTS version bigint;
