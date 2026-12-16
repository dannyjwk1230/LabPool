ALTER TABLE vm_instances
    ADD COLUMN ssh_jump_host text,
    ADD COLUMN ssh_jump_port integer CHECK (ssh_jump_port BETWEEN 1 AND 65535),
    ADD COLUMN ssh_jump_user text,
    ADD CONSTRAINT vm_instances_complete_jump_address CHECK (
        (ssh_jump_host IS NULL AND ssh_jump_port IS NULL AND ssh_jump_user IS NULL)
        OR (ssh_host IS NOT NULL AND ssh_jump_host IS NOT NULL AND ssh_jump_port IS NOT NULL AND ssh_jump_user IS NOT NULL)
    );
