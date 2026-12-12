-- Main mapping: short code -> long URL. The only query is a lookup by short_code, so it is the partition key:
-- the coordinator hashes it and goes straight to the replicas that own the row.
-- Add new files (002-..., 003-...) for later changes instead of editing this one.
CREATE TABLE IF NOT EXISTS urls (
    short_code text PRIMARY KEY,
    long_url   text,
    created_at timestamp,
    expires_at timestamp,
    user_id    uuid
);
