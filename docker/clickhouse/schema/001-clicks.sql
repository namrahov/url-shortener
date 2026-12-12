-- One row per click (redirect). Written in batches by the analytics consumer, never row by row.
--
-- Columnar: a query like "clicks per country for code X" reads only the short_code, country and clicked_at columns,
-- compressed, instead of whole rows. Billions of rows stay cheap to aggregate.
--
-- ReplacingMergeTree: Kafka delivers at least once, so after a consumer crash a batch can be inserted twice. A
-- redelivered event is identical in every column, so it has the same sorting key, and background merges keep only
-- one copy. Until a merge has run, duplicates may still be on disk: exact counts read with FINAL.
--
-- ORDER BY starts with short_code: all clicks of one link are stored together, so stats for one link read a small
-- range. PARTITION BY month: old months can be dropped (or moved to cheap storage) as a whole.
CREATE TABLE IF NOT EXISTS clicks
(
    event_id   UUID,
    short_code String,
    clicked_at DateTime64(3, 'UTC'),
    country    LowCardinality(String),
    device     LowCardinality(String)
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(clicked_at)
ORDER BY (short_code, clicked_at, event_id);
