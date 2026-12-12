-- Query-first modelling: "list a user's links, newest first" cannot be answered by urls (partitioned by short_code),
-- so it gets its own table, partitioned by user_id and sorted inside the partition by created_at.
-- short_code is the last clustering column only to keep two links created in the same millisecond apart.
-- Written next to urls on every create by a logged-in user (denormalization; urls stays the source of truth).
-- A user with millions of links would make one huge partition; then the key becomes (user_id, month bucket).
CREATE TABLE IF NOT EXISTS urls_by_user (
    user_id    uuid,
    created_at timestamp,
    short_code text,
    long_url   text,
    expires_at timestamp,
    PRIMARY KEY ((user_id), created_at, short_code)
) WITH CLUSTERING ORDER BY (created_at DESC, short_code ASC);
