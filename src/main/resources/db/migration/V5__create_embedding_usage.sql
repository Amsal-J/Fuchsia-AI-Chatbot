-- One row per successful embedding call to the AI provider: how many tokens it used.
-- Feeds the daily token cap, and shows how much of the provider's quota or balance is used.
CREATE TABLE embedding_usage (
    id          UUID            PRIMARY KEY DEFAULT uuidv7(),
    tokens      BIGINT          NOT NULL CHECK (tokens >= 0),
    entries     INT             NOT NULL CHECK (entries > 0),
    model       TEXT            NOT NULL,
    created_at  TIMESTAMPTZ     NOT NULL DEFAULT now()
);

-- The cap sums the last 24 hours on every poll; this keeps that fast as the table grows.
CREATE INDEX embedding_usage_created_at_idx ON embedding_usage (created_at);