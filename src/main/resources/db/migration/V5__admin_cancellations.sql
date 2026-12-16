ALTER TABLE labs ADD COLUMN cancelled_at timestamptz;

ALTER TABLE vm_jobs DROP CONSTRAINT vm_jobs_status_check;
ALTER TABLE vm_jobs ADD CONSTRAINT vm_jobs_status_check
    CHECK (status IN ('QUEUED', 'RUNNING', 'DONE', 'NEEDS_REVIEW', 'CANCELLED'));
