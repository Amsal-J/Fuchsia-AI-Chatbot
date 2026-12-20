-- One row per reply the AI provider wrote: how many tokens it used. Feeds workflow 4's daily cap.
-- The customer's question is deliberately NOT stored.
CREATE TABLE answer_usage (
    id          UUID            PRIMARY KEY DEFAULT uuidv7(),
    tokens      BIGINT          NOT NULL CHECK (tokens >= 0),
    model       TEXT            NOT NULL,
    created_at  TIMESTAMPTZ     NOT NULL DEFAULT now()
);

-- The cap sums the last 24 hours before every reply; this keeps that fast as the table grows.
CREATE INDEX answer_usage_created_at_idx ON answer_usage (created_at);