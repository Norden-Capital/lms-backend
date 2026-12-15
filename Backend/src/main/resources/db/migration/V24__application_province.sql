-- ─────────────────────────────────────────────────────────────────────────────
-- Province as plain text, so the lead lists can filter on it (owner, 2026-12-15).
--
-- Until now it was only inside the encrypted answers. It is a 2-letter code and
-- nothing more; every other answer stays encrypted. Step 1 fills it from now on.
-- Older rows are filled once, at startup, by ProvinceBackfill (it has to decrypt
-- the answers, which SQL can't). NULL means "no province" (the filter's NONE).
-- ─────────────────────────────────────────────────────────────────────────────

ALTER TABLE loan_applications ADD COLUMN province VARCHAR(2);

ALTER TABLE loan_applications ADD CONSTRAINT loan_applications_province_check
    CHECK (province IS NULL OR province IN
           ('AB', 'BC', 'MB', 'NB', 'NL', 'NS', 'ON', 'PE', 'QC', 'SK', 'NT', 'NU', 'YT'));

CREATE INDEX idx_loan_applications_status_province ON loan_applications (status, province);
