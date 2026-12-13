-- Daily summary for dashboards: clicks per (link, day, country, device) instead of one row per click.
-- A link with millions of clicks a day becomes a few hundred rows a day here.
--
-- The materialized view is an insert trigger, not a scheduled refresh: every batch inserted into clicks also runs
-- the view's SELECT on that batch, and the result is appended to clicks_daily. No cron, real-time.
-- SummingMergeTree adds up rows with the same key in background merges; queries still use sum(clicks) + GROUP BY,
-- because unmerged parts can exist at any time.
--
-- Trade-off (accepted): the view sees each inserted batch as it is. A batch inserted twice (consumer crash between
-- the insert and the offset commit) is counted twice here, while clicks (ReplacingMergeTree + FINAL) counts it once.
-- So: dashboards read this table (fast, may rarely overcount); exact numbers come from clicks FINAL.
CREATE TABLE IF NOT EXISTS clicks_daily
(
    short_code String,
    day        Date,
    country    LowCardinality(String),
    device     LowCardinality(String),
    clicks     UInt64
)
ENGINE = SummingMergeTree
PARTITION BY toYYYYMM(day)
ORDER BY (short_code, day, country, device);

-- Backfill clicks stored before the view existed. Runs only while the view does not exist yet, so applying this file
-- again (init runs on every "up") does not add them a second time.
INSERT INTO clicks_daily
SELECT short_code, toDate(clicked_at) AS day, country, device, count() AS clicks
FROM clicks FINAL
WHERE (SELECT count() FROM system.tables WHERE database = currentDatabase() AND name = 'clicks_daily_mv') = 0
GROUP BY short_code, day, country, device;

CREATE MATERIALIZED VIEW IF NOT EXISTS clicks_daily_mv TO clicks_daily AS
SELECT short_code, toDate(clicked_at) AS day, country, device, count() AS clicks
FROM clicks
GROUP BY short_code, day, country, device;
