CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE qa_embeddings (
    id              UUID            PRIMARY KEY DEFAULT uuidv7(),
    fingerprint     TEXT            NOT NULL UNIQUE,
    question        TEXT            NOT NULL CHECK (question ~ '\S'),
    answer          TEXT            NOT NULL CHECK (answer ~ '\S'),
    embedding       vector(1536)    NOT NULL,
    model           TEXT            NOT NULL,
    created_at      TIMESTAMPTZ     NOT NULL DEFAULT now()
);