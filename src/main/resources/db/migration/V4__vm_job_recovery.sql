ALTER TABLE vm_jobs
    ADD COLUMN attempt integer NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    ADD COLUMN recovering boolean NOT NULL DEFAULT false,
    ADD COLUMN review_reason varchar(300);
