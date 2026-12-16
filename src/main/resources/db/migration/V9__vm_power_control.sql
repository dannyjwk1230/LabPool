ALTER TABLE vm_jobs DROP CONSTRAINT vm_jobs_operation_check, DROP CONSTRAINT vm_jobs_assignment_id_operation_key;
ALTER TABLE vm_jobs ADD CHECK (operation IN ('CREATE', 'RELEASE', 'START', 'REBOOT', 'RESET'));

CREATE UNIQUE INDEX vm_jobs_one_lifecycle_operation ON vm_jobs (assignment_id, operation)
    WHERE operation IN ('CREATE', 'RELEASE');
CREATE UNIQUE INDEX vm_jobs_one_pending_power_operation ON vm_jobs (assignment_id)
    WHERE operation IN ('START', 'REBOOT', 'RESET') AND status IN ('QUEUED', 'RUNNING', 'NEEDS_REVIEW');

ALTER TABLE vm_instances
    ADD COLUMN power_state text CHECK (power_state IN ('RUNNING', 'STOPPED')),
    ADD COLUMN power_checked_at timestamptz,
    ADD COLUMN source_template_vmid integer CHECK (source_template_vmid BETWEEN 100 AND 999999999),
    ADD COLUMN reset_revision bigint NOT NULL DEFAULT 0 CHECK (reset_revision >= 0);
ALTER TABLE proxmox_servers ADD COLUMN power_supported boolean NOT NULL DEFAULT false;
