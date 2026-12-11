-- Fingerprint = SHA-256 of a pair's normalized question + answer.
-- UNIQUE blocks the same pair from being stored twice: from a Temporal retry, a re-uploaded
-- email, or two different emails asking the same thing, so reviewers never see repeats.
ALTER TABLE qa_entries ADD COLUMN fingerprint TEXT NOT NULL UNIQUE;