ALTER TABLE vm_instances
    ADD COLUMN released_at timestamptz,
    ADD COLUMN ssh_jump_exec boolean NOT NULL DEFAULT false;

UPDATE vm_instances v
SET released_at = COALESCE(j.finished_at, a.created_at)
FROM assignments a
LEFT JOIN vm_jobs j ON j.assignment_id = a.assignment_id AND j.operation = 'RELEASE'
WHERE v.assignment_id = a.assignment_id AND a.status = 'RELEASED';

ALTER TABLE vm_instances DROP CONSTRAINT vm_instances_external_vm_id_key;

CREATE UNIQUE INDEX vm_instances_active_vmid ON vm_instances (external_vm_id)
    WHERE released_at IS NULL;
